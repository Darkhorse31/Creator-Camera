"""Run under the viewer GPU environment. A red section with an 880 Hz tone must disappear."""
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
from types import SimpleNamespace
from fractions import Fraction
import sys

import av
import numpy as np

sys.path.insert(0, str(Path(sys.prefix).parent))
from blur_editor import export_clip
from first_cut import Timeline, Playback, RATE, kept_ranges, quiet_pauses


class Clean:
    def reset(self):
        pass

    def read(self, frame):
        self.frame = frame

    def pixels(self, strength):
        return self.frame.to_ndarray(format="rgb24")


def fixture(path, pause=False):
    with av.open(str(path), "w") as out:
        video = out.add_stream("h264_nvenc", rate=30)
        video.width, video.height, video.pix_fmt = 320, 180, "yuv420p"
        audio = out.add_stream("aac", rate=RATE)
        audio.layout = "stereo"
        for i in range(90):
            image = np.zeros((180, 320, 3), np.uint8)
            image[:, :, (1, 0, 2)[i // 30]] = 220
            image[:60, :, :] = i * 2
            frame = av.VideoFrame.from_ndarray(image, format="rgb24")
            frame.pts, frame.time_base = i, Fraction(1, 30)
            out.mux(video.encode(frame))
            frequency = (440, 880, 660)[i // 30]
            t = np.arange(i*1600, (i+1)*1600) / RATE
            wave = (0.08 * np.sin(2*np.pi*frequency*t)).astype(np.float32)
            if pause and 15 <= i < 75:
                wave.fill(0)
            samples = av.AudioFrame.from_ndarray(np.stack([wave, wave]), format="fltp", layout="stereo")
            samples.pts, samples.time_base, samples.sample_rate = i*1600, Fraction(1, RATE), RATE
            out.mux(audio.encode(samples))
        out.mux(video.encode())
        out.mux(audio.encode())


def check_pauses(source):
    # One active channel is enough to protect speech.
    audio = np.zeros((RATE * 9, 2), dtype=np.int16)
    audio[RATE:RATE*8, 1] = 3000
    audio[2*RATE:7*RATE//2] = 0
    audio[4*RATE:6*RATE] = 0
    assert list(quiet_pauses(audio)) == [(4*RATE, 6*RATE)]
    assert not list(quiet_pauses(audio * 0))

    fixture(source, pause=True)
    cancel = Event()
    cut = Timeline(source, cancel)
    assert len(cut.edits) == 1
    kind, a, b = cut.edits[0]
    assert kind == "Pause" and b - a == 45
    assert cut.pause_edits() == []
    cut.save([["Pause", a + 3, b]])
    cut.close()
    cut = Timeline(source, cancel)
    assert cut.edits == [["Pause", a + 3, b]]
    cut.save([])
    cut.close()
    cut = Timeline(source, cancel)
    assert cut.ranges() == [(0, 90)] and len(cut.pause_edits()) == 1
    cut.save([["Cut", 40, 45]])
    assert not cut.pause_edits(), "Auto shortening overlaps a manual cut"
    cut.close()
    print("Pause threshold, stereo, trim, restore and saved manual cuts passed.")


def check_voice(source):
    cut = Timeline(source, Event())
    # Known room tone, then quiet and loud foreground at the same frequency.
    rng = np.random.default_rng(42)
    noise = rng.normal(0, 220, cut.samples.shape)
    tone = np.sin(2*np.pi*300*np.arange(RATE)/RATE)
    noise[RATE:2*RATE] += tone[:, None]*2000
    noise[2*RATE:] += tone[:, None]*11000
    cut.samples[:] = noise
    cut.prepare_voice(Event())
    original = cut.samples.copy()
    def rms(x):
        return np.sqrt(np.mean(np.square(x, dtype=float)))

    for strength in (0, 65, 100):
        cut.set_voice(strength)
        fixed = cut.audio_slice(0, len(original))
        if not strength:
            assert np.array_equal(original, fixed)
            continue
        assert rms(fixed[:RATE//2]) < .8*rms(original[:RATE//2])
        assert rms(fixed[RATE:2*RATE]) > rms(original[RATE:2*RATE])
        assert abs(20*np.log10(rms(fixed[RATE:])/rms(original[RATE:]))) < .1
        cut.bypass = True
        assert np.array_equal(cut.audio_slice(0, RATE, preview=True), original[:RATE])
        encoded = np.concatenate([f.to_ndarray().reshape(-1, 2) for f in cut.audio_blocks(cut.ranges())])
        assert np.array_equal(encoded, fixed)
        cut.bypass = False
        buffer = np.empty_like(original)
        Playback(cut, cut.ranges()).fill(buffer, len(buffer), SimpleNamespace(outputBufferDacTime=0), None)
        assert np.array_equal(buffer, fixed)
    assert np.array_equal(cut.samples, original)
    cut.close()
    print("Noise reduction, speech leveling, matched gain and preview/export comparison passed.")


def pitch(signal):
    return np.fft.rfftfreq(len(signal), 1 / RATE)[np.abs(np.fft.rfft(signal)).argmax()]


def check_uhd(source):
    class TrackHistory(Clean):
        def reset(self):
            self.fresh = True

        def read(self, frame):
            if self.fresh:
                starts.append(frame.pts)
                self.fresh = False
            super().read(frame)

    cancel = Event()
    cut = Timeline(source, cancel)
    cut.edits = [["Keep", 2, 6], ["Keep", 38, 42], ["Keep", 79, 83]]
    cut.prepare_voice(cancel)
    cut.set_voice(85)
    cut.bypass = True  # A/B preview must never disable the selected export mix.
    starts = []
    output = source.with_name("uhd.mp4")
    export_clip(TrackHistory(), source, output, 20, cancel, lambda _: None, cut, uhd=True)
    assert starts == [cut.pts[a] for a, _ in cut.ranges()]
    with av.open(str(output)) as media:
        frames = [(f.width, f.height, f.time) for f in media.decode(video=0)]
        assert len(frames) == 12
        assert all((w, h) == (3840, 2160) and abs(t - i/30) < .0001
                   for i, (w, h, t) in enumerate(frames))
    with av.open(str(output)) as media:
        actual = np.concatenate([f.to_ndarray()[0] for f in media.decode(audio=0)])
    expected = np.concatenate([cut.audio_slice(cut.bounds[a], cut.bounds[b])[:, 0] for a, b in cut.ranges()])
    assert abs(len(actual) - len(expected)) < 1024
    assert np.corrcoef(actual[:len(expected)], expected)[0, 1] > .98
    cut.close()
    print("4K, three retained sections, two blur resets and synchronized Fix voice passed.")


def check(source):
    cancelled = Event()
    cut = Timeline(source, cancelled)
    assert cut.end == 90
    assert kept_ranges([["Keep", 0, 20], ["Keep", 16, 30], ["Cut", 8, 13]], 90) == [(0, 8), (13, 30)]
    cut.save([["Cut", 29, 61]])
    cut.save([["Cut", 30, 60]])
    cut.save(cut.undo[-1], undo=True)
    cut.close()
    cut = Timeline(source, cancelled)
    assert cut.ranges() == [(0, 29), (61, 90)]
    preview = Playback(cut, cut.ranges())
    buffer = np.zeros((92800, 2), dtype=np.int16)
    preview.fill(buffer, len(buffer), SimpleNamespace(outputBufferDacTime=10), None)
    assert np.array_equal(buffer, np.concatenate([cut.samples[:46400], cut.samples[97600:]]))
    assert pitch(buffer[:38400, 0]) == 440 and pitch(buffer[-38400:, 0]) == 660
    output = source.with_name("output.mp4")
    export_clip(Clean(), source, output, 0, cancelled, lambda _: None, cut)
    with av.open(str(output)) as media:
        frames = list(media.decode(video=0))
        assert len(frames) == 58
        assert all(abs(f.time - i / 30) < 0.0001 for i, f in enumerate(frames))
        colours = [f.to_ndarray(format="rgb24")[100, 100].argmax() for f in frames]
        assert colours == [1]*29 + [2]*29
        print("Decoded output", len(frames), media.duration / av.time_base, media.streams.audio[0].duration)
    with av.open(str(output)) as media:
        audio = np.concatenate([f.to_ndarray()[0] for f in media.decode(audio=0)])
        assert pitch(audio[:38400]) == 440 and pitch(audio[46400:84800]) == 660
        assert abs(len(audio) - len(buffer)) < 1024
    cut.close()
    print("Saved cuts, undo, sample selection, colours, timing and exported tones passed.")


if __name__ == "__main__":
    with TemporaryDirectory() as folder:
        check_pauses(Path(folder) / "pause.mp4")
        sample = Path(folder) / "sample.mp4"
        fixture(sample)
        check_voice(sample)
        check(sample)
        check_uhd(sample)
