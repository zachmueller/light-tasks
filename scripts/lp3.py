#!/usr/bin/env python3
"""lp3: deterministic Light Phone III driver for Light SDK development.

Pushes a tool onto a USB-connected LP3 (LightOS 610+, USB-tether Tool Manager),
and inspects / drives the phone's UI. Everything is read from the phone's view
hierarchy (uiautomator) rather than from pixels, so it does not depend on OCR.

  scripts/lp3.py deploy            build + upload + launch + verify (the standard path)
  scripts/lp3.py status            JSON: adb state, LightOS version, top activity, Tool Manager
  scripts/lp3.py screen            screenshot + UI dump, prints the visible text/buttons
  scripts/lp3.py ensure-tm         open Tool Manager if needed and wait for the tether
  scripts/lp3.py pair              pair with Tool Manager, write the key to a 0600 file
  scripts/lp3.py upload            uploadTool with a key from `pair` (or pairs itself)
  scripts/lp3.py launch            start the tool and wait for "Acquired service token"
  scripts/lp3.py logs              the tool's logcat
  scripts/lp3.py tap/key/type/swipe/wait-text   UI input

Facts this relies on (verified on LightOS 610-release-lp3, 2026-12-09):
- adb can't start Tool Manager (activities not exported). Path through the UI:
  side button (= KEYCODE_HOME) -> tool list -> Settings -> (scroll) Developer -> Tool Manager.
  While Tool Manager is open it swallows HOME and BACK.
- Entering and leaving Tool Manager switches the USB mode (adds/removes NCM tether),
  which re-enumerates adb; the phone may ask "Allow USB debugging?" again.
- The pairing code is com.lightos:id/pairing_code_text ("123 456"); it rotates.
  POST {"code": "123456"} to http://<usb0 ip>:54448/api/pair -> {"key": "<64 hex>"}.
- macOS Local Network privacy blocks non-Apple binaries (mise's python, the Gradle
  daemon) from 169.254.x.x, so HTTP goes through /usr/bin/curl and Gradle runs
  with --no-daemon.

Exit codes: 0 ok, 2 usage, 3 device unavailable, 4 UI navigation failed,
5 pairing failed, 6 upload failed, 7 launch/verify failed.
"""

from __future__ import annotations

import argparse
import dataclasses
import functools
import datetime as dt
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import tomllib
import xml.etree.ElementTree as ET
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
DEFAULT_SDK = "/opt/homebrew/share/android-commandlinetools"
TM_ACTIVITY = "com.lightos/.toolmanager.ToolManagerTetherActivity"
LIGHTOS_MAIN = "com.lightos/.MainActivity"
TM_PORT = 54448
LAUNCH_ACTIVITY = "com.thelightphone.sdk.LightActivity"
VERIFY_TEXT = "Acquired service token"
CURL = "/usr/bin/curl" if Path("/usr/bin/curl").exists() else "curl"

EXIT_USAGE, EXIT_DEVICE, EXIT_NAV, EXIT_PAIR, EXIT_UPLOAD, EXIT_LAUNCH = 2, 3, 4, 5, 6, 7


class Fail(Exception):
    def __init__(self, code: int, msg: str):
        super().__init__(msg)
        self.code = code


_T0 = time.time()


def log(msg: str) -> None:
    print(f"lp3 [{time.time() - _T0:5.1f}s]: {msg}", file=sys.stderr, flush=True)


def android_home() -> str:
    return os.environ.get("ANDROID_HOME") or DEFAULT_SDK


def adb_path() -> str:
    if os.environ.get("ADB"):
        return os.environ["ADB"]
    p = Path(android_home()) / "platform-tools" / "adb"
    return str(p) if p.exists() else (shutil.which("adb") or "adb")


SERIAL: str | None = os.environ.get("ANDROID_SERIAL")


# ---------------------------------------------------------------- adb


def _adb_base() -> list[str]:
    return [adb_path()] + (["-s", SERIAL] if SERIAL else [])


def device_state() -> str | None:
    """'device', 'unauthorized', 'offline', ... or None when nothing is attached."""
    out = subprocess.run([adb_path(), "devices"], capture_output=True, text=True).stdout
    rows = [l.split() for l in out.splitlines()[1:] if l.strip()]
    if SERIAL:
        rows = [r for r in rows if r[0] == SERIAL]
    return rows[0][1] if rows else None


