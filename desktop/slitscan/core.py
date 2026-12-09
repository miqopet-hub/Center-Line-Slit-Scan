"""
Center-Line Slit Scan, desktop engine.

Photo k is the slit-scan of the whole clip at column k (one pixel column from every frame, side by
side). A 1920x1080 clip gives 1920 photos; the photos are encoded, in order, into one video.

The clip is decoded ONCE. Every frame's columns are written to disk grouped by column position (a
transposition of the video cube); each group is then turned into photos that are piped straight into
the encoder. If disk space is short the work is split into several decode passes.

Pixel handling matches the phone app:
  * luma is copied byte for byte from the decoded frame (no RGB round trip),
  * chroma is already half resolution in the source; across time it is halved by averaging each pair of
    neighbouring frames (the standard 4:2:0 reduction),
  * extra canvas needed for even sizes is black, never stretched.

Only ffmpeg/ffprobe (decode/encode) and numpy are needed.
"""
from __future__ import annotations

import json
import math
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from dataclasses import dataclass, field
from typing import Callable, List, Optional, Tuple

import numpy as np

__all__ = [
    "SlitScanError", "Cancelled", "VideoInfo", "Options", "Plan", "Result",
    "probe", "make_plan", "make_video", "find_tool", "human_bytes",
]

_NO_WINDOW = {"creationflags": 0x08000000} if os.name == "nt" else {}


class SlitScanError(Exception):
    """A problem the user should read (bad file, no space, encoder failure...)."""


class Cancelled(Exception):
    pass


# ----------------------------------------------------------------------------- tools

def find_tool(name: str) -> str:
    """Locate ffmpeg/ffprobe: env override, next to the program (bundled), then PATH."""
    exe = name + (".exe" if os.name == "nt" else "")
    env = os.environ.get("SLITSCAN_" + name.upper())
    if env and os.path.isfile(env):
        return env
    dirs: List[str] = []
    if getattr(sys, "frozen", False):
        dirs.append(getattr(sys, "_MEIPASS", ""))
        dirs.append(os.path.dirname(sys.executable))
    dirs.append(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "bin"))
    for d in dirs:
        if d:
            p = os.path.join(d, exe)
            if os.path.isfile(p):
                return p
    p = shutil.which(name)
    if p:
        return p
    raise SlitScanError(
        f"{name} was not found. Install ffmpeg (https://ffmpeg.org) and make sure '{name}' is on the PATH."
    )


def human_bytes(b: float) -> str:
    if b >= 1 << 30:
        return f"{b / (1 << 30):.1f} GB"
    if b >= 1 << 20:
        return f"{b / (1 << 20):.0f} MB"
    return f"{b / 1024:.0f} KB"


def _even(n: int) -> int:
    return (n + 1) & ~1


def _ffmpeg_uses_fps_mode(ffmpeg: str) -> bool:
    try:
        out = subprocess.run([ffmpeg, "-version"], capture_output=True, text=True, timeout=20, **_NO_WINDOW).stdout
        m = re.search(r"ffmpeg version n?(\d+)\.(\d+)", out)
        if m:
            major, minor = int(m.group(1)), int(m.group(2))
            return (major, minor) >= (5, 1)
    except Exception:
        pass
    return True  # git builds ("N-12345-g...") are new


# ----------------------------------------------------------------------------- probing

@dataclass
class VideoInfo:
    path: str
    width: int           # display orientation (rotation already applied)
    height: int
    rotation: int        # as reported by the file, degrees
    fps: Optional[float]
    duration: Optional[float]
    packets: int         # frames stored in the container
    pix_fmt: str
    full_range: bool
    color_space: Optional[str]
    color_primaries: Optional[str]
    color_trc: Optional[str]
    codec: str

    @property
    def raw_pix_fmt(self) -> str:
        # Asking for yuv420p from a full-range source would rescale the values.
        return "yuvj420p" if self.full_range else "yuv420p"

    def describe(self) -> str:
        lines = [os.path.basename(self.path)]
        lines.append(f"Resolution: {self.width} x {self.height}" + (f" (rotated {self.rotation} deg)" if self.rotation else ""))
        if self.duration:
            lines.append(f"Duration: {self.duration:.3f} s")
        if self.fps:
            lines.append(f"Frame rate: {self.fps:.3f} fps")
        lines.append(f"Frames in file: {self.packets}  ({self.codec}, {self.pix_fmt})")
        return "\n".join(lines)


