"""Pixel layout and frame selection through the file encoder boundary."""

import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from backend.bootstrap import build_send_resources
from backend.config.schema import AppConfig
from backend.media.frame import Frame, FrameDomain, PixelFormat
from backend.media.timebase import Timebase
from backend.media.video.filter.framerate import FrameRateAdapter
from backend.media.video.filter.pixel_format import PixelFormatConverter
from backend.media.video.render.image_sink import ImageSinkRenderer
from backend.pipeline.video_pipeline import _STOP, VideoPipeline


def pixel(pts=0, **changes):
    return Frame(data=b"abcd", width=1, height=1, pts=pts, **changes)


class PixelFormatTests(unittest.TestCase):
    def test_bgra_rgba_roundtrip_ignores_padding_and_preserves_alpha(self):
        first, second = bytes((10, 20, 30, 0)), bytes((40, 50, 60, 123))
        for pad in (b"", b"pad!"):
            with self.subTest(padding=len(pad)):
                source = Frame(
                    data=memoryview(first + pad + second + pad),
                    width=1,
                    height=2,
                    linesize=4 + len(pad),
                    pts=1234,
                    duration=56,
                )
                rgba = PixelFormatConverter(PixelFormat.RGBA).process(source)
                self.assertEqual(rgba.data, bytes((30, 20, 10, 0, 60, 50, 40, 123)))
                self.assertEqual((rgba.linesize, rgba.pts, rgba.duration), (4, 1234, 56))
                self.assertEqual(
                    PixelFormatConverter(PixelFormat.BGRA).process(rgba).data, first + second
                )
                for image in (source, rgba):
                    rgb = PixelFormatConverter(PixelFormat.RGB).process(image)
                    self.assertEqual(rgb.linesize, 3)
                    self.assertEqual(rgb.data, bytes((30, 20, 10, 60, 50, 40)))
                    self.assertEqual(ImageSinkRenderer._to_rgb(image), rgb.data)

    def test_rejects_invalid_stride_truncation_and_gpu_readback(self):
        for source in (
            pixel(linesize=3),
            pixel(domain=FrameDomain.D3D11),
            Frame(b"abc", width=1, height=1),
        ):
            with self.assertRaises(ValueError):
                PixelFormatConverter(PixelFormat.RGBA).process(source)


class FrameRateTests(unittest.TestCase):
    def test_fractional_cadence_keeps_fixed_origin(self):
        rate = FrameRateAdapter(24)
        inputs = [pixel(123 + n * 1500) for n in range(60)]
        selected = [f for f in inputs if rate.process(f) is f]
        self.assertEqual(len(selected), 24)
        self.assertEqual(rate.stats["dropped"], 36)
        rounded = FrameRateAdapter(60)
        for n in range(100):
            frame = pixel(round(n * 1000 / 60), timebase=Timebase.milliseconds())
            self.assertIs(rounded.select(frame), frame)

    def test_early_input_is_not_a_rewind_but_real_discontinuities_restart(self):
        rate = FrameRateAdapter(30)
        first = pixel(100)
        self.assertIs(rate.process(first), first)
        self.assertIs(rate.process(pixel(2000)), first)
        for frame in (
            pixel(1500),
            pixel(1500, stream_id=2),
            Frame(b"abcdefgh", width=2, height=1, pts=1500, stream_id=2),
        ):
            self.assertIs(rate.select(frame), frame)
        rate.close()
        self.assertIs(rate.select(frame), frame)

    def test_gap_fill_is_bounded_and_never_crosses_streams(self):
        rate = FrameRateAdapter(30, allow_duplicate=True)
        rate.process(pixel())
        future = pixel(90000)
        frames = rate.duplicate_if_needed(future)
        self.assertEqual([f.pts for f in frames], [3000, 6000, 9000, 12000, 90000])
        self.assertIs(frames[-1], future)
        self.assertEqual(len(rate.duplicate_if_needed(pixel(90000, stream_id=1))), 1)
        for invalid in (0, -1, float("nan"), float("inf")):
            with self.assertRaises(ValueError):
                FrameRateAdapter(invalid)

    def test_encoder_does_not_repeat_a_held_frame(self):
        capture = Mock()
        capture.config.fps = 60
        encoder = Mock()
        encoder.encode.return_value = encoder.flush.return_value = []
        pipeline = VideoPipeline(
            capture, lambda *_: encoder, Mock(), filters=[FrameRateAdapter(30)]
        )

        def feed(*_):
            for pts in (0, 2999, 3000):
                pipeline._offer((pixel(pts), time.perf_counter()))
            pipeline._offer(_STOP)

        pipeline._capture_loop = feed
        stats = pipeline.run()
        self.assertEqual([c.args[0].pts for c in encoder.encode.call_args_list], [0, 3000])
        self.assertEqual((stats.frames_encoded, stats.frames_dropped), (2, 1))
        self.assertEqual(pipeline.stream.framerate, 30)

    def test_capture_grid_replaces_source_timebase_as_well_as_pts(self):
        capture = Mock()
        capture.config.fps = 60
        capture.read.return_value = pixel(timebase=Timebase.milliseconds(), duration=17)
        encoder = Mock()
        encoder.encode.return_value = encoder.flush.return_value = []
        pipeline = VideoPipeline(
            capture, lambda *_: encoder, Mock(), filters=[FrameRateAdapter(30)]
        )
        pipeline.run(max_frames=3)
        encoded = [call.args[0] for call in encoder.encode.call_args_list]
        self.assertEqual([f.pts for f in encoded], [0, 3000])
        self.assertTrue(
            all(f.timebase == pipeline.stream.timebase and f.duration == 1530 for f in encoded)
        )

    def test_file_sender_only_limits_an_explicit_lower_rate(self):
        with tempfile.TemporaryDirectory() as folder, patch("backend.bootstrap.build_capture"):
            config = AppConfig()
            config.transport.path = str(Path(folder) / "test.ts")
            for fps in (0, 30, 60, 24):
                config.encode.framerate = fps
                runtime = build_send_resources(config, Mock())
                try:
                    filters = runtime.get("pipeline").filters
                    self.assertEqual([f.target_fps for f in filters], [24] if fps == 24 else [])
                finally:
                    runtime.close()


if __name__ == "__main__":
    unittest.main()