def wait_device(timeout: float = 180) -> None:
    """Block until adb is authorized; tells the user what to do while waiting."""
    deadline = time.time() + timeout
    said = None
    while True:
        st = device_state()
        if st == "device":
            if said:
                log("adb connected")
            return
        if st != said:
            if st == "unauthorized":
                log("ACTION NEEDED: tap Allow on the phone's 'Allow USB debugging?' prompt")
            elif st is None:
                log("waiting for the phone on USB (plugged in? USB mode switching?)")
            else:
                log(f"adb state is '{st}', waiting")
            said = st
        if time.time() > deadline:
            raise Fail(EXIT_DEVICE, f"phone not available over adb (state: {st})")
        time.sleep(1)


_TRANSIENT = ("unauthorized", "no devices", "device offline", "not found", "closed")


def adb(*args: str, binary: bool = False, check: bool = True, timeout: float = 60):
    """Run an adb command; if the device dropped (USB mode switch), wait and retry once."""
    for attempt in (1, 2):
        r = subprocess.run(_adb_base() + list(args), capture_output=True, timeout=timeout)
        err = r.stderr.decode(errors="replace")
        if r.returncode != 0 and attempt == 1 and any(t in err for t in _TRANSIENT):
            wait_device()
            continue
        if check and r.returncode != 0:
            raise Fail(EXIT_DEVICE, f"adb {' '.join(args)} failed: {err.strip()}")
        return r.stdout if binary else r.stdout.decode(errors="replace")
    raise AssertionError


def sh(cmd: str, **kw) -> str:
    return adb("shell", cmd, **kw)


def top_activity() -> str:
    # With the screen off nothing is "resumed", but mFocusedApp still names the top activity.
    out = sh("dumpsys activity activities | grep -E 'topResumedActivity|mFocusedApp='", check=False)
    for key in ("topResumedActivity", "mFocusedApp"):
        m = re.search(key + r"=ActivityRecord\{\S+ \S+ (\S+)", out)
        if m:
            return m.group(1)
    return ""


def awake() -> bool:
    return "mWakefulness=Awake" in sh("dumpsys power | grep mWakefulness=", check=False)


def wake() -> None:
    """The screen times out after 60 s; asleep, the UI dump is empty. No keyguard on LightOS."""
    if not awake():
        sh("input keyevent KEYCODE_WAKEUP")
        for _ in range(10):
            time.sleep(0.3)
            if awake():
                break
        time.sleep(0.5)


def lightos_version() -> str:
    m = re.search(r"versionName=(\S+)", sh("dumpsys package com.lightos | grep versionName", check=False))
    return m.group(1) if m else "?"


# ---------------------------------------------------------------- UI hierarchy


@dataclasses.dataclass
class Node:
    text: str
    desc: str
    rid: str
    cls: str
    clickable: bool
    scrollable: bool
    bounds: tuple[int, int, int, int]

    @property
    def label(self) -> str:
        return (self.text or self.desc).strip()

    @property
    def center(self) -> tuple[int, int]:
        x1, y1, x2, y2 = self.bounds
        return (x1 + x2) // 2, (y1 + y2) // 2

    @property
    def visible(self) -> bool:
        x1, y1, x2, y2 = self.bounds
        return x2 - x1 >= 10 and y2 - y1 >= 10

    def describe(self) -> str:
        parts = [json.dumps(self.label)]
        if self.desc and self.desc.strip() != self.text.strip():
            parts.append(f"desc={json.dumps(self.desc)}")
        if self.rid:
            parts.append(f"id={self.rid}")
        parts.append(f"@{self.center[0]},{self.center[1]}")
        if self.clickable:
            parts.append("[tap]")
        if self.scrollable:
            parts.append("[scroll]")
        return " ".join(parts)


def parse_ui(xml_text: str) -> list[Node]:
    start, end = xml_text.find("<?xml"), xml_text.rfind(">")
    if start < 0 or end < 0:
        raise ValueError("no XML in uiautomator output")
    nodes = []
    for n in ET.fromstring(xml_text[start : end + 1]).iter("node"):
        b = [int(v) for v in re.findall(r"-?\d+", n.get("bounds", "[0,0][0,0]"))]
        nodes.append(
            Node(
                text=n.get("text", ""),
                desc=n.get("content-desc", ""),
                rid=n.get("resource-id", ""),
                cls=n.get("class", "").rsplit(".", 1)[-1],
                clickable=n.get("clickable") == "true",
                scrollable=n.get("scrollable") == "true",
                bounds=(b[0], b[1], b[2], b[3]),
            )
        )
    return nodes


