#!/usr/bin/env python3
"""End-to-end player regression for the debug build on an Android TV emulator.

Preconditions:
  * adb is available (--adb, $ADB, or ~/Library/Android/sdk/platform-tools/adb)
  * the debug build is installed and already logged in
  * the emulator is at 1920x1080 (the script only uses D-pad keys, never taps)

Run:
    python3 scripts/e2e_player_regression.py --serial emulator-5554
    python3 scripts/e2e_player_regression.py --duration 2:06:27  # optional pin

Content dependency: the default chat is expected to have video media. The script
reads the duration of whichever video cell is focused after entering the grid
(`--duration auto` is the default; pass a label to pin one). The browsing-mode
block expects the Rose channel to contain photos and the archived channel
`ZYjia资源家丨精品 vip群` to contain an album; TG-电影-4k must also contain a
long-caption photo for the three-line clamp check. The timing assertions assume
a video large enough that the tail-prefetch path is exercised.

The language block (TC-L1..L8) starts from the English home screen, cycles to
Simplified Chinese, Traditional Chinese and back to English using the real
Settings → Preferred Language UI and force-stop restarts, and is verified via
`adb shell cmd locale get-app-locales`. It restores English before the player
checks. The browsing-mode block (TC-B1..B22) switches Settings → Preferred
Browsing Mode between Normal and Immersive with force-stop persistence, checks
the immersive 544x412 card, D-pad behavior and metadata, a Rose photo, the
archived ZYjia album, then restores Normal before the player checks.
"""
from __future__ import annotations

import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

TIME_RE = re.compile(r"^\d+(?::\d{2})+$")
SIZE_RE = re.compile(r"^[\d.]+(?:GiB|MiB|KiB|B)$")
RES_RE = re.compile(r"^\d+×\d+$")
MIME_RE = re.compile(r"^[A-Z0-9][A-Z0-9+.-]*$")
FRAME_MIN_BYTES = 200_000  # spinner screenshots are ~10-15 KB, video frames > 200 KB


class Device:
    def __init__(self, serial: str, adb_path: str, package: str):
        self.serial = serial
        self.adb_path = adb_path
        self.package = package

    def adb(self, *args: str, timeout: int = 90) -> str:
        r = subprocess.run(
            [self.adb_path, "-s", self.serial, *args],
            capture_output=True, text=True, errors="replace", timeout=timeout,
        )
        return r.stdout

    def key(self, code: str) -> None:
        self.adb("shell", "input", "keyevent", code)

    def dump(self):
        for _ in range(3):
            self.adb("shell", "rm", "-f", "/sdcard/ui.xml")
            out = self.adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
            if "dumped" in out:
                try:
                    return ET.fromstring(self.adb("exec-out", "cat", "/sdcard/ui.xml"))
                except ET.ParseError:
                    pass
            time.sleep(0.3)
        return None

    @staticmethod
    def texts(tree) -> list[str]:
        if tree is None:
            return []
        return [n.get("text") for n in tree.iter("node") if n.get("text")]

    @staticmethod
    def descs(tree) -> list[str]:
        if tree is None:
            return []
        return [n.get("content-desc") for n in tree.iter("node") if n.get("content-desc")]

    @staticmethod
    def focused(node_list) -> str:
        if node_list is None:
            return ""
        for n in node_list.iter("node"):
            if n.get("focused") == "true":
                return " ".join(x.get("text") for x in n.iter("node") if x.get("text"))[:80]
        return ""

    @staticmethod
    def focused_desc(node_list) -> list[str]:
        if node_list is None:
            return []
        for n in node_list.iter("node"):
            if n.get("focused") == "true":
                ds = [x.get("content-desc") for x in n.iter("node") if x.get("content-desc")]
                if ds:
                    return ds
                return [x.get("text") for x in n.iter("node") if x.get("text")][:1]
        return []

    def screenshot(self) -> bytes:
        r = subprocess.run(
            [self.adb_path, "-s", self.serial, "exec-out", "screencap", "-p"],
            capture_output=True, timeout=60,
        )
        return r.stdout

    def times(self, tree) -> list[str]:
        return [t for t in self.texts(tree) if TIME_RE.match(t)]

    def player_logs(self) -> str:
        return self.adb(
            "logcat", "-d", "-s",
            "TdFileRepo:V", "PlayerScreen:E", "TdDataSource:W", "AndroidRuntime:E",
        )


