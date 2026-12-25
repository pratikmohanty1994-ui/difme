"""An app on a running Android emulator, used as a person would: what the *-apk-walk.py scripts share.
It finds things by the text a screen reader would say, taps them, and keeps a screenshot of each step."""
import pathlib, re, subprocess, sys, time
import xml.etree.ElementTree as ET

APK, OUT = sys.argv[1], pathlib.Path(sys.argv[2])
PKG = ""  # the app walked: begin()
OUT.mkdir(parents=True, exist_ok=True)
step = 0


def adb(*a, check=True):
    return subprocess.run(["adb", *a], check=check, capture_output=True, timeout=180).stdout


def sh(*a, check=True):
    return adb("shell", *a, check=check).decode(errors="replace")


def screen():
    """Every node on the screen as (what it says, class, centre); none while a store's page keeps moving."""
    for _ in range(3):
        sh("rm", "-f", "/sdcard/ui.xml")       # a page that keeps moving can't be read: not the last one's words again
        sh("uiautomator", "dump", "/sdcard/ui.xml", check=False)
        try:
            root = ET.fromstring(adb("exec-out", "cat", "/sdcard/ui.xml"))
        except ET.ParseError:
            time.sleep(1)
            continue
        out = []
        for n in root.iter("node"):
            x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", n.get("bounds", "0 0 0 0")))
            if x2 > x1 and y2 > y1:
                out.append((" ".join(filter(None, (n.get("text"), n.get("content-desc")))), n.get("class", ""), ((x1 + x2) // 2, (y1 + y2) // 2)))
        return out
    return []


def snap(name):
    """The screen as it is, and the phone's log so far."""
    global step
    step += 1
    (OUT / "logcat.txt").write_bytes(adb("logcat", "-d", check=False))
    (OUT / f"{step:02d}-{name}.png").write_bytes(adb("exec-out", "screencap", "-p"))


def crashed():
    log = adb("logcat", "-d", "-b", "crash").decode(errors="replace")
    if PKG in log:
        snap("crash")
        raise SystemExit("the app crashed:\n" + log[-4000:])


def find(text, seconds=30, cls=None, exact=False):
    end = time.time() + seconds
    while True:
        nodes = screen()
        for said, kind, at in nodes:
            if (said.strip().lower() == text.lower() if exact else text.lower() in said.lower()) and (cls is None or cls in kind):
                return at
        crashed()
        if time.time() > end:
            snap("missing")
            raise SystemExit(f"not on the screen: {text}\non it: {[s for s, _, _ in nodes if s][:60]}")
        time.sleep(1)


def tap(text, **kw):
    sh("input", "tap", *map(str, find(text, **kw)))
    time.sleep(1.2)


def write(text):
    """Into the field on the screen."""
    at = find("", cls="EditText")
    sh("input", "tap", *map(str, at))
    time.sleep(1)
    sh("input", "text", text.replace(" ", "%s"))
    time.sleep(0.5)


def back():
    sh("input", "keyevent", "KEYCODE_BACK")
    time.sleep(1.5)


def front():
    return PKG in sh("dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity'")


def begin(pkg):
    """Installs the app and starts it."""
    global PKG
    PKG = pkg
    sh("settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
    adb("logcat", "-c", check=False)
    adb("install", "-r", APK)
    sh("am", "start", "-W", "-n", f"{PKG}/.MainActivity")


def steps():
    return step
