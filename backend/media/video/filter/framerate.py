"""帧率调整（丢帧 / 补帧）。

远端屏幕静止时采集端仍会以固定频率出帧，全部编码会浪费码率；这里按目标帧率
决定这一帧是「送」还是「丢」，并保证时间戳单调递增。

补帧只在目标帧率高于源帧率时才会发生，且必须是「上一个已发出的帧」——
用未来帧补会破坏时间顺序。
"""

from __future__ import annotations

import math

from backend.media.frame import Frame
from backend.media.video.filter.pixel_format import BaseVideoFilter


class FrameRateAdapter(BaseVideoFilter):
    name = "framerate"

    def __init__(self, target_fps: float, *, allow_duplicate: bool = False) -> None:
        if not math.isfinite(target_fps) or target_fps <= 0:
            raise ValueError("目标帧率必须是有限正数")
        self.target_fps = target_fps
        self.allow_duplicate = allow_duplicate
        self._origin_pts = 0
        self._last_input_pts = 0
        self._last_slot = -1
        self._last_frame: Frame | None = None
        self._dropped = 0
        self._duplicated = 0

    @property
    def stats(self) -> dict[str, int]:
        return {"dropped": self._dropped, "duplicated": self._duplicated}

    def _continuous(self, frame: Frame, last: Frame) -> bool:
        return (
            frame.pts >= self._last_input_pts
            and frame.timebase == last.timebase
            and frame.width == last.width
            and frame.height == last.height
            and frame.pixel_format is last.pixel_format
            and frame.domain is last.domain
            and frame.stream_id == last.stream_id
        )

    def _slot(self, frame: Frame) -> int:
        # 锚定首帧，容许采集时间戳四舍五入产生半个 tick 的误差。
        elapsed = frame.pts - self._origin_pts
        return int((elapsed + 0.5) * self.target_fps * frame.timebase.num / frame.timebase.den)

    def process(self, frame: Frame) -> Frame:
        """兼容逐帧滤镜：提前帧仍显示上一帧；编码侧应使用 select。"""
        return self.select(frame) or self._last_frame or frame

    def select(self, frame: Frame) -> Frame | None:
        """每个目标时间格只送出第一帧，提前到达不等于时间戳回退。"""
        last = self._last_frame
        if last is None:
            self._dropped = self._duplicated = 0
        if last is None or not self._continuous(frame, last):
            self._origin_pts = frame.pts
            self._last_slot = -1
        self._last_input_pts = frame.pts
        slot = self._slot(frame)
        if slot <= self._last_slot:
            self._dropped += 1
            return None
        self._last_slot = slot
        self._last_frame = frame
        return frame

    def duplicate_if_needed(self, frame: Frame) -> list[Frame]:
        """只用同一连续流的上一帧补齐空格，一次最多补四帧。"""
        last = self._last_frame
        if not self.allow_duplicate or last is None or not self._continuous(frame, last):
            return [frame]
        copies = min(4, self._slot(frame) - self._last_slot - 1)
        if copies <= 0:
            return [frame]
        data = last.data if last.owner is not None else bytes(last.data)
        output = []
        previous_pts = last.pts
        for slot in range(self._last_slot + 1, self._last_slot + copies + 1):
            pts = self._origin_pts + frame.timebase.ticks(slot / self.target_fps)
            if previous_pts < pts < frame.pts:
                output.append(last.with_data(data, pts=pts))
                previous_pts = pts
        self._duplicated += len(output)
        output.append(frame)
        return output

    def close(self) -> None:
        self._last_frame = None
