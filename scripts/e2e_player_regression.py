#!/usr/bin/env python3
"""End-to-end player regression for the debug build on an Android TV emulator.

Preconditions:
  * adb is available (--adb, $ADB, or ~/Library/Android/sdk/platform-tools/adb)
  * the debug build is installed and already logged in
  * the emulator is at 1920x1080 (the script only uses D-pad keys, never taps)

Run:
    python3 scripts/e2e_player_regression.py --serial emulator-5554
    python3 scripts/e2e_player_regression.py --chat "TG-电影-4k" --duration 1:00:47

Content dependency: the default chat is expected to have a video card whose
duration label is "1:00:47". The card does not have to be the 1.56GB one we
used while developing, but the timing assertions below assume a video large
enough that the tail-prefetch path is exercised. A different chat/video can
be selected with --chat / --duration.

The language block (TC-L1..L8) starts from the English home screen, cycles to
Simplified Chinese, Traditional Chinese and back to English using the real
Settings → Preferred Language UI and force-stop restarts, and is verified via
`adb shell cmd locale get-app-locales`. It restores English before the player
checks.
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


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", "emulator-5554"))
    ap.add_argument("--adb", default=os.environ.get("ADB") or shutil.which("adb")
                    or os.path.expanduser("~/Library/Android/sdk/platform-tools/adb"))
    ap.add_argument("--package", default="app.tellygram.debug")
    ap.add_argument("--activity", default="tv.telegram.ui.MainActivity")
    ap.add_argument("--chat", default="TG-电影-4k")
    ap.add_argument("--duration", default="2:06:27")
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
    res.check("TC-C3 video cell focused", args.duration in d.focused(d.dump()))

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
                  args.duration in d.focused(d.dump()))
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
