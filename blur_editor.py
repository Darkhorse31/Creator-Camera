"""Offline portrait blur for SDR recordings copied from Creator Camera."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
import sys
from bisect import bisect_left, bisect_right
import tkinter as tk
from tkinter import filedialog, messagebox, ttk

import av
import numpy as np
from PIL import Image, ImageTk
import torch
import torch.nn.functional as F

# The viewer starts Python with -I, which excludes the companion scripts from sys.path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from first_cut import Playback, RATE, Timeline, kept_ranges


def read_flags(path, duration):
    if not path.exists():
        return []
    flags = []
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if line.isascii() and line.isdecimal() and len(line) <= 10:
            end = min(duration, int(line) / 1000)
            flags.append((max(0, round(end - 5, 3)), end))
    return flags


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


def export_clip(effect, source, destination, strength, cancel, progress, cut=None, uhd=False):
    if destination.resolve() == source.resolve() or destination.exists():
        raise FileExistsError("Choose a new file name. Existing recordings are protected.")
    # Stage on the destination volume so a cancelled export never appears as a finished take.
    with av.open(str(source)) as media, TemporaryDirectory(dir=destination.parent) as folder:
        temp = Path(folder) / "export.mp4"
        # Use sample precision for the phone's delayed audio start in the MP4 edit list.
        timescale = media.streams.audio[0].rate if media.streams.audio else 90000
        with av.open(str(temp), "w", options={"movie_timescale": str(timescale)}) as output:
            video = video_stream(media)
            tracks = [] if cut else media.streams.audio
            audio = {track.index: output.add_stream_from_template(track) for track in tracks}
            if cut:
                ranges = cut.ranges()
                spans = iter(ranges)
                first, stop = next(spans)
                offset = 0
                if cut.samples is not None:
                    sound = output.add_stream("aac", rate=RATE)
                    sound.layout = "stereo"
                    sound.bit_rate = 192000
                    blocks = cut.audio_blocks(ranges)
                    block = next(blocks, None)
            # Phone MP4s can start with audio. Muxing it would seal the MP4
            # header before the first decoded frame establishes video rotation and size.
            early_audio = []
            encoded = None
            effect.reset()
            for packet in media.demux(video, *tracks):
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
                finished = False
                for frame in packet.decode():
                    if cancel.is_set():
                        return
                    if cut:
                        if frame.pts >= cut.pts[ranges[-1][1]]:
                            finished = True
                            break
                        if frame.pts >= cut.pts[stop]:
                            offset += cut.pts[stop] - cut.pts[first]
                            first, stop = next(spans, (cut.end, cut.end))
                        if frame.pts < cut.pts[first]:
                            continue
                        if frame.pts == cut.pts[first]:
                            effect.reset()
                    effect.read(frame)
                    pixels = effect.pixels(strength)
                    if encoded is None:
                        encoded = output.add_stream("h264_nvenc", rate=video.average_rate or 30)
                        height, width = pixels.shape[:2]
                        if uhd:
                            width, height = (3840, 2160) if width >= height else (2160, 3840)
                        encoded.height, encoded.width = height, width
                        encoded.pix_fmt = "yuv420p"
                        encoded.codec_context.time_base = video.time_base
                        encoded.options = {"preset": "p5", "rc": "vbr", "cq": "17", "b": "0"}
                        output.mux(early_audio)
                        early_audio.clear()
                    result = av.VideoFrame.from_ndarray(pixels, format="rgb24")
                    if uhd and (result.width, result.height) != (width, height):
                        # Fit without stretching. Phone stabilization can trim a few edge pixels.
                        scale = min(width / result.width, height / result.height)
                        w = max(2, 2 * round(result.width * scale / 2))
                        h = max(2, 2 * round(result.height * scale / 2))
                        result = result.reformat(width=w, height=h, format="rgb24", interpolation="BICUBIC")
                        if w != width or h != height:
                            canvas = np.zeros((height, width, 3), dtype=np.uint8)
                            x, y = (width - w) // 2, (height - h) // 2
                            canvas[y:y+h, x:x+w] = result.to_ndarray()
                            result = av.VideoFrame.from_ndarray(canvas, format="rgb24")
                    result = result.reformat(format="yuv420p")
                    result.pts, result.time_base = frame.pts, frame.time_base
                    if cut:
                        result.pts = offset + frame.pts - cut.pts[first]
                        if cut.samples is not None:
                            while block is not None and block.time <= result.time:
                                output.mux(sound.encode(block))
                                block = next(blocks, None)
                    output.mux(encoded.encode(result))
                    progress(result.time if cut else frame.time)
                if finished:
                    break
            if encoded is None:
                raise ValueError("No readable frames in this recording.")
            output.mux(encoded.encode())
            if cut and cut.samples is not None:
                while block is not None:
                    if cancel.is_set():
                        return
                    output.mux(sound.encode(block))
                    block = next(blocks, None)
                output.mux(sound.encode())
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
        self.playback = None
        self.cut = None
        self.indexing = self.worker.submit(Timeline, source, self.cancel)
        self.fixing = None
        self.exporting = False
        self.pending = None
        self.effect = None
        self.frames = None
        self.current = None
        root.title("Creator Camera  /  First Cut  ·  " + source.name)
        root.geometry("1000x760")
        root.minsize(800, 560)
        root.configure(bg="#181c23")
        root.protocol("WM_DELETE_WINDOW", self.close)
        style = ttk.Style()
        style.theme_use("clam")
        style.configure(".", font=("Segoe UI", 11), background="#181c23", foreground="#eeeeee")
        style.configure("TButton", background="#343b46", padding=8)
        style.map("TButton", background=[("active", "#465263")])
        style.configure("TCombobox", arrowcolor="#ffc04d", fieldbackground="#2b333f", background="#343b46")
        style.map("TCombobox", fieldbackground=[("readonly", "#2b333f")],
                  foreground=[("readonly", "#f4f5f7")], selectbackground=[("readonly", "#2b333f")])
        root.option_add("*TCombobox*Listbox.background", "#2b333f")
        root.option_add("*TCombobox*Listbox.foreground", "#f4f5f7")
        style.configure("Horizontal.TScale", troughcolor="#10141b", background="#ffc04d")
        style.configure("Export.TButton", background="#ffc04d", foreground="#17191d")
        style.map("Export.TButton", background=[("active", "#ffd180")])
        header = ttk.Frame(root)
        header.pack(fill="x", padx=20, pady=12)
        ttk.Label(header, text="First Cut", font=("Segoe UI Semibold", 16)).pack(side="left")
        self.resolution = ttk.Combobox(header, state="readonly", width=17,
                                       values=("Source size", "4K UHD"))
        self.resolution.current(0)
        self.resolution.pack(side="left", padx=20)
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
        self.marker_path = source.with_suffix(source.suffix + ".markers")
        self.flags = read_flags(self.marker_path, self.duration)
        self.flag_menu = ttk.Combobox(controls, state="readonly", width=27)
        self.flag_menu.grid(row=2, column=1, sticky="ew", padx=16)
        self.flag_menu.bind("<<ComboboxSelected>>", self.choose_flag)
        self.flag = ttk.Button(controls, text="Flag last 5s   M", command=self.mark)
        self.flag.grid(row=2, column=0, sticky="ew")
        self.flag.state(["disabled"])
        self.update_flags()
        self.marker_down = False
        root.bind("<m>", self.mark)
        root.bind("<M>", self.mark)
        root.bind("<KeyRelease-m>", self.release_mark)
        root.bind("<KeyRelease-M>", self.release_mark)
        root.bind("<FocusOut>", self.release_mark)
        self.add_trim_controls(controls)
        self.slider.set(20)
        self.adjust(20)
        self.status.configure(text="Loading waveform and frame times…")
        self.root.after(15, self.poll)

    def add_trim_controls(self, controls):
        self.wave = tk.Canvas(controls, height=64, bg="#10141b", highlightthickness=0, cursor="hand2")
        self.wave.grid(row=3, column=0, columnspan=3, sticky="ew", pady=(12, 6))
        self.wave.bind("<Configure>", lambda _: self.draw_wave())
        self.wave.bind("<Button-1>", self.pick_edge)
        self.wave.bind("<B1-Motion>", self.drag)
        self.edge = None
        self.selected = None
        self.trim = ttk.Frame(controls)
        self.trim.grid(row=4, column=0, columnspan=3, sticky="ew")
        self.trim.columnconfigure((1, 4), weight=1)
        self.limits = []
        for edge, title in enumerate(("In", "Out")):
            group = edge * 3
            for delta, symbol in ((-1, "−"), (1, "+")):
                ttk.Button(self.trim, text=symbol, width=2,
                           command=lambda i=edge, d=delta: self.move_edge(i, self.bounds[i] + d)
                           ).grid(row=0, column=group + delta + 1)
            button = ttk.Button(self.trim, text=title, command=lambda i=edge: self.move_edge(i, self.frame + i))
            button.grid(row=0, column=group + 1, sticky="ew", padx=4)
            self.limits.append(button)
        self.apply = ttk.Button(self.trim, text="Cut", width=6, command=lambda: self.edit("Cut"))
        self.apply.grid(row=0, column=6, padx=(8, 0))
        self.keep = ttk.Button(self.trim, text="Keep", width=6, command=lambda: self.edit("Keep"))
        self.keep.grid(row=0, column=7, padx=(8, 0))
        edit_row = ttk.Frame(controls)
        edit_row.grid(row=5, column=1, sticky="ew", padx=16, pady=(8, 0))
        self.remove = ttk.Button(edit_row, text="Remove", width=8, command=lambda: self.edit("Remove"))
        self.remove.pack(side="right", padx=(8, 0))
        self.edits = ttk.Combobox(edit_row, state="readonly", width=20)
        self.edits.pack(side="left", fill="x", expand=True)
        self.edits.bind("<<ComboboxSelected>>", self.choose_edit)
        self.undo = ttk.Button(controls, text="Undo", command=lambda: self.edit("Undo"))
        self.undo.grid(row=5, column=0, sticky="ew", pady=(8, 0))
        self.join = ttk.Button(controls, text="Play join", command=self.play_join)
        self.join.grid(row=5, column=2, sticky="ew", pady=(8, 0))
        self.total = ttk.Label(controls, foreground="#ffc04d")
        self.total.grid(row=2, column=2)
        self.shorten = ttk.Button(controls, text="Shorten pauses", command=lambda: self.edit("Shorten"))
        self.shorten.grid(row=6, column=0, sticky="ew", pady=(8, 0))
        self.pause_info = ttk.Label(controls, foreground="#91d5c2")
        self.pause_info.grid(row=6, column=1, sticky="w", padx=16, pady=(8, 0))
        self.original = ttk.Button(controls, text="Uncut pause", command=self.play_original)
        self.original.grid(row=6, column=2, sticky="ew", pady=(8, 0))
        self.fix = ttk.Button(controls, text="Fix voice", command=self.toggle_voice)
        self.fix.grid(row=7, column=0, sticky="ew", pady=(8, 0))
        voice_row = ttk.Frame(controls)
        voice_row.grid(row=7, column=1, sticky="ew", padx=16, pady=(8, 0))
        self.voice_info = ttk.Label(voice_row, width=22, foreground="#91d5c2")
        self.voice_info.pack(side="left")
        self.strength = ttk.Scale(voice_row, to=100, command=self.adjust_voice)
        self.strength.set(65)
        self.strength.pack(side="left", fill="x", expand=True)
        self.compare = ttk.Button(controls, text="Hear original", command=self.compare_voice)
        self.compare.grid(row=7, column=2, sticky="ew", pady=(8, 0))
        self.edit_controls = [*self.trim.winfo_children(), self.edits, self.remove, self.undo, self.join,
                              self.shorten, self.original]
        self.frame = self.target_frame = 0
        self.controls = [self.play, self.timeline, self.slider, self.flag, self.flag_menu,
                         self.fix, self.strength, self.compare, *self.edit_controls]
        for control in self.controls:
            control.state(["disabled"])
        for key, delta in (("Left", -1), ("Right", 1)):
            self.root.bind("<" + key + ">", lambda e, d=delta: self.step(e, d))

    def toggle_voice(self):
        if self.cut.fixed is None:
            self.fixing = self.worker.submit(self.cut.prepare_voice, self.cancel)
        elif self.cut.voice:
            self.adjust_voice(0)
            return
        else:
            self.adjust_voice(self.strength.get() or 65)
            return
        self.voice_controls()

    def adjust_voice(self, value):
        if self.cut and self.cut.fixed is not None and not self.exporting:
            self.cut.bypass = False
            self.cut.set_voice(round(float(value)))
            self.voice_controls()

    def compare_voice(self):
        self.cut.bypass = not self.cut.bypass
        self.voice_controls()

    def voice_controls(self):
        available = self.cut.samples is not None
        enabled = bool(self.cut.voice)
        self.fix.configure(text="Turn fix off" if enabled else "Fix voice")
        self.fix.state(["!disabled" if available and not self.fixing else "disabled"])
        self.strength.state(["!disabled" if self.cut.fixed is not None else "disabled"])
        self.compare.state(["!disabled" if enabled else "disabled"])
        self.compare.configure(text="Hear fixed" if self.cut.bypass else "Hear original")
        label = "Original" if available else "No audio"
        if self.fixing:
            label = "Cleaning audio…"
        elif enabled:
            label = "Preview: original" if self.cut.bypass else f"Strength   {round(self.strength.get())}%"
        self.voice_info.configure(text=label)

    def step(self, event, delta):
        if not self.cut or self.exporting or event.widget in (self.slider, self.strength, self.edits,
                                                             self.resolution, self.flag_menu):
            return
        self.seek(self.cut.times[min(self.cut.end - 1, max(0, self.target_frame + delta))])
        return "break"

    def draw_wave(self):
        if not self.cut:
            return
        wave = self.wave
        wave.delete("all")
        width = max(1, wave.winfo_width() - 20)
        def x(frame):
            return 10 + width * self.cut.times[frame] / self.duration
        wave.create_rectangle(10, 8, width + 10, 57, fill="#342530", outline="")
        retained = np.zeros(width + 1, dtype=bool)
        for a, b in self.spans:
            retained[round(x(a))-10:round(x(b))-10] = True
            wave.create_rectangle(x(a), 8, x(b), 57, fill="#24443f", outline="")
            wave.create_line(x(a), 9, x(b), 9, fill="#5adab2", width=3)
        if len(self.cut.peaks):
            samples = np.linspace(0, len(self.cut.peaks) - 1, width // 2 + 1, dtype=int)
            for i, level in enumerate(self.cut.peaks[samples]):
                px = 10 + i * 2
                colour = "#91d5c2" if retained[2*i] else "#886273"
                wave.create_line(px, 32-level*20, px, 33+level*20, fill=colour)
        else:
            wave.create_text(width//2, 32, text="Silent recording", fill="#eeeeee")
        for _, end in self.flags:
            left = 10 + width * end / self.duration
            wave.create_polygon(left-4, 0, left+4, 0, left, 7, fill="#ffc04d")
        for edge in self.bounds:
            wave.create_line(x(edge), 5, x(edge), 60, width=3, fill="#ffc04d")
            wave.create_rectangle(x(edge)-5, 50, x(edge)+5, 62, fill="#ffc04d", outline="")
        wave.create_line(0, 0, 0, 64, tags="cursor", fill="white", width=2)
        self.move_cursor()

    def move_cursor(self):
        x = 10 + (self.wave.winfo_width() - 20) * self.position / self.duration
        self.wave.coords("cursor", x, 0, x, 64)

    def pick_edge(self, event):
        if self.cut and not self.exporting:
            self.edge = min((0, 1), key=lambda i: abs(self.cut.times[self.bounds[i]] - self.wave_time(event)))
            distance = abs(self.cut.times[self.bounds[self.edge]] - self.wave_time(event))
            if distance * (self.wave.winfo_width() - 20) > 12 * self.duration:
                self.edge = None
                self.seek(self.wave_time(event))

    def wave_time(self, event):
        return (event.x - 10) / max(1, self.wave.winfo_width() - 20) * self.duration

    def drag(self, event):
        if self.edge is not None and not self.exporting:
            self.move_edge(self.edge, bisect_left(self.cut.times, self.wave_time(event)))

    def move_edge(self, edge, frame):
        a, b = self.bounds
        low, high = 0, self.cut.end
        if self.is_pause():
            start, stop = self.cut.pause_at(*self.cut.edits[self.selected][1:])
            low = bisect_left(self.cut.bounds, start)
            high = bisect_right(self.cut.bounds, stop) - 1
        self.bounds[edge] = min(high, max(a+1, frame)) if edge else max(low, min(frame, b-1))
        self.update_edges()
        self.seek(self.cut.times[self.bounds[edge] - edge])

    def update_edges(self):
        for i, title in enumerate(("In", "Out")):
            self.limits[i].configure(text=f"{title}  {self.cut.times[self.bounds[i]]:.3f} s")
        if self.is_pause():
            _, a, b = self.cut.edits[self.selected]
            start, stop = self.cut.pause_at(a, b)
            before = (stop - start) / RATE
            left, right = self.bounds
            remaining = before - (self.cut.times[right] - self.cut.times[left])
            self.pause_info.configure(text=f"Pause   {before:.2f} s  →  {remaining:.2f} s")
        else:
            count = sum(kind == "Pause" for kind, _, _ in self.cut.edits)
            self.pause_info.configure(text=f"{count} shortened   ·   Pauses over 1.5 s → 0.5 s")
        self.draw_wave()

    def is_pause(self):
        return self.selected is not None and self.cut.edits[self.selected][0] == "Pause"

    def selection_controls(self):
        pause = self.is_pause()
        self.remove.configure(text="Restore" if pause else "Remove")
        self.remove.state(["disabled" if self.selected is None else "!disabled"])
        self.apply.configure(text="Apply" if pause else "Cut")
        self.apply.state(["!disabled"])
        self.keep.state(["disabled" if pause else "!disabled"])
        self.original.state(["!disabled" if pause else "disabled"])

    def choose_flag(self, event):
        i = self.flag_menu.current()
        if self.cut and i >= 0:
            self.selected = None
            self.selection_controls()
            self.edits.set("New selection")
            a, b = self.flags[i]
            first = self.cut.frame_at(a)
            self.bounds = [first, max(first+1, bisect_left(self.cut.times, b))]
            self.update_edges()
            self.seek(self.cut.times[first])

    def choose_edit(self, event):
        index = self.edits.current()
        self.selected = index - 1 if index > 0 else None
        self.selection_controls()
        if self.selected is not None:
            _, a, b = self.cut.edits[self.selected]
            self.bounds = [a, b]
            self.update_edges()
            self.seek(self.cut.times[a])
        else:
            self.update_edges()

    def edit(self, kind):
        self.pause()
        items = list(self.cut.edits)
        if kind == "Undo":
            if not self.cut.undo:
                return
            items = self.cut.undo[-1]
        elif kind == "Shorten":
            items.extend(self.cut.pause_edits())
        elif kind == "Remove":
            if self.selected is None:
                return
            items.pop(self.selected)
        elif self.selected is None:
            items.append([kind, *self.bounds])
        else:
            if self.is_pause():
                kind = "Pause"
            items[self.selected] = [kind, *self.bounds]
        try:
            self.cut.save(items, undo=kind == "Undo")
        except (OSError, ValueError) as error:
            messagebox.showerror("Save edit", str(error))
            return
        selected = self.selected
        self.refresh_edits()
        if kind == "Pause":
            self.edits.current(selected + 1)
            self.choose_edit(None)

    def refresh_edits(self):
        self.selected = None
        self.selection_controls()
        self.shorten.state(["!disabled" if self.cut.pause_edits() else "disabled"])
        self.spans = self.cut.ranges()
        self.undo.state(["!disabled" if self.cut.undo else "disabled"])
        self.join.state(["!disabled" if len(self.spans) > 1 else "disabled"])
        values = ["New selection"] + [f"{kind}   {self.cut.times[a]:.3f} – {self.cut.times[b]:.3f} s"
                                      for kind, a, b in self.cut.edits]
        self.edits.configure(values=values)
        self.edits.current(0)
        self.output_duration = sum(self.cut.times[b] - self.cut.times[a] for a, b in self.spans)
        self.total.configure(text=f"Output   {self.output_duration:.2f} s")
        self.update_edges()

    def play_original(self):
        if self.is_pause():
            _, a, b = self.cut.edits[self.selected]
            self.begin([(self.cut.frame_at(self.cut.times[a] - 2),
                         bisect_left(self.cut.times, self.cut.times[b] + 2))])

    def play_join(self):
        if len(self.spans) < 2:
            return
        spans = self.spans
        position = self.frame
        if self.is_pause():
            items = list(self.cut.edits)
            items[self.selected] = ["Pause", *self.bounds]
            spans = kept_ranges(items, self.cut.end)
            position = self.bounds[0]
        a, b = min(zip(spans, spans[1:]),
                   key=lambda pair: min(abs(position - pair[0][1]), abs(position - pair[1][0])))
        start = max(a[0], bisect_left(self.cut.times, self.cut.times[a[1]] - 2))
        end = min(b[1], bisect_left(self.cut.times, self.cut.times[b[0]] + 2))
        self.begin([(start, a[1]), (b[0], end)], join=True)

    def prepare_join(self, spans, playback, amount):
        # Render the short audition before starting the sound card. A long
        # keyframe seek at the splice would otherwise freeze the outgoing shot.
        frames = {}
        for start, stop in spans:
            for index in range(start, stop):
                if self.cancel.is_set() or self.playback is not playback:
                    return
                result = self.preview(self.cut.times[index], amount, index != start)
                if result is None:
                    raise ValueError("Unable to decode the join.")
                image, seconds = result
                image.thumbnail((720, 720))
                frames[index] = image, seconds
        return frames

    def update_flags(self):
        self.flag_menu.configure(values=[f"Flag {i}     {a:.2f} – {b:.2f} s"
                                         for i, (a, b) in enumerate(self.flags, 1)])
        if self.flags:
            self.flag_menu.current(len(self.flags) - 1)
        else:
            self.flag_menu.set("No flags yet")

    def release_mark(self, event):
        self.marker_down = False

    def mark(self, event=None):
        if event:
            if self.marker_down:
                return "break"
            self.marker_down = True
        if self.flag.instate(["disabled"]):
            return
        end = round(self.position * 1000)
        try:
            with self.marker_path.open("a", encoding="utf-8") as markers:
                markers.write(f"{end}\n")
        except OSError as error:
            messagebox.showerror("Save flag", str(error))
            return
        self.flags.append((max(0, end - 5000) / 1000, end / 1000))
        self.update_flags()
        self.draw_wave()
        return "break"

    def request(self, where, advance=False):
        if self.pending:
            self.pending.cancel()
        self.pending = self.worker.submit(self.preview, where, self.amount.get(), advance)

    def preview(self, where, amount, advance):
        if self.effect is None:
            self.effect = Portrait()
        target = self.start + round(where / self.video.time_base) if where is not None else None
        if where is not None and not advance:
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
            for frame in self.frames:
                if self.cancel.is_set():
                    return None
                if frame.pts >= target:
                    self.current = frame
                    self.effect.read(frame, preview=True)
                    break
            else:
                return None
        pixels = self.effect.pixels(amount)
        return Image.fromarray(pixels), float((self.current.pts - self.start) * self.video.time_base)

    def adjust(self, value):
        amount = round(float(value))
        self.amount.set(amount)
        self.label.configure(text="Original" if amount == 0 else f"Blur   {amount}%")
        if not self.playback and self.cut and not self.exporting:
            self.request(self.position if self.current is None or self.pending else None)

    def pause(self):
        if self.playback:
            self.playback.stop()
            self.playback = None
        self.join_frames = None
        if not self.exporting:
            self.slider.state(["!disabled"])
        self.play.configure(text="Play preview")

    def seek(self, value):
        if self.exporting or not self.cut:
            return
        self.pause()
        self.flag.state(["disabled"])
        self.target_frame = self.cut.frame_at(float(value))
        self.request(self.cut.times[self.target_frame])

    def toggle(self):
        if self.playback:
            self.pause()
            self.seek(self.position)
        elif self.cut and not self.exporting:
            self.begin(self.cut.ranges(self.frame) or self.spans)

    def begin(self, spans, join=False):
        self.pause()
        self.playback = Playback(self.cut, spans)
        self.segment = 0
        self.play.configure(text="Pause")
        self.restart = self.cut.times[spans[0][0]]
        if join:
            if self.pending:
                self.pending.cancel()
            self.slider.state(["disabled"])
            self.status.configure(text="Preparing join with sound…" if self.cut.samples is not None else "Preparing join…")
            self.pending = self.worker.submit(self.prepare_join, spans, self.playback, self.amount.get())
        else:
            self.request(self.restart)

    def show(self, result):
        image, self.position = result
        self.frame = self.cut.frame_at(self.position)
        self.target_frame = self.frame
        self.cursor.set(self.position)
        self.move_cursor()
        self.clock.configure(text=f"{self.position:.3f} s   ·   {self.frame+1} / {self.cut.end}")
        image.thumbnail((self.picture.winfo_width(), self.picture.winfo_height()))
        self.picture.image = ImageTk.PhotoImage(image)
        self.picture.configure(image=self.picture.image)
        self.status.configure(text=f"{torch.cuda.get_device_name()}   ·   {self.video.width} × {self.video.height}")
        self.save.state(["!disabled"])
        self.flag.state(["!disabled"])
        if self.playback and self.playback.origin is None and self.playback.stream is None:
            self.playback.start()

    def tick(self):
        # Audio drives the clock. Drop late preview frames instead of stretching speech.
        position = self.playback.position()
        if position is None:
            self.pause()
            self.seek(self.restart)
            return
        segment, seconds = position
        target = self.cut.frame_at(seconds)
        if segment != self.segment or target > self.frame:
            if self.join_frames:
                self.show(self.join_frames[target])
            else:
                self.request(self.cut.times[target], segment == self.segment)
            self.segment = segment

    def export(self):
        if self.fixing:
            return
        if self.exporting:
            self.cancel.set()
            return
        self.pause()
        uhd = self.resolution.current() == 1
        suffix = '-voice' if self.cut.voice else '-blur'
        default = self.source.stem + ('-cut' if self.cut.edits else suffix) + ('-4K.mp4' if uhd else '.mp4')
        voice = f"{round(self.strength.get())}%" if self.cut.voice else "Off"
        sections = "section" if len(self.spans) == 1 else "sections"
        summary = (f"{self.resolution.get()}   ·   {self.output_duration:.2f} s   ·   {len(self.spans)} retained {sections}\n"
                   f"Fix voice: {voice}   ·   Background blur: {self.amount.get()}%")
        if self.cut.bypass:
            summary += "\nOriginal audio is for preview only. Export will use Fix voice."
        if not messagebox.askokcancel("Export MP4", summary, parent=self.root):
            return
        path = filedialog.asksaveasfilename(initialdir=self.source.parent, initialfile=default,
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
        self.resolution.state(["disabled"])
        for control in self.controls:
            control.state(["disabled"])
        self.pending = self.worker.submit(export_clip, self.effect, self.source, Path(path), self.amount.get(),
                                          self.cancel, self.update_progress,
                                          self.cut if self.cut.edits or self.cut.voice else None, uhd)

    def update_progress(self, seconds):
        self.progress = min(99, int(seconds / self.output_duration * 100))

    def poll(self):
        if self.fixing and self.fixing.done():
            future, self.fixing = self.fixing, None
            try:
                future.result()
                self.adjust_voice(self.strength.get() or 65)
            except Exception as error:
                messagebox.showerror("Fix voice", str(error))
            self.voice_controls()
            if self.current is not None:
                self.save.state(["!disabled"])
        if self.exporting:
            self.status.configure(text=f"Exporting   ·   {self.progress}%")
        if self.indexing and self.indexing.done():
            future, self.indexing = self.indexing, None
            try:
                self.cut = future.result()
                self.duration = self.cut.times[-1]
                self.timeline.configure(to=self.duration)
                self.bounds = [0, self.cut.end]
                for control in self.controls:
                    control.state(["!disabled"])
                for control in (self.play, self.save, self.flag):
                    control.state(["disabled"])
                self.refresh_edits()
                self.voice_controls()
                self.request(0)
            except Exception as error:
                messagebox.showerror("Open recording", str(error))
                self.close()
                return
        if self.playback and not self.pending:
            try:
                self.tick()
            except Exception as error:
                self.pause()
                messagebox.showerror("Playback", str(error))
        if self.pending and self.pending.done():
            future, self.pending = self.pending, None
            exporting = self.exporting
            if exporting:
                self.exporting = False
                self.save.configure(text="Export MP4")
                self.resolution.state(["!disabled"])
                for control in self.controls:
                    control.state(["!disabled"])
                self.voice_controls()
            try:
                result = future.result()
                if exporting:
                    self.refresh_edits()
                    self.status.configure(text="Export saved" if result else "Export cancelled")
                    if result:
                        messagebox.showinfo("Export complete", str(result))
                    self.request(self.position)
                else:
                    if isinstance(result, dict):
                        self.join_frames = result
                        result = next(iter(result.values()))
                    if result is None:
                        self.pause()
                        self.seek(self.position)
                    else:
                        self.play.state(["!disabled"])
                        self.show(result)
            except Exception as error:
                self.pause()
                self.status.configure(text="Export failed" if exporting else "Preview failed")
                messagebox.showerror("First Cut", str(error))
        if self.fixing:
            self.save.state(["disabled"])
        self.root.after(5 if self.playback else 15, self.poll)

    def close(self):
        self.pause()
        self.cancel.set()
        self.worker.shutdown(cancel_futures=True)
        if self.cut:
            self.cut.close()
        self.media.close()
        self.root.destroy()


if __name__ == "__main__":
    root = tk.Tk()
    try:
        Editor(root, Path(sys.argv[1]))
        root.mainloop()
    except Exception as error:
        messagebox.showerror("Background blur", str(error))