class Results:
    def __init__(self):
        self.rows: list[tuple[str, bool, str]] = []

    def check(self, name: str, ok: bool, detail: str = "") -> bool:
        self.rows.append((name, bool(ok), detail))
        print(("  ✅ " if ok else "  ❌ ") + name + (f" — {detail}" if detail else ""))
        return bool(ok)

    def summary(self) -> int:
        bad = [r for r in self.rows if not r[1]]
        print(f"\n{len(self.rows) - len(bad)}/{len(self.rows)} checks passed")
        if bad:
            print("FAILED: " + ", ".join(r[0] for r in bad))
            return 1
        return 0


def wait_until(fn, timeout_s: float, interval: float = 0.4):
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        last = fn()
        if last:
            return last
        time.sleep(interval)
    return last


def poll_cond(fn, timeout_s: float) -> bool:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if fn():
            return True
        time.sleep(0.3)
    return False


def poll_times(d: "Device", timeout_s: float = 15) -> list[str]:
    found: list[str] = []

    def probe() -> bool:
        tt = d.dump()
        if tt is None:
            return False
        ts = d.times(tt)
        if len(ts) >= 2:
            found[:] = ts
            return True
        return False

    return found if poll_cond(probe, timeout_s) else []


def secs(text: str) -> int:
    mm, ss = text.split(":")
    return int(mm) * 60 + int(ss)


def file_md5(data: bytes) -> str:
    return hashlib.md5(data).hexdigest()


def app_locale(d: "Device") -> str:
    out = d.adb("shell", "cmd", "locale", "get-app-locales", d.package)
    m = re.search(r"\[([^\]]*)\]", out)
    return m.group(1) if m else ""


def browse_mode_pref(d: "Device") -> str:
    out = d.adb(
        "shell", "run-as", d.package, "cat", "shared_prefs/tvgram_settings.xml",
    )
    m = re.search(r'<string name="browse_mode">([^<]+)</string>', out)
    return m.group(1) if m else ""


def focused_bounds(tree):
    if tree is None:
        return None
    for node in tree.iter("node"):
        if node.get("focused") == "true":
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds") or "")
            if m:
                return (int(m.group(3)) - int(m.group(1)), int(m.group(4)) - int(m.group(2)))
    return None


def node_bounds(node):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds") or "")
    if m is None:
        return None
    return (int(m.group(3)) - int(m.group(1)), int(m.group(4)) - int(m.group(2)))


def video_meta_sequence(texts):
    """Return the design-ordered suffix: duration / mime / size / resolution."""
    for i in range(len(texts) - 6):
        if (
            TIME_RE.fullmatch(texts[i] or "")
            and texts[i + 1] == "/"
            and MIME_RE.fullmatch(texts[i + 2] or "")
            and texts[i + 3] == "/"
            and SIZE_RE.fullmatch(texts[i + 4] or "")
            and texts[i + 5] == "/"
            and RES_RE.fullmatch(texts[i + 6] or "")
        ):
            return texts[i:i + 7]
    return None


def photo_meta_sequence(texts):
    """Return the design-ordered suffix: resolution / mime / size."""
    for i in range(len(texts) - 4):
        if (
            RES_RE.fullmatch(texts[i] or "")
            and texts[i + 1] == "/"
            and texts[i + 2] == "JPEG"
            and texts[i + 3] == "/"
            and SIZE_RE.fullmatch(texts[i + 4] or "")
        ):
            return texts[i:i + 5]
    return None


