#!/usr/bin/env python3
"""
Reader (and simple renderer) for BooxNoter recordings — the raw material the app uploads for the
cloud to turn into explanation videos (SPEC §4.4).

A recording folder:
    manifest.json    notebook, clocks, audio segments, page geometry
    snapshot.sqlite  the notebook when recording started (same schema as a .bnote file)
    events.bin       append-only event log, format v1 (see RecCodec.kt; mirrored below)
    audio_000.ogg …  one audio file per on-air segment (Opus; .m4a AAC on devices without Opus)

Times are microseconds since the recording started (device monotonic clock). Everything between
a Pause and the next Resume is off-air: the video jumps straight to its result. "Air time" is the
video timeline (pauses cut out). The replay rules match Replay.kt in the app:
  - a freshly drawn stroke grows point by point from its own start time;
  - a stroke added again (undo) or moved appears whole at the event time;
  - removals, page switches and backgrounds apply at the event time.

Standard library only for reading. Rendering frames needs Pillow (pip install pillow).

    python3 booxnoter_rec.py summary REC_DIR
    python3 booxnoter_rec.py frame   REC_DIR AIR_SECONDS out.png
    python3 booxnoter_rec.py frames  REC_DIR OUT_DIR [--fps 15] [--width 1920]
        then: ffmpeg -framerate 15 -i OUT_DIR/%06d.png -i REC_DIR/audio_000.ogg ... out.mp4
"""
from __future__ import annotations

import json
import math
import sqlite3
import struct
import sys
import zlib
from dataclasses import dataclass, field
from pathlib import Path

# ---------------------------------------------------------------- page geometry (PageLayout.kt)
PORTRAIT_W, PORTRAIT_H = 1404.0, 1872.0
RECORD_W, RECORD_H, FRAME_H = 1872.0, 1404.0, 1053.0
TITLE_BAND = 150.0


# ---------------------------------------------------------------- strokes (StrokeCodec.kt v1)
@dataclass
class Stroke:
    id: int
    width: float
    xs: list[float]
    ys: list[float]
    ps: list[float]
    ts: list[int]  # ms since the stroke's first point


