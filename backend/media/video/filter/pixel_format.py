"""像素格式转换。

滤镜层的共同契约（同目录下 scaler / crop / rotate 等都实现它）：

    ``process(frame: Frame) -> Frame``

只做数据形态变换，不改变时间戳语义（默认沿用输入的 pts/duration）。
"""

from __future__ import annotations

from abc import ABC, abstractmethod

import numpy as np

from backend.media.frame import Frame, FrameDomain, PixelFormat


class BaseVideoFilter(ABC):
    """视频滤镜接口。"""

    name: str = ""

    @abstractmethod
    def process(self, frame: Frame) -> Frame:
        """输入一帧，输出一帧。"""

    def close(self) -> None:
        """释放资源；默认无资源可放。"""


def _pixels(frame: Frame) -> np.ndarray:
    if frame.domain is not FrameDomain.CPU:
        raise ValueError("GPU 帧需要先下载到 CPU")
    if frame.pixel_format not in (PixelFormat.BGRA, PixelFormat.RGBA, PixelFormat.RGB):
        raise ValueError(f"不支持的源像素格式: {frame.pixel_format}")
    channels = int(frame.pixel_format.bytes_per_pixel)
    if frame.linesize < frame.width * channels:
        raise ValueError("视频帧行宽不足")
    # 只读可见像素，行末对齐字节不属于下一个像素。
    return np.ndarray(
        (frame.height, frame.width, channels),
        dtype=np.uint8,
        buffer=frame.data,
        strides=(frame.linesize, channels, 1),
    )


def rgb_bytes(frame: Frame) -> bytes:
    """去掉透明度和行填充，供滤镜与 PNG 输出共用。"""
    pixels = _pixels(frame)
    rgb = pixels[..., 2::-1] if frame.pixel_format is PixelFormat.BGRA else pixels[..., :3]
    return rgb.tobytes()


def bgra_to_rgb(data: bytes, width: int, height: int) -> bytes:
    """兼容紧密排列的 BGRA 输入。"""
    return rgb_bytes(Frame(data=data, width=width, height=height))


class PixelFormatConverter(BaseVideoFilter):
    """在 BGRA / RGBA / RGB 之间转换。"""

    name = "pixel_format"

    def __init__(self, target: PixelFormat) -> None:
        if target not in (PixelFormat.BGRA, PixelFormat.RGBA, PixelFormat.RGB):
            raise ValueError(f"不支持的转换目标: {target}")
        self.target = target

    def process(self, frame: Frame) -> Frame:
        if frame.pixel_format is self.target:
            return frame

        if self.target is PixelFormat.RGB:
            out = rgb_bytes(frame)
        else:
            if frame.pixel_format is PixelFormat.RGB:
                raise ValueError("RGB -> BGRA/RGBA 请先补齐 alpha 通道")
            pixels = _pixels(frame)
            converted = np.empty_like(pixels, order="C")
            converted[..., :3] = pixels[..., 2::-1]
            converted[..., 3] = pixels[..., 3]
            out = converted.tobytes()

        return frame.with_data(out, pixel_format=self.target, linesize=0)