def run_language_cases(d: "Device", res: Results, activity: str) -> None:
    """TC-L: picker in all three locales, immediate switch and persistence."""

    def restart(marker: str):
        d.adb("shell", "am", "force-stop", d.package)
        d.adb("shell", "am", "start", "-n", f"{d.package}/{activity}")
        return wait_until(
            lambda: (lambda t: t if marker in d.texts(t) else None)(d.dump()),
            timeout_s=20,
        )

    def open_picker(section: str) -> bool:
        if d.focused(d.dump()) in ("Chat", "聊天"):
            d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.3)
            d.key("KEYCODE_DPAD_CENTER"); time.sleep(1.2)
        for _ in range(10):
            if d.focused(d.dump()) == section:
                break
            d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.3)
        if d.focused(d.dump()) != section:
            return False
        d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.4)
        return d.focused(d.dump()) == "English"

    res.check("TC-L1 cold start language is English", app_locale(d) == "en", app_locale(d))
    if not open_picker("Preferred Language"):
        res.check("TC-L2 Preferred Language picker opens", False)
        return
    tx = d.texts(d.dump())
    res.check(
        "TC-L2 Preferred Language lists all three locales",
        all(x in tx for x in ("Language", "English", "简体中文", "繁體中文")),
    )

    d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.3)
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.5)
    switched = poll_cond(lambda: app_locale(d) == "zh-CN", 15)
    tx = d.texts(d.dump())
    res.check(
        "TC-L3 switch to Simplified Chinese is immediate",
        switched and all(x in tx for x in ("聊天", "设置", "偏好语言")),
        app_locale(d),
    )
    home = restart("已归档会话")
    res.check(
        "TC-L4 Simplified Chinese survives force-stop restart",
        home is not None and app_locale(d) == "zh-CN",
        app_locale(d),
    )

    if not open_picker("偏好语言"):
        res.check("TC-L5 Traditional Chinese picker opens", False)
        return
    d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.25)
    d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.25)
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.5)
    switched = poll_cond(lambda: app_locale(d) == "zh-TW", 15)
    tx = d.texts(d.dump())
    res.check(
        "TC-L5 switch to Traditional Chinese is immediate",
        switched and all(x in tx for x in ("聊天", "設定", "偏好語言")),
        app_locale(d),
    )
    home = restart("已封存對話")
    res.check(
        "TC-L6 Traditional Chinese survives force-stop restart",
        home is not None and app_locale(d) == "zh-TW",
        app_locale(d),
    )

    if not open_picker("偏好語言"):
        res.check("TC-L7 English picker opens", False)
        return
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.5)
    switched = poll_cond(lambda: app_locale(d) == "en", 15)
    tx = d.texts(d.dump())
    res.check(
        "TC-L7 switch back to English is immediate",
        switched and all(x in tx for x in ("Chat", "Setting", "Preferred Language")),
        app_locale(d),
    )
    home = restart("Archived Chats")
    res.check(
        "TC-L8 English survives force-stop restart",
        home is not None and app_locale(d) == "en",
        app_locale(d),
    )