def dump_ui_raw() -> str:
    wake()  # asleep, the hierarchy is empty
    last = ""
    for _ in range(4):
        out = adb("exec-out", "uiautomator", "dump", "/dev/tty", check=False)
        if "<?xml" in out and "</hierarchy>" in out:
            return out[out.find("<?xml") : out.rfind(">") + 1]
        last = out.strip()
        time.sleep(0.7)  # "could not get idle state" during animations
    raise Fail(EXIT_NAV, f"uiautomator dump failed: {last[:200]}")


def dump_ui() -> list[Node]:
    return parse_ui(dump_ui_raw())


def interesting(nodes: list[Node]) -> list[Node]:
    """Visible nodes with a label, plus unlabeled tappable/scrollable ones."""
    return [n for n in nodes if n.visible and (n.label or n.clickable or n.scrollable)]


def find(nodes, text=None, rid=None, desc=None, contains=False) -> list[Node]:
    def match(have: str, want: str) -> bool:
        have = have.strip()
        return want.lower() in have.lower() if contains else have == want

    out = []
    for n in nodes:
        if not n.visible:
            continue
        if text is not None and not (match(n.text, text) or (not n.text.strip() and match(n.desc, text))):
            continue
        if desc is not None and not match(n.desc, desc):
            continue
        if rid is not None and n.rid != rid and not n.rid.endswith(":id/" + rid):
            continue
        out.append(n)
    # Prefer the text node itself over the wrapping touchable that only repeats it in desc.
    out.sort(key=lambda n: (not n.text.strip(), n.bounds[1]))
    return out


def tap_xy(x: int, y: int) -> None:
    wake()  # a dozing screen ignores taps
    sh(f"input tap {x} {y}")


def tap(node: Node, settle: float = 1.2) -> None:
    tap_xy(*node.center)
    time.sleep(settle)


@functools.cache
def screen_size() -> tuple[int, int]:
    m = re.search(r"(\d+)x(\d+)", sh("wm size"))
    return (int(m.group(1)), int(m.group(2))) if m else (1080, 1240)