def _varint(b: bytes, pos: int) -> tuple[int, int]:
    shift = result = 0
    while True:
        byte = b[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return result, pos
        shift += 7


def _zigzag(u: int) -> int:
    return (u >> 1) ^ -(u & 1)


def decode_stroke(sid: int, width: float, blob: bytes) -> Stroke:
    if blob[0] != 1:
        raise ValueError(f"stroke encoding v{blob[0]} not supported")
    n, pos = _varint(blob, 1)
    cols = []
    for scale in (10.0, 10.0, 1023.0):
        acc, vals = 0, []
        for _ in range(n):
            u, pos = _varint(blob, pos)
            acc += _zigzag(u)
            vals.append(acc / scale)
        cols.append(vals)
    acc, ts = 0, []
    for _ in range(n):
        u, pos = _varint(blob, pos)
        acc += u
        ts.append(acc)
    return Stroke(sid, width, cols[0], cols[1], cols[2], ts)


# ---------------------------------------------------------------- events (RecCodec.kt v1)
EVENT_NAMES = {1: "Start", 2: "StrokesAdded", 3: "StrokesRemoved", 4: "StrokesReplaced", 5: "PageShown",
               6: "PageAdded", 7: "BackgroundChanged", 8: "Pause", 9: "Resume", 10: "Marker",
               11: "AudioSync", 12: "Stop"}


@dataclass
class Event:
    kind: str
    t: int
    data: dict = field(default_factory=dict)


class _Body:
    def __init__(self, b: bytes):
        self.b, self.pos = b, 0

    def v(self) -> int:
        x, self.pos = _varint(self.b, self.pos)
        return x

    def z(self) -> int:
        return _zigzag(self.v())

    def f(self) -> float:
        x = struct.unpack_from("<f", self.b, self.pos)[0]
        self.pos += 4
        return x

    def s(self) -> str:
        n = self.v()
        x = self.b[self.pos:self.pos + n].decode("utf-8")
        self.pos += n
        return x

    def stroke(self) -> tuple[int, Stroke]:
        sid, start, width = self.v(), self.z(), self.f()
        n = self.v()
        blob = self.b[self.pos:self.pos + n]
        self.pos += n
        return start, decode_stroke(sid, width, blob)


def read_events(path: Path) -> tuple[list[Event], bool]:
    """All intact events, and whether the log ended cleanly (False: cut off or corrupt tail)."""
    data = path.read_bytes()
    if data[:5] != b"BNREC" or data[5] != 1:
        raise ValueError("not a BooxNoter recording v1")
    pos, out = 6, []
    while pos < len(data):
        if pos + 4 > len(data):
            return out, False
        (length,) = struct.unpack_from("<I", data, pos)
        if length < 1 or pos + 8 + length > len(data):
            return out, False
        payload = data[pos + 4:pos + 4 + length]
        (crc,) = struct.unpack_from("<I", data, pos + 4 + length)
        if zlib.crc32(payload) & 0xFFFFFFFF != crc:
            return out, False
        pos += 8 + length
        kind, r = payload[0], _Body(payload[1:])
        name = EVENT_NAMES.get(kind)
        if name is None:
            continue  # newer record type
        t = r.v()
        d: dict = {}
        if kind == 1:
            d = {"wallMs": r.v(), "notebookId": r.s(), "pageId": r.v()}
        elif kind in (2, 4):
            d = {"pageId": r.v()}
            d["strokes"] = [r.stroke() for _ in range(r.v())]
        elif kind == 3:
            d = {"pageId": r.v()}
            d["ids"] = [r.v() for _ in range(r.v())]
        elif kind == 5:
            d = {"pageId": r.v()}
        elif kind == 6:
            d = {"pageId": r.v(), "width": r.f(), "height": r.f(), "background": r.s(), "afterPageId": r.v()}
        elif kind == 7:
            d = {"pageId": r.v(), "background": r.s()}
        elif kind == 9:
            d = {"segment": r.v()}
        elif kind == 11:
            d = {"segment": r.v(), "framePosition": r.v(), "sampleRate": r.v()}
        out.append(Event(name, t, d))
    return out, True


# ---------------------------------------------------------------- snapshot (.bnote schema)
@dataclass
class Page:
    id: int
    width: float
    height: float
    background: str


def read_snapshot(path: Path) -> tuple[dict[int, Page], dict[int, list[Stroke]]]:
    con = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
    try:
        pages = {pid: Page(pid, w, h, bg) for pid, w, h, bg in
                 con.execute("SELECT id, width, height, background FROM page ORDER BY ord")}
        strokes: dict[int, list[Stroke]] = {pid: [] for pid in pages}
        for sid, pid, width, blob in con.execute("SELECT id, page_id, width, data FROM stroke ORDER BY rowid"):
            strokes.setdefault(pid, []).append(decode_stroke(sid, width, blob))
        return pages, strokes
    finally:
        con.close()


# ---------------------------------------------------------------- replay (Replay.kt)
class Recording:
    def __init__(self, folder: str | Path):
        self.dir = Path(folder)
        self.manifest = json.loads((self.dir / "manifest.json").read_text("utf-8"))
        self.events, self.clean = read_events(self.dir / "events.bin")
        self.pages, self.initial = read_snapshot(self.dir / "snapshot.sqlite")
        for e in self.events:
            if e.kind == "PageAdded":
                self.pages[e.data["pageId"]] = Page(e.data["pageId"], e.data["width"], e.data["height"], e.data["background"])
        self.segments = self._segments()
        seen = {s.id for lst in self.initial.values() for s in lst}
        self._drawn = []  # (pageId, startUs, committedAt, stroke)
        for e in self.events:
            if e.kind == "StrokesAdded":
                for start, s in e.data["strokes"]:
                    if s.id not in seen:
                        seen.add(s.id)
                        self._drawn.append((e.data["pageId"], start, e.t, s))

    def _segments(self) -> list[tuple[int, int]]:
        out, on, end = [], (self.events[0].t if self.events else 0), (self.events[-1].t if self.events else 0)
        for e in self.events:
            if e.kind == "Pause":
                if on is not None and e.t > on:
                    out.append((on, e.t))
                on = None
            elif e.kind == "Resume" and on is None:
                on = e.t
            elif e.kind == "Stop":
                end = e.t
                if on is not None and e.t > on:
                    out.append((on, e.t))
                on = None
        if on is not None and end > on:
            out.append((on, end))
        return out

    @property
    def air_duration_us(self) -> int:
        return sum(b - a for a, b in self.segments)

    def session_time(self, air_us: int) -> int:
        left = air_us
        for a, b in self.segments:
            if left < b - a:
                return a + left
            left -= b - a
        return self.segments[-1][1] if self.segments else 0

    def frame(self, t: int) -> tuple[Page, list[Stroke]]:
        """Shown page and its strokes at session time t (half-drawn strokes cut to their drawn points)."""
        pages = {pid: {s.id: s for s in lst} for pid, lst in self.initial.items()}
        bgs = {pid: p.background for pid, p in self.pages.items() if pid in self.initial}
        shown = self.events[0].data.get("pageId") if self.events and self.events[0].kind == "Start" else next(iter(self.pages))
        for e in self.events:
            if e.t > t:
                break
            d = e.data
            if e.kind == "StrokesAdded":
                pages.setdefault(d["pageId"], {}).update({s.id: s for _, s in d["strokes"]})
            elif e.kind == "StrokesRemoved":
                for i in d["ids"]:
                    pages.get(d["pageId"], {}).pop(i, None)
            elif e.kind == "StrokesReplaced":
                m = pages.get(d["pageId"], {})
                for _, s in d["strokes"]:
                    if s.id in m:
                        m[s.id] = s
            elif e.kind == "PageShown":
                shown = d["pageId"]
            elif e.kind == "PageAdded":
                pages.setdefault(d["pageId"], {})
                bgs[d["pageId"]] = d["background"]
            elif e.kind == "BackgroundChanged":
                bgs[d["pageId"]] = d["background"]
        strokes = list(pages.get(shown, {}).values())
        for pid, start, committed, s in self._drawn:
            if pid == shown and start <= t < committed:
                elapsed = (t - start) // 1000
                n = sum(1 for x in s.ts if x <= elapsed)
                if n:
                    strokes.append(Stroke(s.id, s.width, s.xs[:n], s.ys[:n], s.ps[:n], s.ts[:n]))
        p = self.pages.get(shown, Page(shown, PORTRAIT_W, PORTRAIT_H, "blank"))
        return Page(p.id, p.width, p.height, bgs.get(shown, p.background)), strokes

    def summary(self) -> dict:
        kinds: dict[str, int] = {}
        for e in self.events:
            kinds[e.kind] = kinds.get(e.kind, 0) + 1
        return {
            "folder": str(self.dir), "notebook": self.manifest.get("notebookTitle"), "complete": self.manifest.get("complete"),
            "logEndsCleanly": self.clean, "events": kinds, "airSeconds": round(self.air_duration_us / 1e6, 2),
            "sessionSeconds": round((self.events[-1].t if self.events else 0) / 1e6, 2),
            "markersAirSeconds": [round(self.air_time(e.t) / 1e6, 2) for e in self.events if e.kind == "Marker"],
            "audio": self.manifest.get("audio"),
        }

    def air_time(self, t: int) -> int:
        air = 0
        for a, b in self.segments:
            if t < a:
                return air
            if t < b:
                return air + t - a
            air += b - a
        return air


# ---------------------------------------------------------------- rendering (InkRenderer.kt, simplified)
def half_width(width: float, p: float) -> float:
    p = min(max(p, 0.0), 1.0)
    return width * 0.5 * (0.35 + 0.65 * p ** 0.8)


def render(page: Page, strokes: list[Stroke], out_w: int = 1920):
    """Recording pages: only the 16:9 video frame. Other pages: the whole page, letterboxed into 16:9."""
    from PIL import Image, ImageDraw

    out_h = out_w * 9 // 16
    img = Image.new("L", (out_w, out_h), 255)
    if page.background == "record":
        sx = sy = out_w / page.width
        ox = oy = 0.0
    else:
        sx = sy = min(out_w / page.width, out_h / page.height)
        ox, oy = (out_w - page.width * sx) / 2, (out_h - page.height * sy) / 2
        img.paste(235, (0, 0, out_w, out_h))
        img.paste(255, (int(ox), int(oy), int(ox + page.width * sx), int(oy + page.height * sy)))
    d = ImageDraw.Draw(img)
    for s in strokes:
        pts = [(ox + x * sx, oy + y * sy, half_width(s.width, p) * sx) for x, y, p in zip(s.xs, s.ys, s.ps)]
        for i, (x, y, r) in enumerate(pts):
            d.ellipse((x - r, y - r, x + r, y + r), fill=0)
            if i:
                x0, y0, r0 = pts[i - 1]
                dx, dy = x - x0, y - y0
                L = math.hypot(dx, dy)
                if L > 1e-3:
                    nx, ny = -dy / L, dx / L
                    d.polygon([(x0 + nx * r0, y0 + ny * r0), (x + nx * r, y + ny * r),
                               (x - nx * r, y - ny * r), (x0 - nx * r0, y0 - ny * r0)], fill=0)
    return img


# ---------------------------------------------------------------- CLI
def main(argv: list[str]) -> int:
    if len(argv) < 3:
        print(__doc__)
        return 2
    cmd, rec = argv[1], Recording(argv[2])
    if cmd == "summary":
        print(json.dumps(rec.summary(), ensure_ascii=False, indent=2))
    elif cmd == "frame":
        page, strokes = rec.frame(rec.session_time(int(float(argv[3]) * 1e6)))
        render(page, strokes).save(argv[4])
    elif cmd == "frames":
        out = Path(argv[3])
        out.mkdir(parents=True, exist_ok=True)
        fps = int(argv[argv.index("--fps") + 1]) if "--fps" in argv else 15
        width = int(argv[argv.index("--width") + 1]) if "--width" in argv else 1920
        n = int(rec.air_duration_us / 1e6 * fps) + 1
        for i in range(n):
            page, strokes = rec.frame(rec.session_time(int(i * 1e6 / fps)))
            render(page, strokes, width).save(out / f"{i:06d}.png")
        print(f"{n} frames in {out}")
    else:
        print(__doc__)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