def run_browsing_mode_cases(d: "Device", res: Results, activity: str, chat: str) -> None:
    """TC-B: Preferred Browsing Mode, immersive paging, photo/album variants, and restore."""

    def restart_home():
        d.adb("shell", "am", "force-stop", d.package)
        d.adb("shell", "am", "start", "-n", f"{d.package}/{activity}")
        return wait_until(
            lambda: (lambda t: t if "Archived Chats" in d.texts(t) else None)(d.dump()),
            timeout_s=20,
        )

    def open_pane() -> bool:
        if d.focused(d.dump()) != "Chat":
            return False
        d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.3)
        d.key("KEYCODE_DPAD_CENTER"); time.sleep(1.1)
        for _ in range(20):
            if d.focused(d.dump()) == "Preferred Browsing Mode":
                break
            d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.3)
        if d.focused(d.dump()) != "Preferred Browsing Mode":
            return False
        d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.4)
        return d.focused(d.dump()) in ("Normal", "Immersive")

    def choose(target: str) -> bool:
        for _ in range(3):
            if d.focused(d.dump()) == target:
                break
            d.key("KEYCODE_DPAD_DOWN" if target == "Immersive" else "KEYCODE_DPAD_UP")
            time.sleep(0.25)
        if d.focused(d.dump()) != target:
            return False
        d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.45)
        return poll_cond(lambda: browse_mode_pref(d) == target, 5)

    def back_home() -> bool:
        d.key("KEYCODE_BACK"); time.sleep(0.8)
        return wait_until(
            lambda: (lambda t: t if "Archived Chats" in d.texts(t) else None)(d.dump()),
            timeout_s=6,
        ) is not None

    def enter_chat() -> object:
        for _ in range(20):
            if chat in d.focused(d.dump()):
                break
            d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.3)
        if chat not in d.focused(d.dump()):
            return None
        time.sleep(2.5)
        d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.9)
        return d.dump()

    def enter_archived_album() -> object:
        # A fresh home puts focus on the Chat tab; Down is Archived Chats.
        d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.3)
        if "Archived Chats" not in d.focused(d.dump()):
            return None
        d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.7)
        for _ in range(40):
            if "ZYjia" in d.focused(d.dump()):
                break
            d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.3)
        if "ZYjia" not in d.focused(d.dump()):
            return None
        time.sleep(2.5)
        d.key("KEYCODE_DPAD_RIGHT"); time.sleep(1.0)
        return d.dump()

    # ── settings: Normal baseline, then Immersive + force-stop persistence ──
    if not open_pane():
        res.check("TC-B1 Preferred Browsing Mode pane opens", False)
        return
    tx = d.texts(d.dump())
    res.check(
        "TC-B1 Preferred Browsing Mode lists Browsing Mode, Normal and Immersive",
        all(x in tx for x in ("Preferred Browsing Mode", "Browsing Mode", "Normal", "Immersive")),
    )
    saved_normal = choose("Normal")
    res.check("TC-B2 choosing Normal is saved", saved_normal, browse_mode_pref(d))

    if not back_home():
        res.check("TC-B3 Normal mode still shows filter chips and the media grid", False, "home not reached")
        return
    t = enter_chat()
    tx = d.texts(t) if t is not None else []
    res.check(
        "TC-B3 Normal mode still shows filter chips and the media grid",
        t is not None
        and all(x in tx for x in ("ALL", "Video", "Audio", "Image", "Text"))
        and len(d.times(t)) > 1,
        f"times={len(d.times(t))}",
    )

    if restart_home() is None or not open_pane():
        res.check("TC-B4 choosing Immersive is saved", False, "settings not reached")
        return
    saved_immersive = choose("Immersive")
    res.check("TC-B4 choosing Immersive is saved", saved_immersive, browse_mode_pref(d))

    home = restart_home()
    res.check(
        "TC-B5 Immersive survives force-stop",
        home is not None and browse_mode_pref(d) == "Immersive",
        browse_mode_pref(d),
    )
    if home is None:
        return

    t = enter_chat()
    # The channel is live: accept whichever video is on top right now rather than
    # assuming a fixed sample title/duration from an earlier run.
    for _ in range(12):
        tx = d.texts(t) if t is not None else []
        if t is not None and video_meta_sequence(tx) is not None:
            break
        d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.8)
        t = d.dump()
    tx = d.texts(t) if t is not None else []
    focused = d.focused(t) if t is not None else ""
    meta_seq = video_meta_sequence(tx)
    times_on_screen = d.times(t) if t is not None else []
    res.check(
        "TC-B6 Immersive hides the filter chips",
        t is not None and not any(x in ("ALL", "Video", "Audio", "Image", "Text") for x in tx),
    )
    res.check(
        "TC-B7 immersive card is the 544x412dp surface (1088x824 px)",
        focused_bounds(t) == (1088, 824),
        str(focused_bounds(t)),
    )
    res.check(
        "TC-B8 video metadata is duration / mime / size / resolution",
        meta_seq is not None,
        f"sequence={meta_seq}",
    )
    joined = " ".join(tx)
    res.check(
        "TC-B9 Immersive removes the VIDEO badge, page counter and view-full",
        "VIDEO" not in tx
        and not re.search(r"(?m)^\s*\d+\s*/\s*\d+\s*$", joined)
        and "view full" not in joined.lower(),
    )
    res.check(
        "TC-B10 one video message is rendered per screen",
        len(times_on_screen) == 1 and meta_seq is not None,
        f"times={times_on_screen}",
    )

    before_time = times_on_screen[0] if times_on_screen else ""
    before = focused
    d.key("KEYCODE_DPAD_DOWN"); time.sleep(1.0)
    down_tree = d.dump()
    after_down = d.focused(down_tree)
    res.check(
        "TC-B11 Down renders the next message",
        after_down != before,
        after_down[:70],
    )
    d.key("KEYCODE_DPAD_UP"); time.sleep(1.0)
    res.check(
        "TC-B12 Up returns to the previous message",
        d.focused(d.dump()) == before,
    )
    d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.5)
    res.check(
        "TC-B13 Right does not move focus in Immersive",
        d.focused(d.dump()) == before,
    )
    d.key("KEYCODE_DPAD_LEFT"); time.sleep(0.6)
    left_tree = d.dump()
    res.check(
        "TC-B14 Left returns to the channel and the unfocused card still renders",
        chat in d.focused(left_tree)
        and bool(before_time)
        and any(before_time in x for x in d.texts(left_tree)),
        d.focused(left_tree),
    )

    # ── Rose: a stable photo channel for the image variant ──
    if restart_home() is None:
        res.check("TC-B15 Rose channel shows a photo with resolution / mime / size", False, "home not reached")
        return
    for _ in range(30):
        if "Rose" in d.focused(d.dump()):
            break
        d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.3)
    rose_selected = "Rose" in d.focused(d.dump())
    time.sleep(2.5)
    d.key("KEYCODE_DPAD_RIGHT"); time.sleep(1.0)
    t = d.dump()
    tx = d.texts(t)
    photo_seq = photo_meta_sequence(tx)
    res.check(
        "TC-B15 Rose channel shows a photo with resolution / mime / size",
        rose_selected and photo_seq is not None,
        f"sequence={photo_seq}",
    )
    res.check("TC-B16 Rose photo page has no duration", not d.times(t), str(d.times(t)))

    # Rose photos have no captions. Return to TG for its long-caption photo to
    # verify the three-line clamp (visually confirmed: it ends in an ellipsis).
    if restart_home() is None:
        res.check("TC-B17 photo caption stays within three lines (1024x<=120 px)", False, "home not reached")
        return
    t = enter_chat()
    caption_size = None
    for _ in range(60):
        cand = d.dump()
        ctx = d.texts(cand)
        if photo_meta_sequence(ctx) is not None and not d.times(cand):
            caption_nodes = [
                n for n in cand.iter("node")
                if (n.get("text") or "").strip()
                and node_bounds(n) is not None
                and node_bounds(n)[0] >= 1024
            ]
            if caption_nodes:
                caption_node = max(caption_nodes, key=lambda n: len(n.get("text") or ""))
                caption_size = node_bounds(caption_node)
                break
        d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.8)
    res.check(
        "TC-B17 photo caption stays within three lines (1024x<=120 px)",
        caption_size is not None
        and caption_size[0] == 1024
        and 0 < caption_size[1] <= 120,
        str(caption_size),
    )

    # ── archived ZYjia channel: locate its full-surface mosaic album ──
    if restart_home() is None:
        res.check("TC-B18 archived ZYjia album fills the immersive surface without caption/meta", False, "home not reached")
        return
    t = enter_archived_album()
    for _ in range(12):
        if (
            t is not None
            and d.focused(t) == ""
            and not d.times(t)
            and focused_bounds(t) == (1088, 824)
        ):
            break
        d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.8)
        t = d.dump()
    tx = d.texts(t) if t is not None else []
    res.check(
        "TC-B18 archived ZYjia album fills the immersive surface without caption/meta",
        t is not None
        and d.focused(t) == ""
        and not d.times(t)
        and "JPEG" not in tx
        and "MP4" not in tx
        and focused_bounds(t) == (1088, 824),
        f"focus={d.focused(t)!r} bounds={focused_bounds(t)}",
    )
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.9)
    res.check(
        "TC-B19 Center on the album opens its Albums popup",
        "Albums" in d.texts(d.dump()),
    )
    d.key("KEYCODE_BACK"); time.sleep(0.6)

    # ── switch back to Normal and leave the suite in its standard state ──
    if restart_home() is None or not open_pane():
        res.check("TC-B20 switching back to Normal is saved", False, "settings not reached")
        return
    back_normal = choose("Normal")
    res.check("TC-B20 switching back to Normal is saved", back_normal, browse_mode_pref(d))
    if not back_home():
        res.check("TC-B21 Normal filter chips return after switching back", False, "home not reached")
        return
    t = enter_chat()
    tx = d.texts(t) if t is not None else []
    res.check(
        "TC-B21 Normal filter chips return after switching back",
        t is not None and "ALL" in tx and len(d.times(t)) > 1,
    )
    res.check(
        "TC-B22 Normal survives force-stop",
        restart_home() is not None and browse_mode_pref(d) == "Normal",
        browse_mode_pref(d),
    )


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", "emulator-5554"))
    ap.add_argument("--adb", default=os.environ.get("ADB") or shutil.which("adb")
                    or os.path.expanduser("~/Library/Android/sdk/platform-tools/adb"))
    ap.add_argument("--package", default="app.tellygram.debug")
    ap.add_argument("--activity", default="tv.telegram.ui.MainActivity")
    ap.add_argument("--chat", default="TG-电影-4k")
    ap.add_argument("--duration", default="auto")
    ap.add_argument("--max-first-frame-s", type=float, default=60.0)
    args = ap.parse_args()

    d = Device(args.serial, args.adb, args.package)
    res = Results()

    # ── 1. cold start -> home ────────────────────────────────────────────
    d.adb("logcat", "-G", "32M")
    d.adb("shell", "am", "force-stop", args.package)
    d.adb("logcat", "-c")
    d.adb("shell", "am", "start", "-n", f"{args.package}/{args.activity}")
    home = wait_until(
        lambda: (lambda t: t if "Archived Chats" in d.texts(t) else None)(d.dump()),
        timeout_s=20,
    )
    res.check("TC-C1 cold start reaches home within 20s", home is not None)
    if home is None:
        return res.summary()

    # ── 1b. Preferred Language: all three locales + cold-start persistence ──
    run_language_cases(d, res, args.activity)

    # ── 1c. Preferred Browsing Mode and the immersive/album page variants ──
    run_browsing_mode_cases(d, res, args.activity, args.chat)

    # ── 2. select chat, select the video cell ───────────────────────────
    for _ in range(20):
        f = d.focused(d.dump())
        if args.chat in f:
            break
        d.key("KEYCODE_DPAD_DOWN")
        time.sleep(0.4)
    res.check("TC-C2 chat row focused", args.chat in d.focused(d.dump()))
    time.sleep(2.5)  # chat-open debounce + media load
    d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.7)
    d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.5)
    focused_cell = d.focused(d.dump())
    if args.duration == "auto":
        m = re.search(r"\b\d+(?::\d{2})+\b", focused_cell)
        duration = m.group(0) if m else ""
        focused_ok = bool(duration)
    else:
        duration = args.duration
        focused_ok = duration in focused_cell
    res.check("TC-C3 video cell focused", focused_ok, focused_cell)

    # ── 3. tail prefetch: first frame timing, no playback error ─────────
    d.adb("logcat", "-c")
    t0 = time.time()
    d.key("KEYCODE_DPAD_CENTER")
    first = None
    while time.time() - t0 < 90:
        time.sleep(0.7)
        if len(d.screenshot()) > FRAME_MIN_BYTES:
            first = time.time() - t0
            break
    res.check("TC-P1 first frame within limit", first is not None and first <= args.max_first_frame_s,
              f"{first:.1f}s" if first else "no frame in 90s")
    logs = d.player_logs()
    res.check("TC-P2 tail probe found moov", "probeTail(" in logs and "moov at" in logs)
    res.check("TC-P3 no playback error", "playback error for" not in logs)

    # ── 4. picture is actually moving ───────────────────────────────────
    a = d.screenshot(); time.sleep(2); b = d.screenshot()
    res.check("TC-F1 frames differ (playing)", file_md5(a) != file_md5(b))

    # ── 5. controller overlay ──────────────────────────────────────────
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.25)
    # Move focus off the seeker right away: while the seeker is focused the
    # controller auto-hides after 4s, which makes a slow uiautomator dump flaky.
    d.key("KEYCODE_DPAD_UP"); time.sleep(0.4)

    def controller_ready() -> bool:
        tt = d.dump()
        return (tt is not None and len(d.times(tt)) >= 2
                and "Pause" in d.descs(tt) and "Speed" in d.descs(tt))

    res.check("TC-F2 controller shows time + buttons", poll_cond(controller_ready, 15))
    res.check("TC-F3 UP focuses play button", "Pause" in d.focused_desc(d.dump()))

    # ── 6. pause / resume ──────────────────────────────────────────────
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.8)
    res.check("TC-F4 center toggles to Play", "Play" in d.descs(d.dump()))
    a = d.screenshot(); time.sleep(2); b = d.screenshot()
    res.check("TC-F5 paused frames identical", file_md5(a) == file_md5(b))
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.8)
    res.check("TC-F6 center toggles back to Pause", "Pause" in d.descs(d.dump()))
    a = d.screenshot(); time.sleep(2); b = d.screenshot()
    res.check("TC-F7 resumed frames differ", file_md5(a) != file_md5(b))

    # ── 7. seek ±10s via the seeker ────────────────────────────────────
    before_ts = poll_times(d, 15)
    before = secs(before_ts[0]) if before_ts else -1
    d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.2)
    # Any seeker key bumps the auto-hide timer, so read RIGHT AWAY on a seek.
    d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.2)
    d.key("KEYCODE_DPAD_UP"); time.sleep(0.3)  # back on play: no auto-hide while we dump
    ts = poll_times(d, 15)
    ok = bool(ts) and before >= 0 and secs(ts[0]) >= before + 5
    res.check("TC-F8 seeker RIGHT advances ~10s", ok,
              f"{before} -> {secs(ts[0])}" if ok else "no time text")
    # F8 left focus on the play button (auto-hide disabled). Go back onto the
    # seeker, which is what starts the 4s auto-hide timer.
    d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.2)

    # ── 8. auto hide after ~4s with the seeker focused ─────────────────
    time.sleep(5)
    res.check("TC-F9 controller auto-hides after 4s", len(d.times(d.dump())) == 0)
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.2)
    d.key("KEYCODE_DPAD_UP"); time.sleep(0.3)  # freeze controller on the play button
    res.check("TC-F10 center shows controller again", bool(poll_times(d, 15)))

    # ── 9. speed popover: change and read back ─────────────────────────
    # F10 already moved focus to the play button.
    for _ in range(8):
        if "Speed" in d.focused_desc(d.dump()):
            break
        d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.3)
    res.check("TC-F11 Speed button focused", "Speed" in d.focused_desc(d.dump()))
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.6)
    t = d.dump()
    res.check("TC-F12 speed popover lists 4 speeds",
              all(x in d.texts(t) for x in ("0.5x", "1.0x", "1.5x", "2.0x")))
    for _ in range(3):
        if d.focused_desc(t) == ["1.5x"]:
            break
        d.key("KEYCODE_DPAD_DOWN"); time.sleep(0.3)
        t = d.dump()
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.4)
    res.check("TC-F13 speed back at Speed button", "Speed" in d.focused_desc(d.dump()))
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.6)
    res.check("TC-F14 reopen speed popover shows 1.5x focused", d.focused_desc(d.dump()) == ["1.5x"])
    for _ in range(3):
        if d.focused_desc(d.dump()) == ["1.0x"]:
            break
        d.key("KEYCODE_DPAD_UP"); time.sleep(0.3)
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.4)

    # ── 10. aspect popover ──────────────────────────────────────────────
    d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.3)
    res.check("TC-F15 Aspect button focused", "Aspect ratio" in d.focused_desc(d.dump()))
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.6)
    at = d.texts(d.dump())
    res.check("TC-F16 aspect popover lists options",
              all(x in at for x in ("Original", "1:1", "4:3", "16:9")))
    d.key("KEYCODE_BACK"); time.sleep(0.4)

    # ── 11. info sheet ─────────────────────────────────────────────────
    d.key("KEYCODE_DPAD_RIGHT"); time.sleep(0.3)
    res.check("TC-F17 Info button focused", "Info" in d.focused_desc(d.dump()))
    d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.8)
    it = d.texts(d.dump())
    res.check("TC-F18 info sheet has metadata",
              "Information" in it and any(": " in x or x.endswith(":") for x in it))
    d.key("KEYCODE_BACK"); time.sleep(0.5)
    res.check("TC-F19 Info button regains focus", "Info" in d.focused_desc(d.dump()))

    # ── 12. resume position after exit + reopen ────────────────────────
    t = d.dump()
    ts = d.times(t)
    if ts:
        leave_pos = secs(ts[0])
        # close controller, close player, reopen the same cell
        d.key("KEYCODE_BACK"); time.sleep(0.5)
        d.key("KEYCODE_BACK"); time.sleep(1.2)
        res.check("TC-F20 back returns to chat with same cell focused",
                  duration in d.focused(d.dump()))
        d.key("KEYCODE_DPAD_CENTER"); time.sleep(3.5)
        d.key("KEYCODE_DPAD_CENTER"); time.sleep(0.6)
        reopen = d.times(d.dump())
        got = secs(reopen[0]) if reopen else 0
        res.check("TC-F21 reopened video resumes near last position", got >= leave_pos - 3,
                  f"{leave_pos}s -> {got}s")
    else:
        res.check("TC-F21 resume check", False, "no time text available")

    return res.summary()


if __name__ == "__main__":
    sys.exit(main())