def swipe(direction: str) -> None:
    w, h = screen_size()
    cx, top, bot = w // 2, int(h * 0.25), int(h * 0.80)
    vec = {
        "up": (cx, bot, cx, top),  # content moves up = scroll down
        "down": (cx, top, cx, bot),
        "left": (int(w * 0.85), h // 2, int(w * 0.15), h // 2),
        "right": (int(w * 0.15), h // 2, int(w * 0.85), h // 2),
    }[direction]
    wake()
    sh("input swipe {} {} {} {} 300".format(*vec))
    time.sleep(0.9)


def scroll_to(max_swipes: int = 10, **query) -> Node | None:
    """Find a node, scrolling down until it appears or the screen stops changing."""
    prev = None
    for _ in range(max_swipes + 1):
        nodes = dump_ui()
        hits = find(nodes, **query)
        w, h = screen_size()
        hits = [n for n in hits if n.bounds[3] - n.bounds[1] >= 30 and n.bounds[3] <= h]
        if hits:
            return hits[0]
        sig = [(n.label, n.bounds) for n in interesting(nodes)]
        if sig == prev:
            return None
        prev = sig
        swipe("up")
    return None


def wait_for(query: dict, timeout: float = 10) -> Node | None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        hits = find(dump_ui(), **query)
        if hits:
            return hits[0]
        time.sleep(0.5)
    return None


# ---------------------------------------------------------------- Tool Manager


def tether_ip() -> str | None:
    m = re.search(r"inet (169\.254\.\d+\.\d+)", sh("ip -4 addr show usb0 2>/dev/null", check=False))
    return m.group(1) if m else None


def curl(method: str, url: str, data: str | None = None, timeout: int = 8) -> tuple[int, str]:
    cmd = [CURL, "-s", "-m", str(timeout), "-X", method, "-w", "\n%{http_code}", url]
    if data is not None:
        cmd += ["-H", "Content-Type: application/json", "--data-binary", "@-"]
    r = subprocess.run(cmd, input=data or "", capture_output=True, text=True)
    body, _, code = r.stdout.rpartition("\n")
    return (int(code) if code.isdigit() else 0), body


def tm_state() -> dict:
    """Is the Tool Manager tether screen up? Reads code/URL from the view hierarchy."""
    act = top_activity()
    st = {"up": False, "activity": act, "code": None, "url": None, "ip": None, "ping": None}
    if act != TM_ACTIVITY:
        return st
    nodes = dump_ui()
    code = find(nodes, rid="com.lightos:id/pairing_code_text")
    status = find(nodes, rid="com.lightos:id/status_text")
    if code:
        digits = re.sub(r"\D", "", code[0].text)
        st["code"] = digits if len(digits) == 6 else None
    if status:
        m = re.search(r"https?://\S+", status[0].text)
        st["url"] = m.group(0) if m else None
    st["ip"] = tether_ip()
    if st["ip"]:
        st["ping"], _ = curl("GET", f"http://{st['ip']}:{TM_PORT}/ping", timeout=4)
    st["up"] = bool(st["code"] and st["ip"] and st["ping"] == 200)
    return st


def navigate_to_tool_manager() -> None:
    """Side button -> tool list -> Settings -> Developer -> Tool Manager."""
    log("opening Tool Manager: side button -> Settings -> Developer -> Tool Manager")
    for attempt in range(4):
        sh("input keyevent KEYCODE_HOME")  # the LP3 side button
        time.sleep(1.3)
        if top_activity() == TM_ACTIVITY:
            return  # it was already coming up
        if top_activity() != LIGHTOS_MAIN:
            continue
        settings = scroll_to(text="Settings")
        if settings:
            break
    else:
        raise Fail(EXIT_NAV, "couldn't reach the LightOS tool list (no 'Settings' entry)")
    tap(settings)
    dev = scroll_to(text="Developer")
    if not dev:
        raise Fail(EXIT_NAV, "no 'Developer' in Settings: is developer mode enabled on the dashboard?")
    tap(dev)
    tm = wait_for({"text": "Tool Manager"}, timeout=6)
    if not tm:
        raise Fail(EXIT_NAV, "no 'Tool Manager' entry under Settings -> Developer")
    tap(tm, settle=1.5)


def ensure_tm(navigate: bool = True, timeout: float = 180) -> dict:
    wait_device()
    wake()
    st = tm_state()
    if st["up"]:
        log(f"Tool Manager is up at {st['ip']}:{TM_PORT}")
        return st
    if st["activity"] != TM_ACTIVITY:
        if not navigate:
            raise Fail(EXIT_NAV, "Tool Manager is not on screen (and --no-navigate was given)")
        navigate_to_tool_manager()
    log("waiting for the USB tether (the phone may ask to Allow USB debugging)")
    deadline = time.time() + timeout
    seen = None
    while time.time() < deadline:
        wait_device(timeout=max(5, deadline - time.time()))
        st = tm_state()
        brief = {k: st[k] for k in ("activity", "code", "ip", "ping")} | {"code": bool(st["code"])}
        if brief != seen:
            log(f"  tether: {brief}")
            seen = brief
        if st["up"]:
            log(f"Tool Manager is up at {st['ip']}:{TM_PORT}")
            return st
        time.sleep(1)
    raise Fail(EXIT_NAV, f"Tool Manager didn't come up: {st}")


def pair(st: dict, attempts: int = 4) -> str:
    """Exchange the on-screen pairing code for the HMAC key. Re-reads the code each try."""
    url = f"http://{st['ip']}:{TM_PORT}/api/pair"
    last = ""
    for i in range(attempts):
        if i:
            time.sleep(1)
            st = tm_state()
            if not st["up"]:
                st = ensure_tm(navigate=False)
        code, body = curl("POST", url, json.dumps({"code": st["code"]}))
        if code == 200:
            try:
                key = json.loads(body)["key"]
            except (ValueError, KeyError):
                key = ""
            if re.fullmatch(r"[0-9a-fA-F]{64}", key or ""):
                log("paired with Tool Manager")
                return key
        last = f"HTTP {code}: {body[:200]}"
        log(f"pairing attempt {i + 1} failed ({last}); re-reading the code")
    raise Fail(EXIT_PAIR, f"pairing failed: {last}")


def default_key_file() -> Path:
    return Path(tempfile.gettempdir()) / f"lp3-key-{os.getuid()}"


def write_key(path: Path, key: str) -> None:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write(key)
    os.chmod(path, 0o600)


# ---------------------------------------------------------------- build / upload / launch


def tool_id(module: str) -> str:
    with open(REPO / module / "lighttool.toml", "rb") as f:
        return tomllib.load(f)["tool"]["id"]


def gradle_upload(module: str, ip: str, key: str, timeout_s: int) -> None:
    env = dict(os.environ, ANDROID_HOME=android_home())
    env["ORG_GRADLE_PROJECT_device.token"] = key  # keeps the key off the command line
    cmd = [
        str(REPO / "gradlew"),
        f":{module}:uploadTool",
        "--no-daemon",  # the daemon can't reach 169.254.x (macOS Local Network privacy)
        "--console=plain",
        f"-Pdevice.ip={ip}",
        f"-Pdevice.port={TM_PORT}",
        "-Pdevice.scheme=http",
        f"-Pdevice.timeoutSeconds={timeout_s}",
    ]
    log("building + uploading: " + " ".join(shlex.quote(c) for c in cmd[1:]))
    r = subprocess.run(cmd, cwd=REPO, env=env, stdout=sys.stderr, stderr=sys.stderr)
    if r.returncode != 0:
        raise Fail(EXIT_UPLOAD, f"uploadTool failed (exit {r.returncode})")


def pid_of(pkg: str) -> str | None:
    out = sh(f"pidof {pkg}", check=False).strip()
    return out.split()[0] if out else None


def tool_logs(pkg: str) -> str:
    pid = pid_of(pkg)
    if pid:
        return adb("logcat", "-d", f"--pid={pid}", check=False)
    return "\n".join(l for l in adb("logcat", "-d", check=False).splitlines() if pkg in l)


def launch(pkg: str, verify: str | None = VERIFY_TEXT, timeout: float = 45) -> None:
    log(f"launching {pkg}")
    out = sh(f"am start -W -n {pkg}/{LAUNCH_ACTIVITY}")
    if "Error" in out or "Exception" in out:
        raise Fail(EXIT_LAUNCH, f"am start failed: {out.strip()}")
    if not verify:
        return
    # Leaving Tool Manager drops the tether -> USB re-enumerates -> adb() waits/retries.
    deadline = time.time() + timeout
    while time.time() < deadline:
        wait_device(timeout=max(5, deadline - time.time()))
        if verify in tool_logs(pkg):
            log(f"verified: '{verify}' in {pkg}'s log")
            return
        time.sleep(1)
    raise Fail(EXIT_LAUNCH, f"'{verify}' not seen in {pkg}'s log within {timeout:.0f}s")


def save_artifacts(out: Path, pkg: str | None = None) -> Path:
    out.mkdir(parents=True, exist_ok=True)
    (out / "screen.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))
    raw = dump_ui_raw()
    (out / "ui.xml").write_text(raw)
    (out / "ui.txt").write_text("\n".join(n.describe() for n in interesting(parse_ui(raw))) + "\n")
    if pkg:
        (out / "logcat.txt").write_text(tool_logs(pkg))
    return out


def run_dir(name: str) -> Path:
    return REPO / "build" / "lp3" / f"{dt.datetime.now():%Y%m%d-%H%M%S}-{name}"


# ---------------------------------------------------------------- commands


def cmd_status(a) -> None:
    st = device_state()
    info: dict = {"adb": st, "adb_path": adb_path()}
    if st == "device":
        info["lightos"] = lightos_version()
        info["top_activity"] = top_activity()
        info["tool_manager"] = tm_state()
    print(json.dumps(info, indent=2))


def cmd_screen(a) -> None:
    wait_device()
    if not a.no_wake:
        wake()
    out = Path(a.out) if a.out else REPO / "build" / "lp3" / "screen"
    save_artifacts(out)
    print(f"# activity: {top_activity()}")
    print(f"# screenshot: {out / 'screen.png'}  (ui: {out / 'ui.xml'})")
    nodes = parse_ui((out / "ui.xml").read_text())
    if a.json:
        print(json.dumps([dataclasses.asdict(n) | {"center": n.center} for n in interesting(nodes)], indent=1))
    else:
        for n in interesting(nodes):
            print(n.describe())


def cmd_ensure_tm(a) -> None:
    print(json.dumps(ensure_tm(navigate=not a.no_navigate), indent=2))


def cmd_pair(a) -> None:
    key = pair(ensure_tm(navigate=not a.no_navigate))
    path = Path(a.key_file) if a.key_file else default_key_file()
    write_key(path, key)
    print(path)


def cmd_upload(a) -> None:
    st = ensure_tm(navigate=not a.no_navigate)
    path = Path(a.key_file) if a.key_file else default_key_file()
    key = path.read_text().strip() if path.exists() else pair(st)
    try:
        gradle_upload(a.module, st["ip"], key, a.timeout)
    except Fail:
        if not path.exists():
            raise
        log("upload failed with the saved key; pairing again and retrying once")
        key = pair(tm_state() if tm_state()["up"] else ensure_tm(navigate=False))
        write_key(path, key)
        gradle_upload(a.module, st["ip"], key, a.timeout)


def cmd_deploy(a) -> None:
    pkg = tool_id(a.module)
    out = run_dir("deploy")
    wait_device()
    log(f"LightOS {lightos_version()}, tool {pkg}")
    st = ensure_tm(navigate=not a.no_navigate)
    key = pair(st)
    try:
        gradle_upload(a.module, st["ip"], key, a.timeout)
    except Fail as e:
        log(f"{e}; retrying once with a fresh pairing")
        st = ensure_tm(navigate=not a.no_navigate)
        gradle_upload(a.module, st["ip"], pair(st), a.timeout)
    del key
    if a.no_launch:
        log("installed (not launched: --no-launch)")
        return
    adb("logcat", "-c", check=False)
    try:
        launch(pkg, verify=a.verify or None)
    finally:
        try:
            time.sleep(1)
            save_artifacts(out, pkg)
            log(f"artifacts: {out}")
        except Fail as e:
            log(f"couldn't save artifacts: {e}")
    print(json.dumps({"ok": True, "tool": pkg, "artifacts": str(out)}))


def cmd_launch(a) -> None:
    wait_device()
    pkg = a.package or tool_id(a.module)
    if a.restart:
        sh(f"am force-stop {pkg}")
    adb("logcat", "-c", check=False)
    launch(pkg, verify=a.verify or None, timeout=a.timeout)


def cmd_logs(a) -> None:
    wait_device()
    pkg = a.package or tool_id(a.module)
    if a.clear:
        adb("logcat", "-c")
        return
    lines = tool_logs(pkg).splitlines()
    if a.grep:
        lines = [l for l in lines if re.search(a.grep, l)]
    print("\n".join(lines[-a.lines :] if a.lines else lines))


def cmd_tap(a) -> None:
    wait_device()
    if a.xy:
        tap_xy(*a.xy)
        return
    q = {k: v for k, v in (("text", a.text), ("rid", a.id), ("desc", a.desc)) if v is not None}
    if not q:
        raise Fail(EXIT_USAGE, "tap needs --text, --id, --desc or --xy")
    q["contains"] = a.contains
    if a.scroll:
        node = scroll_to(**q)
    else:
        hits = find(dump_ui(), **q)
        node = hits[a.index] if len(hits) > a.index else None
    if not node:
        raise Fail(EXIT_NAV, f"nothing on screen matches {q}")
    log(f"tap {node.describe()}")
    tap(node, settle=a.settle)


def cmd_key(a) -> None:
    wait_device()
    for k in a.keys:
        k = k.upper()
        if k.removeprefix("KEYCODE_") not in ("SLEEP", "WAKEUP", "POWER"):
            wake()
        sh(f"input keyevent {k if k.isdigit() or k.startswith('KEYCODE_') else 'KEYCODE_' + k}")
        time.sleep(0.4)


def cmd_type(a) -> None:
    wait_device()
    wake()
    # `input text` treats %s as space; adb shell joins args into a shell string, so quote it.
    sh("input text " + shlex.quote(a.text.replace("%", r"\%").replace(" ", "%s")))


def cmd_swipe(a) -> None:
    wait_device()
    swipe(a.direction)


def cmd_wait_text(a) -> None:
    wait_device()
    node = wait_for({"text": a.text, "contains": a.contains}, timeout=a.timeout)
    if not node:
        raise Fail(EXIT_NAV, f"'{a.text}' did not appear within {a.timeout}s")
    print(node.describe())


def main(argv: list[str] | None = None) -> int:
    global SERIAL
    p = argparse.ArgumentParser(prog="lp3", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("-s", "--serial", help="adb serial (default: $ANDROID_SERIAL or the only device)")
    sub = p.add_subparsers(dest="cmd", required=True)

    def add(name, fn, help):
        sp = sub.add_parser(name, help=help)
        sp.set_defaults(fn=fn)
        return sp

    def nav(sp):
        sp.add_argument("--no-navigate", action="store_true", help="fail instead of opening Tool Manager")

    def mod(sp):
        sp.add_argument("--module", default="tool", help="Gradle module with lighttool.toml (default: tool)")

    add("status", cmd_status, "JSON status of adb, LightOS and Tool Manager")

    sp = add("screen", cmd_screen, "screenshot + UI dump; prints visible text and buttons")
    sp.add_argument("--out", help="directory (default: build/lp3/screen)")
    sp.add_argument("--json", action="store_true")
    sp.add_argument("--no-wake", action="store_true")

    nav(add("ensure-tm", cmd_ensure_tm, "open Tool Manager if needed, wait for the tether"))

    sp = add("pair", cmd_pair, "pair with Tool Manager; prints the 0600 key file path")
    nav(sp)
    sp.add_argument("--key-file")

    sp = add("upload", cmd_upload, "uploadTool (builds first) using the key file, or pairs itself")
    nav(sp), mod(sp)
    sp.add_argument("--key-file")
    sp.add_argument("--timeout", type=int, default=600, help="install wait, seconds")

    sp = add("deploy", cmd_deploy, "the standard path: Tool Manager -> pair -> build+upload -> launch -> verify")
    nav(sp), mod(sp)
    sp.add_argument("--timeout", type=int, default=600, help="install wait, seconds")
    sp.add_argument("--no-launch", action="store_true")
    sp.add_argument("--verify", default=VERIFY_TEXT, help=f"log text proving startup (default: {VERIFY_TEXT!r}; '' to skip)")

    sp = add("launch", cmd_launch, "start the tool and wait for the verify text")
    mod(sp)
    sp.add_argument("--package")
    sp.add_argument("--restart", action="store_true", help="force-stop first")
    sp.add_argument("--verify", default=VERIFY_TEXT)
    sp.add_argument("--timeout", type=float, default=45)

    sp = add("logs", cmd_logs, "the tool's logcat (by pid, else lines mentioning the package)")
    mod(sp)
    sp.add_argument("--package")
    sp.add_argument("--grep")
    sp.add_argument("--lines", type=int, default=0)
    sp.add_argument("--clear", action="store_true", help="clear logcat instead")

    sp = add("tap", cmd_tap, "tap a node by exact text / resource id / content-desc, or coordinates")
    sp.add_argument("--text")
    sp.add_argument("--id", help="resource id, full or after ':id/'")
    sp.add_argument("--desc")
    sp.add_argument("--xy", nargs=2, type=int, metavar=("X", "Y"))
    sp.add_argument("--contains", action="store_true", help="substring, case-insensitive")
    sp.add_argument("--scroll", action="store_true", help="scroll down until it appears")
    sp.add_argument("--index", type=int, default=0, help="which match (top to bottom)")
    sp.add_argument("--settle", type=float, default=1.2, help="seconds to wait after the tap")

    sp = add("key", cmd_key, "key events, e.g. HOME (= side button), BACK, ENTER, DEL, WAKEUP")
    sp.add_argument("keys", nargs="+")

    sp = add("type", cmd_type, "type text into the focused field")
    sp.add_argument("text")

    sp = add("swipe", cmd_swipe, "swipe; 'up' scrolls content down")
    sp.add_argument("direction", choices=["up", "down", "left", "right"])

    sp = add("wait-text", cmd_wait_text, "wait until text is on screen")
    sp.add_argument("text")
    sp.add_argument("--contains", action="store_true")
    sp.add_argument("--timeout", type=float, default=15)

    a = p.parse_args(argv)
    SERIAL = a.serial or SERIAL
    try:
        a.fn(a)
        return 0
    except Fail as e:
        log(f"FAILED: {e}")
        return e.code
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
