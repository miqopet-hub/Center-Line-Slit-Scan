"""Simple window: pick a video, pick settings, press Make Video."""
import os
import queue
import sys
import threading
import traceback

import tkinter as tk
from tkinter import filedialog, messagebox, ttk

from . import core

COL_STEPS = [("Every column (most photos)", 1), ("Every 2nd column", 2), ("Every 4th column", 4), ("Every 8th column", 8)]
INTERVALS = [("Every frame", 1), ("Every 2 frames", 2), ("Every 3 frames", 3), ("Every 5 frames", 5), ("Every 10 frames", 10)]
FPS = [("24 fps", 24), ("30 fps", 30), ("60 fps", 60)]
FORMATS = [
    ("MP4, H.264 (plays almost everywhere)", "x264"),
    ("MP4, H.265 / HEVC (smaller file)", "x265"),
    ("Lossless MKV, FFV1 (exact pixels, very large file)", "ffv1"),
]
QUALITY = [("Standard", 20), ("High", 16), ("Maximum", 12)]


class App:
    def __init__(self, root: tk.Tk):
        self.root = root
        root.title("Center-Line Slit Scan: scan video")
        root.minsize(560, 560)
        self.info = None
        self.q: "queue.Queue" = queue.Queue()
        self.worker = None
        self.cancel = threading.Event()

        pad = {"padx": 10, "pady": 4}
        f = ttk.Frame(root)
        f.pack(fill="both", expand=True, padx=6, pady=6)
        f.columnconfigure(1, weight=1)

        ttk.Button(f, text="Select video...", command=self.pick).grid(row=0, column=0, sticky="w", **pad)
        self.lbl_file = ttk.Label(f, text="No video selected.")
        self.lbl_file.grid(row=0, column=1, sticky="w", **pad)

        self.lbl_info = ttk.Label(f, text="", justify="left")
        self.lbl_info.grid(row=1, column=0, columnspan=2, sticky="w", **pad)

        def combo(row, label, items, default=0):
            ttk.Label(f, text=label).grid(row=row, column=0, sticky="w", **pad)
            var = tk.StringVar(value=items[default][0])
            cb = ttk.Combobox(f, textvariable=var, values=[i[0] for i in items], state="readonly", width=48)
            cb.grid(row=row, column=1, sticky="we", **pad)
            cb.bind("<<ComboboxSelected>>", lambda e: self.update_plan())
            return var, cb

        self.v_col, self.cb_col = combo(2, "Photos (scan lines)", COL_STEPS)
        self.v_int, self.cb_int = combo(3, "Frame interval (width of each photo)", INTERVALS)
        self.v_fps, self.cb_fps = combo(4, "Video frame rate", FPS, 1)
        self.v_fmt, self.cb_fmt = combo(5, "Video format", FORMATS)
        self.v_q, self.cb_q = combo(6, "Quality", QUALITY, 1)

        ttk.Label(f, text="Work folder (temporary)").grid(row=7, column=0, sticky="w", **pad)
        wf = ttk.Frame(f)
        wf.grid(row=7, column=1, sticky="we", **pad)
        wf.columnconfigure(0, weight=1)
        self.v_work = tk.StringVar(value="")
        e = ttk.Entry(wf, textvariable=self.v_work)
        e.grid(row=0, column=0, sticky="we")
        e.bind("<FocusOut>", lambda ev: self.update_plan())
        ttk.Button(wf, text="Browse...", command=self.pick_work).grid(row=0, column=1, padx=(6, 0))
        ttk.Label(f, text="(empty = system temp folder; pick a drive with lots of free space)", foreground="#666").grid(
            row=8, column=1, sticky="w", padx=10)

        self.lbl_plan = ttk.Label(f, text="", justify="left", wraplength=520)
        self.lbl_plan.grid(row=9, column=0, columnspan=2, sticky="w", **pad)

        self.btn = ttk.Button(f, text="Make Video", command=self.start, state="disabled")
        self.btn.grid(row=10, column=0, columnspan=2, sticky="we", padx=10, pady=8)

        self.bar = ttk.Progressbar(f, maximum=1000)
        self.bar.grid(row=11, column=0, columnspan=2, sticky="we", **pad)
        self.lbl_status = ttk.Label(f, text="", justify="left", wraplength=520)
        self.lbl_status.grid(row=12, column=0, columnspan=2, sticky="w", **pad)
        self.txt = tk.Text(f, height=8, wrap="word")
        self.txt.grid(row=13, column=0, columnspan=2, sticky="nsew", **pad)
        f.rowconfigure(13, weight=1)

        self.root.after(100, self.poll)
        self.update_plan()

    # ---------------------------------------------------------------- helpers
    def _val(self, var, items):
        for label, value in items:
            if label == var.get():
                return value
        return items[0][1]

    def options(self) -> "core.Options":
        return core.Options(
            fps=self._val(self.v_fps, FPS), interval=self._val(self.v_int, INTERVALS),
            col_step=self._val(self.v_col, COL_STEPS), codec=self._val(self.v_fmt, FORMATS),
            crf=self._val(self.v_q, QUALITY), work_dir=self.v_work.get().strip() or None,
        )

    def log(self, text):
        self.txt.insert("end", text + "\n")
        self.txt.see("end")

    def set_busy(self, busy):
        state = "disabled" if busy else "readonly"
        for cb in (self.cb_col, self.cb_int, self.cb_fps, self.cb_fmt, self.cb_q):
            cb.configure(state=state)
        self.btn.configure(text="Cancel" if busy else "Make Video", state="normal" if (busy or self.info) else "disabled")

    # ---------------------------------------------------------------- actions
    def pick(self):
        path = filedialog.askopenfilename(
            title="Select video",
            filetypes=[("Video files", "*.mp4 *.mov *.mkv *.avi *.m4v *.mts *.m2ts *.webm"), ("All files", "*.*")],
        )
        if not path:
            return
        self.lbl_file.configure(text=os.path.basename(path))
        self.lbl_info.configure(text="Reading video...")
        self.root.update_idletasks()
        try:
            self.info = core.probe(path)
        except core.SlitScanError as e:
            self.info = None
            self.lbl_info.configure(text="Cannot use this file: %s" % e)
            self.btn.configure(state="disabled")
            return
        self.lbl_info.configure(text=self.info.describe())
        self.btn.configure(state="normal")
        self.update_plan()

    def pick_work(self):
        d = filedialog.askdirectory(title="Folder for temporary files")
        if d:
            self.v_work.set(d)
            self.update_plan()

    def update_plan(self):
        if not self.info:
            self.lbl_plan.configure(text="")
            return
        try:
            plan = core.make_plan(self.info, self.options())
            text = plan.describe()
            if plan.canvas_w > 4096:
                text += ("\nThis video is wider than 4096 px: it plays fine in VLC or mpv on a computer, but phones, TVs "
                         "and web browsers may refuse to play it.")
            self.lbl_plan.configure(text=text)
        except Exception as e:  # noqa: BLE001
            self.lbl_plan.configure(text="")

    def start(self):
        if self.worker:
            self.cancel.set()
            self.lbl_status.configure(text="Cancelling...")
            self.btn.configure(state="disabled")
            return
        if not self.info:
            return
        opts = self.options()
        ext = ".mkv" if opts.codec == "ffv1" else ".mp4"
        base = os.path.splitext(self.info.path)[0]
        out = filedialog.asksaveasfilename(
            title="Save video as", defaultextension=ext, initialfile=os.path.basename(base) + "_scanvideo" + ext,
            initialdir=os.path.dirname(self.info.path), filetypes=[("Video", "*" + ext)],
        )
        if not out:
            return
        self.cancel = threading.Event()
        self.txt.delete("1.0", "end")
        self.bar.configure(value=0)
        self.lbl_status.configure(text="Starting...")
        self.set_busy(True)
        info, cancel = self.info, self.cancel

        def work():
            try:
                res = core.make_video(info, out, opts, lambda l, fr: self.q.put(("p", l, fr)), cancel)
                self.q.put(("done", res))
            except core.Cancelled:
                self.q.put(("cancelled",))
            except core.SlitScanError as e:
                self.q.put(("error", str(e)))
            except Exception:  # noqa: BLE001
                self.q.put(("error", traceback.format_exc()))
        self.worker = threading.Thread(target=work, daemon=True)
        self.worker.start()

    def poll(self):
        try:
            while True:
                m = self.q.get_nowait()
                if m[0] == "p":
                    self.lbl_status.configure(text=m[1])
                    self.bar.configure(value=int(m[2] * 1000))
                else:
                    self.worker = None
                    self.set_busy(False)
                    if m[0] == "done":
                        r = m[1]
                        self.bar.configure(value=1000)
                        self.lbl_status.configure(text="Done. Saved %s" % r.out_path)
                        self.log("%d photos, video %d x %d, %.1f s" % (r.photos, r.width, r.height, r.seconds))
                        self.log("Frames decoded: %d   Frames in file: %d" % (r.decoded, r.packets))
                        for n in r.notes:
                            self.log(n)
                        if r.problems:
                            self.log("\nPROBLEMS:")
                            for p in r.problems:
                                self.log("- " + p)
                        else:
                            self.log("\nFrame check passed: every frame in the file was decoded once, in order.")
                    elif m[0] == "cancelled":
                        self.lbl_status.configure(text="Cancelled. Nothing was saved.")
                    else:
                        self.lbl_status.configure(text="FAILED. No video was saved.")
                        self.log(m[1])
        except queue.Empty:
            pass
        self.root.after(100, self.poll)


def main(selftest: bool = False) -> int:
    root = tk.Tk()
    App(root)
    if selftest:
        root.update()
        root.destroy()
        return 0
    root.mainloop()
    return 0