def _parse_rate(s: Optional[str]) -> Optional[float]:
    if not s or "/" not in s:
        return None
    a, b = s.split("/", 1)
    try:
        a, b = float(a), float(b)
    except ValueError:
        return None
    return a / b if b else None


def _known(v: Optional[str]) -> Optional[str]:
    return None if v in (None, "", "unknown", "unspecified", "reserved") else v


def probe(path: str) -> VideoInfo:
    if not os.path.isfile(path):
        raise SlitScanError(f"File not found: {path}")
    ffprobe = find_tool("ffprobe")
    cmd = [
        ffprobe, "-v", "error", "-select_streams", "v:0", "-count_packets",
        "-show_entries",
        "stream=codec_name,width,height,pix_fmt,avg_frame_rate,r_frame_rate,duration,nb_read_packets,nb_frames,"
        "color_space,color_range,color_primaries,color_transfer:stream_side_data=rotation:stream_tags=rotate",
        "-of", "json", path,
    ]
    r = subprocess.run(cmd, capture_output=True, text=True, **_NO_WINDOW)
    if r.returncode != 0:
        raise SlitScanError("ffprobe could not read this file: " + (r.stderr.strip()[-300:] or "unknown error"))
    try:
        s = json.loads(r.stdout)["streams"][0]
    except Exception:
        raise SlitScanError("No video stream found in this file.")
    w, h = int(s["width"]), int(s["height"])
    rot = 0
    for sd in s.get("side_data_list", []) or []:
        if "rotation" in sd:
            rot = int(round(float(sd["rotation"])))
    if rot == 0 and "rotate" in (s.get("tags") or {}):
        try:
            rot = int(float(s["tags"]["rotate"]))
        except ValueError:
            pass
    if abs(rot) % 180 == 90:
        w, h = h, w
    packets = int(s.get("nb_read_packets") or s.get("nb_frames") or 0)
    if packets <= 0:
        raise SlitScanError("The video track contains no frames.")
    fps = _parse_rate(s.get("avg_frame_rate")) or _parse_rate(s.get("r_frame_rate"))
    dur = None
    try:
        dur = float(s["duration"])
    except (KeyError, ValueError, TypeError):
        if fps:
            dur = packets / fps
    pix_fmt = s.get("pix_fmt", "yuv420p")
    full = s.get("color_range") == "pc" or pix_fmt.startswith("yuvj")
    info = VideoInfo(
        path=path, width=w, height=h, rotation=rot, fps=fps, duration=dur, packets=packets,
        pix_fmt=pix_fmt, full_range=full,
        color_space=_known(s.get("color_space")), color_primaries=_known(s.get("color_primaries")),
        color_trc=_known(s.get("color_transfer")), codec=s.get("codec_name", "?"),
    )
    _confirm_display_size(info)
    return info


def _confirm_display_size(info: VideoInfo) -> None:
    """Ask ffmpeg itself what size the first decoded (auto-rotated) frame has."""
    ffmpeg = find_tool("ffmpeg")
    r = subprocess.run(
        [ffmpeg, "-v", "info", "-nostdin", "-i", info.path, "-map", "0:v:0", "-frames:v", "1",
         "-vf", "showinfo", "-f", "null", "-"],
        capture_output=True, text=True, **_NO_WINDOW,
    )
    m = re.search(r"\bs:(\d+)x(\d+)\b", r.stderr)
    if m:
        info.width, info.height = int(m.group(1)), int(m.group(2))


