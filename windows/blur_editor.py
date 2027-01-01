"""Offline portrait blur for SDR recordings copied from Creator Camera."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
import sys
import time
import tkinter as tk
from tkinter import filedialog, messagebox, ttk

import av
import numpy as np
from PIL import Image, ImageTk
import torch
import torch.nn.functional as F


def video_stream(container):
    if not container.streams.video:
        raise ValueError("Choose an MP4 containing a video track.")
    stream = container.streams.video[0]
    if stream.codec_context.color_trc in (16, 18):
        raise ValueError("HDR is unsupported. Choose a standard SDR recording.")
    return stream


class Portrait:
    def __init__(self):
        if not torch.cuda.is_available():
            raise RuntimeError("CUDA is unavailable. Check your NVIDIA driver and run setup_blur.py.")
        self.model = torch.jit.load(str(Path(__file__).with_name("blur") / "portrait.pt"), map_location="cuda").eval()
        self.reset()

    def reset(self):
        self.state = [None] * 4
        self.previous = None
        self.last_image = None
        self.last_alpha = None

    def stabilize(self, alpha):
        # Match nearby RGB patches so a moving silhouette never inherits a
        # stationary copy of its previous outline.
        scale = min(1.0, 384 / max(self.image.shape[-2:]))
        rgb = F.interpolate(self.image, scale_factor=scale, mode="area").float()
        mask = F.interpolate(alpha, rgb.shape[-2:], mode="area").float()
        if self.previous is not None:
            height, width = rgb.shape[-2:]
            history = F.pad(self.previous, (6, 6, 6, 6), mode="replicate")
            best = torch.full_like(mask, float("inf"))
            matched = mask
            for step in (2, 6):
                for y in (-step, 0, step):
                    for x in (-step, 0, step):
                        if step == 6 and x == y == 0:
                            continue
                        patch = history[:, :, 6+y:6+y+height, 6+x:6+x+width]
                        error = (rgb - patch[:, :3]).abs().mean(1, keepdim=True)
                        cost = F.avg_pool2d(error, 5, 1, 2, count_include_pad=False)
                        cost += 0.001 * (abs(x) + abs(y))
                        matched = torch.where(cost < best, patch[:, 3:], matched)
                        best = torch.minimum(cost, best)
            trust = (1 - best / 0.08).clamp(0, 1)
            correction = (matched - mask).clamp(-0.3, 0.3) * trust * 0.55
            alpha = (alpha + F.interpolate(correction, alpha.shape[-2:], mode="bilinear")).clamp(0, 1)
            mask += correction
        self.previous = torch.cat((rgb, mask), 1)
        return alpha.float()

    # Recurrent state survives across frames. Keep it free of the gradient history of the whole take.
    @torch.inference_mode()
    def read(self, frame, preview=False):
        rotation = frame.rotation
        if preview and max(frame.width, frame.height) > 960:
            scale = 960 / max(frame.width, frame.height)
            frame = frame.reformat(width=round(frame.width * scale), height=round(frame.height * scale),
                                   format="rgb24", interpolation="AREA")
        rgb = frame.to_ndarray(format="rgb24")
        if rotation:
            rgb = np.rot90(rgb, rotation // 90).copy()
        self.image = torch.from_numpy(rgb).to("cuda", torch.float16).permute(2, 0, 1)[None] / 255
        ratio = min(1.0, 768 / max(rgb.shape[:2]))
        _, alpha, *self.state = self.model(self.image, *self.state, ratio)
        self.alpha = self.stabilize(alpha)
        # At a stationary fine edge (e.g. the screen between two fingers),
        # trust the last matte only while the actual pixel still matches.
        if self.last_image is not None:
            change = (self.image - self.last_image).abs().amax(1, keepdim=True)
            stable = (1 - change / 0.075).clamp(0, 1)
            self.alpha = torch.lerp(self.alpha, self.last_alpha, stable.float() * 0.8)
        self.last_image = self.image
        self.last_alpha = self.alpha

    def render(self, strength):
        if not strength:
            return self.image
        # Blur only background samples. Dividing by their weight keeps shirt
        # and skin colours from bleeding into the wall at the subject boundary.
        weight = 1 - self.alpha
        layer = torch.cat((self.image * weight, weight), 1)
        size = self.image.shape[-2:]
        scale = min(1.0, 640 / max(size))
        small = F.interpolate(layer, scale_factor=scale, mode="area").float()
        radius = strength / 5
        kernel = 2 * max(1, round(radius)) + 1
        for _ in range(3):
            small = F.avg_pool2d(small, kernel, 1, kernel // 2, count_include_pad=False)
        soft = F.interpolate(small, size, mode="bilinear", align_corners=False)
        background = soft[:, :3] / soft[:, 3:].clamp_min(0.001)
        # Ease off near ambiguous hair and fingers, keeping the distant background at full strength.
        confidence = 1 - self.alpha * weight * 2
        mix = weight * confidence * (soft[:, 3:] * 6).clamp(0, 1) * min(radius, 1)
        return torch.lerp(self.image, background.half(), mix.half())

    def pixels(self, strength):
        image = self.render(strength)
        return (image[0].permute(1, 2, 0) * 255).round().clamp_(0, 255).byte().cpu().numpy()


def export_clip(effect, source, destination, strength, cancel, progress):
    if destination.resolve() == source.resolve() or destination.exists():
        raise FileExistsError("Choose a new file name. Existing recordings are protected.")
    # Stage on the destination volume so a cancelled export never appears as a finished take.
    with av.open(str(source)) as media, TemporaryDirectory(dir=destination.parent) as folder:
        temp = Path(folder) / "export.mp4"
        # Use sample precision for the phone's delayed audio start in the MP4 edit list.
        timescale = media.streams.audio[0].rate if media.streams.audio else 90000
        with av.open(str(temp), "w", options={"movie_timescale": str(timescale)}) as output:
            video = video_stream(media)
            audio = {track.index: output.add_stream_from_template(track) for track in media.streams.audio}
            # Phone MP4s can start with audio. Muxing it would seal the MP4
            # header before the first decoded frame establishes video rotation and size.
            early_audio = []
            encoded = None
            effect.reset()
            for packet in media.demux(video, *media.streams.audio):
                if cancel.is_set():
                    return
                if packet.stream.index in audio:
                    if packet.dts is not None:
                        packet.stream = audio[packet.stream.index]
                        if encoded is None:
                            early_audio.append(packet)
                        else:
                            output.mux(packet)
                    continue
                for frame in packet.decode():
                    effect.read(frame)
                    pixels = effect.pixels(strength)
                    if encoded is None:
                        encoded = output.add_stream("h264_nvenc", rate=video.average_rate or 30)
                        encoded.height, encoded.width = pixels.shape[:2]
                        encoded.pix_fmt = "yuv420p"
                        encoded.codec_context.time_base = video.time_base
                        encoded.options = {"preset": "p5", "rc": "vbr", "cq": "17", "b": "0"}
                        output.mux(early_audio)
                        early_audio.clear()
                    result = av.VideoFrame.from_ndarray(pixels, format="rgb24").reformat(format="yuv420p")
                    result.pts, result.time_base = frame.pts, frame.time_base
                    output.mux(encoded.encode(result))
                    progress(frame.time)
            if encoded is None:
                raise ValueError("No readable frames in this recording.")
            output.mux(encoded.encode())
        if not cancel.is_set():
            temp.rename(destination)
            return destination


class Editor:
    def __init__(self, root, source):
        self.root = root
        self.source = source
        self.media = av.open(str(source))
        self.video = video_stream(self.media)
        self.start = self.video.start_time or 0
        self.duration = (float(self.video.duration * self.video.time_base)
                         if self.video.duration else (self.media.duration or 0) / av.time_base)
        if self.duration <= 0:
            raise ValueError("The recording has no usable duration. Check that it finished saving.")
        self.position = 0.0
        self.cancel = Event()
        self.worker = ThreadPoolExecutor(max_workers=1)
        self.playing = False
        self.deadline = 0
        self.exporting = False
        self.pending = None
        self.effect = None
        self.frames = None
        self.current = None
        root.title("Creator Camera  /  Background blur  ·  " + source.name)
        root.geometry("1000x760")
        root.minsize(680, 500)
        root.configure(bg="#181c23")
        root.protocol("WM_DELETE_WINDOW", self.close)
        style = ttk.Style()
        style.theme_use("clam")
        style.configure(".", font=("Segoe UI", 11), background="#181c23", foreground="#eeeeee")
        style.configure("TButton", background="#343b46", padding=8)
        style.map("TButton", background=[("active", "#465263")])
        style.configure("Export.TButton", background="#ffc04d", foreground="#17191d")
        style.map("Export.TButton", background=[("active", "#ffd180")])
        header = ttk.Frame(root)
        header.pack(fill="x", padx=20, pady=12)
        ttk.Label(header, text="Background blur", font=("Segoe UI Semibold", 16)).pack(side="left")
        self.status = ttk.Label(header, text="Loading GPU…", foreground="#ffc04d")
        self.status.pack(side="right")
        controls = ttk.Frame(root)
        controls.pack(side="bottom", fill="x", padx=20, pady=14)
        self.picture = tk.Label(root, bg="#080a0d", borderwidth=0)
        self.picture.pack(fill="both", expand=True)
        self.play = ttk.Button(controls, text="Play preview", command=self.toggle)
        self.play.grid(row=0, column=0, sticky="ew")
        controls.columnconfigure(1, weight=1)
        self.cursor = tk.DoubleVar()
        self.timeline = ttk.Scale(controls, to=self.duration, variable=self.cursor, command=self.seek)
        self.timeline.grid(row=0, column=1, padx=16, sticky="ew")
        self.clock = ttk.Label(controls)
        self.clock.grid(row=0, column=2)
        self.amount = tk.IntVar()
        self.label = ttk.Label(controls)
        self.label.grid(row=1, column=0, sticky="w", pady=14)
        self.slider = ttk.Scale(controls, to=100, command=self.adjust)
        self.slider.grid(row=1, column=1, padx=16, sticky="ew")
        self.save = ttk.Button(controls, text="Export MP4", command=self.export, style="Export.TButton")
        self.save.grid(row=1, column=2, sticky="ew")
        self.save.state(["disabled"])
        self.slider.set(20)
        self.root.after(15, self.poll)

    def request(self, where):
        if self.pending:
            self.pending.cancel()
        self.pending = self.worker.submit(self.preview, where, self.amount.get(), self.playing)

    def preview(self, where, amount, advance):
        if self.effect is None:
            self.effect = Portrait()
        if where is not None:
            target = self.start + int(where / self.video.time_base)
            self.media.seek(max(self.start, target - int(0.15 / self.video.time_base)), stream=self.video)
            self.frames = self.media.decode(self.video)
            self.effect.reset()
            warmup = target - int(0.16 / self.video.time_base)
            frame = None
            for frame in self.frames:
                if frame.pts >= warmup:
                    self.effect.read(frame, preview=True)
                if frame.pts >= target:
                    break
            if frame is None:
                raise ValueError("Unable to decode the requested frame.")
            self.current = frame
            if frame.pts < warmup:
                self.effect.read(frame, preview=True)
        elif advance:
            self.current = next(self.frames, None)
            if self.current is None:
                return None
            self.effect.read(self.current, preview=True)
        pixels = self.effect.pixels(amount)
        return Image.fromarray(pixels), float((self.current.pts - self.start) * self.video.time_base)

    def adjust(self, value):
        amount = round(float(value))
        self.amount.set(amount)
        self.label.configure(text="Original" if amount == 0 else f"Blur   {amount}%")
        if not self.playing:
            self.request(self.position if self.current is None or self.pending else None)

    def seek(self, value):
        self.playing = False
        self.play.configure(text="Play preview")
        self.position = float(value)
        self.request(self.position)

    def toggle(self):
        self.playing = not self.playing
        self.play.configure(text="Pause" if self.playing else "Play preview")
        if self.playing and not self.pending:
            self.deadline = time.monotonic()
            self.request(0 if self.current is None else None)

    def show(self, result):
        if result is None:
            self.playing = False
            self.play.configure(text="Replay")
            return
        image, self.position = result
        self.cursor.set(self.position)
        self.clock.configure(text=f"{self.position:.1f} / {self.duration:.1f} s")
        image.thumbnail((self.picture.winfo_width(), self.picture.winfo_height()))
        self.picture.image = ImageTk.PhotoImage(image)
        self.picture.configure(image=self.picture.image)
        self.status.configure(text=f"{torch.cuda.get_device_name()}   ·   {self.video.width} × {self.video.height}")
        self.save.state(["!disabled"])
        if self.playing:
            self.deadline = time.monotonic() + 1 / (self.video.average_rate or 30)
            self.request(None)

    def export(self):
        if self.exporting:
            self.cancel.set()
            return
        if self.playing:
            self.toggle()
        path = filedialog.asksaveasfilename(initialdir=self.source.parent, initialfile=self.source.stem + "-blur.mp4",
                                           defaultextension=".mp4", filetypes=[("MP4", "*.mp4")])
        if not path:
            return
        if Path(path).suffix.lower() != ".mp4" or Path(path).exists():
            messagebox.showerror("Export", "Choose a new .mp4 filename to keep existing files safe.")
            return
        self.exporting = True
        self.cancel.clear()
        self.progress = 0
        self.save.configure(text="Cancel export")
        for control in (self.play, self.timeline, self.slider):
            control.state(["disabled"])
        self.pending = self.worker.submit(export_clip, self.effect, self.source, Path(path), self.amount.get(),
                                          self.cancel, self.update_progress)

    def update_progress(self, seconds):
        self.progress = min(99, int(seconds / self.duration * 100))

    def poll(self):
        if self.exporting:
            self.status.configure(text=f"Exporting   ·   {self.progress}%")
        if self.pending and self.pending.done() and (not self.playing or time.monotonic() >= self.deadline):
            future, self.pending = self.pending, None
            exporting = self.exporting
            if exporting:
                self.exporting = False
                self.save.configure(text="Export MP4")
                for control in (self.play, self.timeline, self.slider):
                    control.state(["!disabled"])
            try:
                result = future.result()
                if exporting:
                    self.status.configure(text="Export saved" if result else "Export cancelled")
                    if result:
                        messagebox.showinfo("Export complete", str(result))
                    self.request(self.position)
                else:
                    self.show(result)
            except Exception as error:
                self.playing = False
                self.play.configure(text="Play preview")
                self.status.configure(text="Export failed" if exporting else "Preview failed")
                messagebox.showerror("Background blur", str(error))
        self.root.after(15, self.poll)

    def close(self):
        self.cancel.set()
        self.worker.shutdown(cancel_futures=True)
        self.media.close()
        self.root.destroy()


if __name__ == "__main__":
    root = tk.Tk()
    try:
        Editor(root, Path(sys.argv[1]))
        root.mainloop()
    except Exception as error:
        messagebox.showerror("Background blur", str(error))
