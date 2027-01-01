"""GPU smoke test: run with the editor environment and a short SDR talking-head MP4."""
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from threading import Event

import av
import numpy as np

sys.path.insert(0, str(Path(sys.prefix).parent))
from blur_editor import Portrait, export_clip


def inspect(path):
    with av.open(str(path)) as media:
        frames = [(frame.pts * frame.time_base, frame.width, frame.height) for frame in media.decode(video=0)]
    with av.open(str(path)) as media:
        audio = [(packet.pts * packet.time_base, bytes(packet))
                 for packet in media.demux(audio=0) if packet.size] if media.streams.audio else []
    return frames, audio


def check(source):
    effect = Portrait()
    with av.open(str(source)) as media:
        frames = media.decode(video=0)
        frame = next(frames)
        effect.read(frame, preview=True)
        assert all(state.grad_fn is None for state in effect.state), "GPU history accumulates across frames"
        original = effect.pixels(0)
        blurred = effect.pixels(70)
        assert np.abs(original.astype(float) - blurred).mean() > 0.5, "Use a detailed background"
        effect.read(next(frames), preview=True)
        assert effect.previous is not None and effect.last_alpha is not None
        assert effect.last_alpha.isfinite().all() and effect.last_alpha.grad_fn is None
        effect.reset()
        assert effect.previous is None and effect.last_image is None and effect.last_alpha is None
        effect.read(frame, preview=True)
        assert np.allclose(effect.pixels(70), blurred, atol=1), "Seeking carried an earlier outline forward"
    cancel = Event()
    with TemporaryDirectory() as folder:
        output = Path(folder) / "copy.mp4"
        export_clip(effect, source, output, 35, cancel, lambda seconds: cancel.set())
        assert not output.exists()
        cancel.clear()
        export_clip(effect, source, output, 35, cancel, lambda seconds: None)
        assert inspect(source) == inspect(output), "Frame timing, dimensions or audio changed"
        # Reproduce Android's audio-first packet order even on a video-first fixture.
        with av.open(str(source)) as media:
            if media.streams.audio:
                leading = Path(folder) / "audio-first.mp4"
                with av.open(str(leading), "w") as mux:
                    video, audio = media.streams.video[0], media.streams.audio[0]
                    tracks = {track.index: mux.add_stream_from_template(track) for track in (video, audio)}
                    for packet in media.demux(video, audio):
                        if packet.dts is None:
                            continue
                        if packet.stream == video:
                            delay = int(0.25 / video.time_base)
                            packet.pts += delay
                            packet.dts += delay
                        packet.stream = tracks[packet.stream.index]
                        mux.mux(packet)
                with av.open(str(leading)) as clip:
                    assert next(clip.demux()).stream.type == "audio"
                rendered = Path(folder) / "audio-first-render.mp4"
                export_clip(effect, leading, rendered, 20, cancel, lambda seconds: None)
                assert inspect(leading) == inspect(rendered)
        try:
            export_clip(effect, source, output, 35, cancel, lambda seconds: None)
        except FileExistsError:
            pass
        else:
            raise AssertionError("Existing file overwritten")
    print("Blur, cancellation, frame timing, dimensions, audio and overwrite protection passed.")


if __name__ == "__main__":
    check(Path(sys.argv[1]))