# ----------------------------------------------------------------------------- options and plan

@dataclass
class Options:
    fps: int = 30
    interval: int = 1          # keep every n-th frame (width of each photo)
    col_step: int = 1          # a photo for every n-th column
    codec: str = "x264"        # x264 | x265 | ffv1
    crf: Optional[int] = None  # None = codec default for "high"
    work_dir: Optional[str] = None
    max_photos_per_pass: int = 0   # 0 = as many as disk space allows (tests force small values)
    group_bytes: int = 256 << 20   # RAM used to build one group of photos


QUALITY_CRF = {"standard": 20, "high": 16, "max": 12}


@dataclass
class Plan:
    kept: int
    photos: int
    canvas_w: int
    canvas_h: int
    duration: float
    work_bytes: int
    free_bytes: int
    reserve_bytes: int
    photos_per_pass: int
    passes: int

    def describe(self) -> str:
        s = (f"Video: {self.canvas_w} x {self.canvas_h} px, {self.photos} photos (frames), "
             f"{self.duration:.1f} s. Working space: {human_bytes(self.work_bytes)}.")
        if self.passes == 0:
            s += " NOT ENOUGH FREE DISK SPACE."
        elif self.passes > 1:
            s += f" Disk space is limited, so the video will be read {self.passes} times."
        return s


def _per_photo_bytes(kept: int, h: int, col_step: int) -> int:
    # luma h bytes + chroma; adjacent columns share chroma only when every column is used
    return int(kept * (1.5 * h if col_step == 1 else 2.0 * h))


