"""Source-frame ranges and sample-accurate audio for First Cut."""
from bisect import bisect_right
from fractions import Fraction
import json
from pathlib import Path
from tempfile import NamedTemporaryFile, TemporaryFile
import time

import av
import numpy as np


RATE = 48000


def fix_voice(samples, output, cancel):
    """Reduce steady noise with one shared stereo mask, then gently level speech."""
    hop = 1024
    window = np.sqrt(np.hanning(2 * hop + 1)[:-1]).astype('f')
    frames = np.arange(0, len(samples), hop)
    power = np.empty(len(frames))
    for i in range(0, len(frames), 512):
        if cancel.is_set():
            return
        block = samples[i*hop:(i+512)*hop]
        full = len(block) // hop
        power[i:i+full] = np.square(block[:full*hop].reshape(full, -1), dtype='f').mean(axis=1)
        if len(block) % hop:
            power[i+full] = np.square(block[full*hop:], dtype='f').mean()
    # Sample the quietest sections. Limit subtraction when speech fills the clip.
    floor, reference = np.percentile(power, [10, 90])
    quiet = frames[power <= floor]
    quiet = quiet[quiet + 2*hop <= len(samples)]
    noise = 0
    if len(quiet):
        profile = np.stack([samples[i:i+2*hop] for i in quiet[::max(1, len(quiet)//256)]])
        spectrum = np.fft.rfft(profile * window[None, :, None], axis=1)
        noise = np.mean(abs(spectrum)**2, axis=(0, 2))
        noise *= min(1, reference / max(1, 16 * floor))

    # Smooth the speech envelope over ~400 ms. Stop boosting below the voice gate.
    envelope = np.convolve(np.pad(power, 9, mode='edge'), np.ones(19)/19, 'valid')
    target = max(1, reference * .4)
    gain = np.clip((target / np.maximum(envelope, 1))**.3, .55, 2)
    gain = 1 + (gain-1) * np.minimum(1, envelope / max(1, floor*8, target*.04))
    # Ease down room tone between words, including changing noise that the
    # spectrum learned from a nearly silent ending may have missed.
    local = np.convolve(np.pad(power, 2, mode='edge'), np.ones(5)/5, 'valid')
    gain *= np.clip((local / max(1, reference*.004))**.45, .32, 1)
    tail = np.zeros((hop, 2), dtype='f')
    for i in range(-hop, len(samples), 128*hop):
        if cancel.is_set():
            return
        stop = min(i + 128*hop, len(samples))
        block = np.pad(samples[max(0, i):stop+hop], ((max(0, -i), (-stop) % hop + hop), (0, 0)))
        frames_in = np.lib.stride_tricks.sliding_window_view(block, 2*hop, axis=0)[::hop]
        spec = np.fft.rfft(frames_in * window, axis=-1)
        energy = np.mean(abs(spec)**2, axis=1)
        mask = np.sqrt(np.clip(1 - 2*noise / np.maximum(energy, 1), .04, 1))
        # Smooth across neighbouring frequencies to avoid isolated ringing bins.
        padded = np.pad(mask, ((0, 0), (1, 1)), mode='edge')
        mask = (padded[:, :-2] + 2*mask + padded[:, 2:]) / 4
        audio = (np.fft.irfft(spec * mask[:, None, :], axis=-1) * window).transpose(0, 2, 1)
        audio[0, :hop] += tail
        audio[1:, :hop] += audio[:-1, hop:]
        tail = audio[-1, hop:].copy()
        left = max(i, 0)
        level = np.interp(np.arange(left, stop), frames + hop//2, gain)
        output[left:stop] = audio[:, :hop].reshape(-1, 2)[left-i:stop-i] * level[:, None]


def quiet_pauses(samples):
    """Yield interior pauses in samples. Keep the louder channel for stereo speech."""
    width = RATE // 100
    windows = samples[:len(samples) // width * width].reshape(-1, width, 2)
    # Limit scratch space on long 4K takes. -50 dBFS in both channels is quiet.
    quiet = np.empty(len(windows), dtype=bool)
    for i in range(0, len(windows), 1000):
        power = np.square(windows[i:i+1000], dtype=np.float32).mean(axis=1)
        quiet[i:i+1000] = power.max(axis=1) < 32768**2 * 10**-5
    edges = np.flatnonzero(np.diff(np.r_[False, quiet, False]))
    for a, b in edges.reshape(-1, 2):
        if a > 0 and b < len(quiet) and b - a > 150:
            yield int(a) * width, int(b) * width


def kept_ranges(edits, end):
    # A Keep list selects highlights. Explicit cuts take priority inside those highlights.
    keeps = sorted((a, b) for kind, a, b in edits if kind == "Keep")
    ranges = []
    for a, b in keeps or [(0, end)]:
        if ranges and a <= ranges[-1][1]:
            ranges[-1] = (ranges[-1][0], max(b, ranges[-1][1]))
        else:
            ranges.append((a, b))
    for kind, first, stop in edits:
        if kind in ("Cut", "Pause"):
            pieces = []
            for a, b in ranges:
                if a < first:
                    pieces.append((a, min(first, b)))
                if b > stop:
                    pieces.append((max(stop, a), b))
            ranges = pieces
    return ranges


class Timeline:
    def __init__(self, source, cancel):
        self.path = source.with_suffix(source.suffix + ".firstcut.json")
        self.samples = None
        self.fixed = None
        self.voice = None
        self.bypass = False
        self.peaks = []
        self.pauses = []
        self.undo = []
        with av.open(str(source)) as media:
            video = media.streams.video[0]
            self.base = video.time_base
            self.start = video.start_time or 0
            # MP4 packets are in decode order. Sort by presentation time for B-frames and VFR.
            stamps = []
            for packet in media.demux(video):
                if cancel.is_set():
                    return
                if packet.pts is not None and packet.pts >= self.start:
                    stamps.append((packet.pts, packet.duration))
            stamps.sort()
            if not stamps:
                raise ValueError("No video timestamps found.")
            self.pts = [pts for pts, _ in stamps]
            last, duration = stamps[-1]
            self.pts.append(max(last + 1, self.start + (video.duration or 0),
                                last + (duration or 1)))
            self.end = len(stamps)
            self.times = [float((pts - self.start) * self.base) for pts in self.pts]
            self.bounds = [round((pts - self.start) * self.base * RATE) for pts in self.pts]
        self.edits = []
        if self.path.exists():
            saved = json.loads(self.path.read_text(encoding="utf-8"))
            if saved["frames"] != self.end or saved["duration"] != self.bounds[-1]:
                raise ValueError("The saved edits belong to a different recording. Check the .firstcut.json file.")
            self.edits = saved["edits"]
        with av.open(str(source)) as media:
            if media.streams.audio:
                self.decode_audio(media, cancel)
        if self.samples is not None and not cancel.is_set():
            self.pauses = list(quiet_pauses(self.samples))
            if not self.path.exists():
                self.edits = self.pause_edits()
                if self.edits:
                    self.undo.append([])
        self.validate(self.edits)

    def pause_at(self, first, stop):
        for a, b in self.pauses:
            if a <= self.bounds[first] and self.bounds[stop] <= b:
                return a, b
        raise ValueError("This pause no longer matches the audio. Check the recording and saved edits.")

    def pause_edits(self):
        additions = []
        spans = self.ranges()
        for start, stop in self.pauses:
            # Leave a quarter second on either side and snap to real video timestamps.
            first = self.frame_at((start + RATE // 4) / RATE)
            target = self.bounds[first] + stop - start - RATE // 2
            index = min(self.end, bisect_right(self.bounds, target))
            end = min((index - 1, index), key=lambda i: abs(self.bounds[i] - target))
            if (0 < first < end < self.end and self.bounds[first] >= start and self.bounds[end] <= stop
                    and any(self.bounds[a] <= start and stop <= self.bounds[b] for a, b in spans)):
                additions.append(["Pause", first, end])
        return additions

    def decode_audio(self, media, cancel):
        # A disk-backed PCM cache lets playback jump without seeking an AAC decoder at each join.
        self.cache = TemporaryFile()
        self.cache.truncate(self.bounds[-1] * 4)
        self.samples = np.memmap(self.cache, dtype=np.int16, mode="r+", shape=(self.bounds[-1], 2))
        converter = av.AudioResampler(format="s16", layout="stereo", rate=RATE)
        for packet in media.demux(audio=0):
            if cancel.is_set():
                return
            for frame in packet.decode():
                for part in converter.resample(frame):
                    self.write_audio(part)
        for part in converter.resample(None):
            self.write_audio(part)
        width = max(1, len(self.samples) // 4000)
        values = self.samples[:len(self.samples) // width * width].reshape(-1, width * 2)
        self.peaks = np.maximum(values.max(axis=1).astype(float), -values.min(axis=1).astype(float))
        self.peaks /= max(1, self.peaks.max())

    def write_audio(self, frame):
        offset = round((frame.pts * frame.time_base - self.start * self.base) * RATE)
        first, stop = max(0, offset), min(len(self.samples), offset + frame.samples)
        if stop > first:
            self.samples[first:stop] = frame.to_ndarray().reshape(-1, 2)[first-offset:stop-offset]

    def validate(self, edits):
        for kind, a, b in edits:
            if kind not in ("Cut", "Keep", "Pause") or type(a) != int or type(b) != int or not 0 <= a < b <= self.end:
                raise ValueError("Invalid First Cut range.")
            if kind == "Pause":
                self.pause_at(a, b)
        if not kept_ranges(edits, self.end):
            raise ValueError("Keep at least one video frame.")

    def save(self, edits, undo=False):
        self.validate(edits)
        data = {"frames": self.end, "duration": self.bounds[-1], "edits": edits}
        with NamedTemporaryFile(dir=self.path.parent, delete=False) as temp:
            temp.write(json.dumps(data).encode())
        try:
            Path(temp.name).replace(self.path)
        finally:
            Path(temp.name).unlink(missing_ok=True)
        if undo:
            self.undo.pop()
        else:
            self.undo.append(self.edits)
        self.edits = edits

    def frame_at(self, seconds):
        return max(0, min(self.end - 1, bisect_right(self.times, seconds) - 1))

    def ranges(self, start=0, stop=None):
        stop = self.end if stop is None else stop
        return [(max(a, start), min(b, stop)) for a, b in kept_ranges(self.edits, self.end)
                if a < stop and b > start]

    def prepare_voice(self, cancel):
        cache = TemporaryFile()
        try:
            fixed = np.memmap(cache, dtype='f', mode='w+', shape=self.samples.shape)
            fix_voice(self.samples, fixed, cancel)
            if cancel.is_set():
                return
            # Measure active 100 ms windows only. The three terms give the
            # power of any slider mix without scanning the file on each drag.
            width = RATE // 10
            powers = []
            for i in range(0, len(fixed), width):
                if cancel.is_set():
                    return
                dry = self.samples[i:i+width].astype('f')
                wet = fixed[i:i+width]
                powers.append((np.mean(dry*dry), np.mean(dry*wet), np.mean(wet*wet)))
            levels = np.array(powers, dtype=float)
            active = levels[:, 0] >= np.percentile(levels[:, 0], 95) * .01
            self.voice_power = levels[active].mean(axis=0)
            self.fixed = fixed
        finally:
            cache.close()

    def set_voice(self, strength):
        mix = strength / 100
        dry, cross, wet = self.voice_power
        power = dry*(1-mix)**2 + 2*cross*mix*(1-mix) + wet*mix**2
        gain = np.sqrt(dry / power) if power > 0 else 1
        self.voice = (gain*(1-mix), gain*mix) if strength else None

    def audio_slice(self, start, stop, preview=False):
        original = self.samples[start:stop]
        mix = self.voice
        if not mix or (preview and self.bypass):
            return original
        audio = original * mix[0] + self.fixed[start:stop] * mix[1]
        # Round off occasional boosted peaks before converting to 16-bit PCM.
        peaks = abs(audio) > 30000
        audio[peaks] = np.sign(audio[peaks]) * (30000 + 2767*np.tanh((abs(audio[peaks])-30000)/2767))
        return np.rint(audio).astype(np.int16)

    def audio_blocks(self, ranges):
        offset = 0
        for a, b in ranges:
            for i in range(self.bounds[a], self.bounds[b], 4096):
                block = self.audio_slice(i, min(i + 4096, self.bounds[b]))
                frame = av.AudioFrame.from_ndarray(block.reshape(1, -1), format="s16", layout="stereo")
                frame.sample_rate = RATE
                frame.pts, frame.time_base = offset, Fraction(1, RATE)
                offset += len(block)
                yield frame

    def close(self):
        self.fixed = None
        if self.samples is not None:
            self.samples = None
            self.cache.close()


class Playback:
    def __init__(self, timeline, ranges):
        self.timeline = timeline
        self.ranges = [(timeline.bounds[a], timeline.bounds[b]) for a, b in ranges]
        self.stream = None
        self.origin = None
        self.index = 0
        self.cursor = self.ranges[0][0]

    def fill(self, output, count, timing, status):
        if self.origin is None:
            self.origin = timing.outputBufferDacTime
        output.fill(0)
        written = 0
        while written < count and self.index < len(self.ranges):
            end = self.ranges[self.index][1]
            size = min(count - written, end - self.cursor)
            output[written:written + size] = self.timeline.audio_slice(self.cursor, self.cursor + size, preview=True)
            self.cursor += size
            written += size
            if self.cursor == end:
                self.index += 1
                if self.index < len(self.ranges):
                    self.cursor = self.ranges[self.index][0]

    def start(self):
        self.origin = time.monotonic()
        if self.timeline.samples is not None:
            try:
                import sounddevice as sd
            except ImportError as error:
                raise RuntimeError("Install preview audio in the viewer folder with "
                                   r"blur\Scripts\python.exe -m pip install sounddevice==0.5.2") from error
            self.origin = None
            self.stream = sd.OutputStream(samplerate=RATE, channels=2, dtype="int16", callback=self.fill)
            self.stream.start()

    def position(self):
        now = self.stream.time if self.stream else time.monotonic()
        elapsed = max(0, round((now - self.origin) * RATE)) if self.origin is not None else 0
        for i, (a, b) in enumerate(self.ranges):
            if elapsed < b - a:
                return i, (a + elapsed) / RATE
            elapsed -= b - a
        return None

    def stop(self):
        if self.stream:
            self.stream.abort()
            self.stream.close()
            self.stream = None