def make_plan(info: VideoInfo, opts: Options, work_dir: Optional[str] = None) -> Plan:
    kept = -(-info.packets // opts.interval)
    photos = -(-info.width // opts.col_step)
    cw, ch = _even(kept), _even(info.height)
    duration = photos / opts.fps
    per = _per_photo_bytes(kept, info.height, opts.col_step)
    work_bytes = per * photos
    wd = work_dir or opts.work_dir or tempfile.gettempdir()
    os.makedirs(wd, exist_ok=True)
    free = shutil.disk_usage(wd).free
    raw = photos * cw * ch * 3 // 2
    reserve = (1 << 30) + raw // (2 if opts.codec == "ffv1" else 10)
    avail = free - reserve
    pp = int(min(photos, avail // per)) if avail >= per else 0
    if pp > 0 and opts.max_photos_per_pass > 0:
        pp = min(pp, opts.max_photos_per_pass)
    passes = -(-photos // pp) if pp > 0 else 0
    return Plan(kept, photos, cw, ch, duration, work_bytes, free, reserve, pp, passes)


# ----------------------------------------------------------------------------- decode

class _Proc:
    """Subprocess with a stderr drain so pipes can never fill up and block."""

    def __init__(self, cmd, stdin=None, stdout=None):
        self.p = subprocess.Popen(cmd, stdin=stdin, stdout=stdout, stderr=subprocess.PIPE, **_NO_WINDOW)
        self.err = b""
        self._t = threading.Thread(target=self._drain, daemon=True)
        self._t.start()

    def _drain(self):
        try:
            for chunk in iter(lambda: self.p.stderr.read(4096), b""):
                self.err = (self.err + chunk)[-4000:]
        except Exception:
            pass

    def kill(self):
        try:
            self.p.kill()
        except Exception:
            pass

    def stderr_text(self) -> str:
        self._t.join(timeout=2)
        return self.err.decode("utf-8", "replace").strip()

    def close(self):
        """Release the pipes and reap the process (kills it if it is still running)."""
        try:
            if self.p.poll() is None:
                self.p.kill()
            self.p.wait(timeout=10)
        except Exception:
            pass
        self._t.join(timeout=2)
        for f in (self.p.stdin, self.p.stdout, self.p.stderr):
            try:
                if f is not None:
                    f.close()
            except Exception:
                pass


def _decode_pass(
    info: VideoInfo, interval: int, on_frame: Callable[[np.ndarray, np.ndarray, np.ndarray], None],
    cancel: threading.Event, progress: Callable[[int], None],
) -> Tuple[int, int]:
    """Decodes every frame in presentation order, calls on_frame for frames 0, k, 2k... Returns (decoded, kept)."""
    ffmpeg = find_tool("ffmpeg")
    w, h = info.width, info.height
    cw, chh = (w + 1) // 2, (h + 1) // 2
    ysz, csz = w * h, cw * chh
    fsz = ysz + 2 * csz
    cmd = [ffmpeg, "-v", "error", "-nostdin", "-i", info.path, "-map", "0:v:0"]
    cmd += ["-fps_mode", "passthrough"] if _ffmpeg_uses_fps_mode(ffmpeg) else ["-vsync", "0"]
    cmd += ["-f", "rawvideo", "-pix_fmt", info.raw_pix_fmt, "-"]
    proc = _Proc(cmd, stdout=subprocess.PIPE)
    buf = bytearray(fsz)
    mv = memoryview(buf)
    arr = np.frombuffer(buf, dtype=np.uint8)
    y = arr[:ysz].reshape(h, w)
    u = arr[ysz:ysz + csz].reshape(chh, cw)
    v = arr[ysz + csz:].reshape(chh, cw)
    decoded = kept = 0
    try:
        while True:
            if cancel.is_set():
                raise Cancelled()
            got = 0
            while got < fsz:
                n = proc.p.stdout.readinto(mv[got:])
                if not n:
                    break
                got += n
            if got == 0:
                break
            if got < fsz:
                raise SlitScanError(
                    f"The decoder stopped in the middle of frame {decoded} "
                    f"({got} of {fsz} bytes). {proc.stderr_text()[-300:]}"
                )
            if decoded % interval == 0:
                on_frame(y, u, v)
                kept += 1
            decoded += 1
            if decoded % 20 == 0:
                progress(decoded)
        proc.p.wait()
        if proc.p.returncode not in (0, None):
            raise SlitScanError("ffmpeg could not decode the video: " + proc.stderr_text()[-400:])
    except BaseException:
        proc.kill()
        raise
    finally:
        proc.close()
    progress(decoded)
    return decoded, kept


# ----------------------------------------------------------------------------- cube spool

class _Group:
    __slots__ = ("k0", "k1", "x0", "step", "n", "cs", "strip", "path", "f", "luma_bytes", "chroma_bytes")


class CubeSpool:
    """
    Disk-backed transposition buffer for photos [first, end).

    Per frame and per group of neighbouring selected columns, one strip is appended to the group's file:
        luma   n columns x H bytes
        U      nC chroma columns x Hc bytes
        V      nC chroma columns x Hc bytes
    where the chroma columns are those covering the group's luma columns in the 4:2:0 source.
    """

    def __init__(self, directory: str, w: int, h: int, col_step: int, first: int, end: int, group_size: int):
        self.dir = directory
        self.w, self.h, self.step = w, h, col_step
        self.hc = (h + 1) // 2
        self.first, self.end = first, end
        self.frames = 0
        os.makedirs(directory, exist_ok=True)
        self.groups: List[_Group] = []
        k = first
        gi = 0
        while k < end:
            g = _Group()
            g.k0, g.k1 = k, min(end, k + group_size)
            g.n = g.k1 - g.k0
            g.x0 = g.k0 * col_step
            g.step = col_step
            xs = g.x0 + col_step * np.arange(g.n)
            g.cs = np.unique(xs >> 1)
            g.luma_bytes = g.n * h
            g.chroma_bytes = len(g.cs) * self.hc
            g.strip = g.luma_bytes + 2 * g.chroma_bytes
            g.path = os.path.join(directory, f"cube_{gi:05d}.bin")
            g.f = open(g.path, "wb", buffering=1 << 20)
            self.groups.append(g)
            k = g.k1
            gi += 1

    def add_frame(self, y: np.ndarray, u: np.ndarray, v: np.ndarray) -> None:
        for g in self.groups:
            stop = g.x0 + (g.n - 1) * g.step + 1
            g.f.write(memoryview(np.ascontiguousarray(y[:, g.x0:stop:g.step].T)))
            g.f.write(memoryview(np.ascontiguousarray(u[:, g.cs].T)))
            g.f.write(memoryview(np.ascontiguousarray(v[:, g.cs].T)))
        self.frames += 1

    def close(self) -> None:
        for g in self.groups:
            if not g.f.closed:
                g.f.close()

    def read_group(self, g: _Group):
        """Returns (luma[Ns, n, H], U[Ns, nC, Hc], V[Ns, nC, Hc]) as views over one array."""
        ns = self.frames
        raw = np.fromfile(g.path, dtype=np.uint8)
        if raw.size != ns * g.strip:
            raise SlitScanError(f"Working file {os.path.basename(g.path)} has the wrong size (disk full?).")
        a = raw.reshape(ns, g.strip)
        lum = a[:, :g.luma_bytes].reshape(ns, g.n, self.h)
        u = a[:, g.luma_bytes:g.luma_bytes + g.chroma_bytes].reshape(ns, len(g.cs), self.hc)
        v = a[:, g.luma_bytes + g.chroma_bytes:].reshape(ns, len(g.cs), self.hc)
        return lum, u, v

    def delete(self) -> None:
        self.close()
        shutil.rmtree(self.dir, ignore_errors=True)


def choose_group_size(kept: int, h: int, col_step: int, photos_in_pass: int, budget: int) -> int:
    per_col = max(1, int(kept * (1.5 * h if col_step == 1 else 2.0 * h)))
    by_ram = max(1, budget // per_col)
    by_files = -(-photos_in_pass // 400)
    return int(max(1, min(by_ram, 4096), by_files))


class Assembler:
    """Builds finished I420 frames (Wp x Hp) from spooled groups."""

    def __init__(self, h: int, kept: int, full_range: bool):
        self.h, self.kept = h, kept
        self.hc = (h + 1) // 2
        self.wp, self.hp = _even(kept), _even(h)
        self.black = 0 if full_range else 16
        self.frame = np.empty(self.wp * self.hp * 3 // 2, dtype=np.uint8)
        wp, hp = self.wp, self.hp
        self.Y = self.frame[:wp * hp].reshape(hp, wp)
        self.U = self.frame[wp * hp: wp * hp + (wp // 2) * (hp // 2)].reshape(hp // 2, wp // 2)
        self.V = self.frame[wp * hp + (wp // 2) * (hp // 2):].reshape(hp // 2, wp // 2)

    def build(self, lum: np.ndarray, uu: np.ndarray, vv: np.ndarray, j: int, c: int) -> np.ndarray:
        """lum[:, j, :] is the photo's luma (time x rows); uu/vv[:, c, :] its chroma column."""
        h, hc, ns = self.h, self.hc, self.kept
        self.Y.fill(self.black)
        self.U.fill(128)
        self.V.fill(128)
        self.Y[:h, :ns] = lum[:, j, :].T
        for dst, src in ((self.U, uu), (self.V, vv)):
            col = src[:, c, :]                      # (Ns, Hc)
            ev = col[0::2].astype(np.uint16)        # even frames set the value
            od = col[1::2]                          # odd frames average with it
            ev[: od.shape[0]] += od
            ev[: od.shape[0]] += 1
            ev[: od.shape[0]] >>= 1
            dst[:hc, : ev.shape[0]] = ev.T
        return self.frame


# ----------------------------------------------------------------------------- encoding

def _encoder_cmd(info: VideoInfo, wp: int, hp: int, opts: Options, out_path: str) -> List[str]:
    ffmpeg = find_tool("ffmpeg")
    # Same pixel format in and out, only the range is tagged: no conversion, so no value can change.
    pf = "yuv420p"
    cmd = [ffmpeg, "-y", "-v", "error", "-nostdin", "-f", "rawvideo", "-pix_fmt", pf, "-s", f"{wp}x{hp}",
           "-framerate", str(opts.fps)]
    # Tag the input with exactly the same colour properties as the output. Newer ffmpeg treats a
    # mismatch between input and output tags as a request to convert, which would change values.
    for flag, val in (("-colorspace", info.color_space), ("-color_primaries", info.color_primaries),
                      ("-color_trc", info.color_trc)):
        if val:
            cmd += [flag, val]
    cmd += ["-color_range", "pc" if info.full_range else "tv"]
    cmd += ["-i", "-", "-an"]
    crf = opts.crf if opts.crf is not None else QUALITY_CRF["high"]
    if opts.codec == "x264":
        cmd += ["-c:v", "libx264", "-preset", "medium", "-crf", str(crf)]
    elif opts.codec == "x265":
        cmd += ["-c:v", "libx265", "-preset", "medium", "-crf", str(crf + 5), "-tag:v", "hvc1"]
    elif opts.codec == "ffv1":
        cmd += ["-c:v", "ffv1", "-level", "3", "-slicecrc", "1"]
    else:
        raise SlitScanError(f"Unknown codec '{opts.codec}'")
    cmd += ["-pix_fmt", pf, "-r", str(opts.fps)]
    for flag, val in (("-colorspace", info.color_space), ("-color_primaries", info.color_primaries),
                      ("-color_trc", info.color_trc)):
        if val:
            cmd += [flag, val]
    cmd += ["-color_range", "pc" if info.full_range else "tv"]
    if out_path.lower().endswith((".mp4", ".mov", ".m4v")):
        cmd += ["-movflags", "+faststart"]
    cmd.append(out_path)
    return cmd


# ----------------------------------------------------------------------------- the job

@dataclass
class Result:
    out_path: str
    photos: int
    width: int
    height: int
    kept_frames: int
    decoded: int
    packets: int
    passes: int
    problems: List[str] = field(default_factory=list)
    notes: List[str] = field(default_factory=list)
    seconds: float = 0.0


def make_video(
    info: VideoInfo,
    out_path: str,
    opts: Options,
    progress: Optional[Callable[[str, float], None]] = None,
    cancel: Optional[threading.Event] = None,
) -> Result:
    t0 = time.time()
    cancel = cancel or threading.Event()
    report = progress or (lambda label, frac: None)
    if opts.interval < 1 or opts.col_step < 1 or opts.fps < 1:
        raise SlitScanError("Interval, column step and frame rate must be 1 or more.")
    out_path = os.path.abspath(out_path)
    os.makedirs(os.path.dirname(out_path) or ".", exist_ok=True)

    work_root = tempfile.mkdtemp(prefix="slitscan_", dir=opts.work_dir or None)
    plan = make_plan(info, opts, work_root)
    if plan.passes == 0:
        shutil.rmtree(work_root, ignore_errors=True)
        raise SlitScanError(
            f"Not enough free disk space: {human_bytes(plan.free_bytes)} free, need at least "
            f"{human_bytes(plan.reserve_bytes + _per_photo_bytes(plan.kept, info.height, opts.col_step))} "
            f"for even one photo. Choose another work folder, or raise the frame interval."
        )
    notes: List[str] = []
    problems: List[str] = []
    enc: Optional[_Proc] = None
    asm: Optional[Assembler] = None
    photo_index = 0
    decoded_first = kept_first = -1
    tmp_out = out_path + ".partial" + os.path.splitext(out_path)[1]
    try:
        for p in range(plan.passes):
            if cancel.is_set():
                raise Cancelled()
            a = p * plan.photos_per_pass
            b = min(plan.photos, a + plan.photos_per_pass)
            label = f"Pass {p + 1} of {plan.passes}: " if plan.passes > 1 else ""
            base, sl = p / plan.passes, 1.0 / plan.passes
            gsz = choose_group_size(plan.kept, info.height, opts.col_step, b - a, opts.group_bytes)
            spool = CubeSpool(os.path.join(work_root, "spool"), info.width, info.height, opts.col_step, a, b, gsz)
            try:
                def pr(n, label=label, base=base, sl=sl):
                    report(f"{label}reading frames: {n} / {info.packets}", base + sl * 0.5 * min(1.0, n / info.packets))
                decoded, kept = _decode_pass(info, opts.interval, spool.add_frame, cancel, pr)
                spool.close()
                if p == 0:
                    decoded_first, kept_first = decoded, kept
                    if decoded != info.packets:
                        problems.append(
                            f"The decoder produced {decoded} frames but the file contains {info.packets}. "
                            "The output has one column per decoded frame."
                        )
                elif kept != kept_first:
                    raise SlitScanError(
                        f"The video decoded to {kept} frames this time but {kept_first} the first time; "
                        "the result would be inconsistent."
                    )
                if kept == 0:
                    raise SlitScanError("No frames were decoded.")

                if enc is None:
                    asm = Assembler(info.height, kept, info.full_range)
                    cmd = _encoder_cmd(info, asm.wp, asm.hp, opts, tmp_out)
                    enc = _Proc(cmd, stdin=subprocess.PIPE)
                    if asm.wp != kept or asm.hp != info.height:
                        notes.append(
                            f"Canvas {asm.wp} x {asm.hp}: the photos are {kept} x {info.height}; the extra row/column "
                            "is black (video sizes must be even). Nothing is stretched."
                        )
                    notes.append(f"Encoder: {opts.codec}" + (f", crf {opts.crf}" if opts.codec != 'ffv1' and opts.crf is not None else ""))
                    notes.append(f"Passes over the video: {plan.passes}")
                assert asm is not None and enc is not None

                for g in spool.groups:
                    lum, uu, vv = spool.read_group(g)
                    xs = g.x0 + g.step * np.arange(g.n)
                    cidx = np.searchsorted(g.cs, xs >> 1)
                    for j in range(g.n):
                        if cancel.is_set():
                            raise Cancelled()
                        frame = asm.build(lum, uu, vv, j, int(cidx[j]))
                        try:
                            enc.p.stdin.write(memoryview(frame))
                        except (BrokenPipeError, OSError):
                            raise SlitScanError("The video encoder stopped unexpectedly: " + enc.stderr_text()[-400:])
                        photo_index += 1
                        if photo_index % 8 == 0:
                            done = (photo_index - a) / max(1, b - a)
                            report(f"{label}encoding photo {photo_index} / {plan.photos}",
                                   base + sl * (0.5 + 0.5 * min(1.0, done)))
                    del lum, uu, vv
            finally:
                spool.delete()

        assert enc is not None and asm is not None
        report("finishing video file...", 0.99)
        enc.p.stdin.close()
        enc.p.wait()
        if enc.p.returncode != 0:
            raise SlitScanError("The video encoder failed: " + enc.stderr_text()[-500:])
        if os.path.exists(out_path):
            os.remove(out_path)
        os.replace(tmp_out, out_path)
    except BaseException:
        if enc is not None:
            enc.kill()
        raise
    finally:
        if enc is not None:
            try:
                enc.p.wait(timeout=20)
            except Exception:
                pass
            enc.close()
        shutil.rmtree(work_root, ignore_errors=True)
        if os.path.exists(tmp_out):
            try:
                os.remove(tmp_out)
            except OSError:
                pass

    if photo_index != plan.photos:
        problems.append(f"Wrote {photo_index} video frames but expected {plan.photos} photos.")
    report("done", 1.0)
    return Result(out_path, photo_index, asm.wp, asm.hp, kept_first, decoded_first, info.packets,
                  plan.passes, problems, notes, time.time() - t0)
