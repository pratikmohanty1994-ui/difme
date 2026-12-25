#!/usr/bin/env python3
"""Walks the OfferMate demo APK on a running emulator: offermate-apk-walk.py <apk> <screens dir>.
It finds things by the text a screen reader would say, taps them, keeps a screenshot of each step and fails on a crash."""
import pathlib, re, subprocess, sys, time
import xml.etree.ElementTree as ET

APK, OUT = sys.argv[1], pathlib.Path(sys.argv[2])
PKG = "com.kaveq.offermate.demo"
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


def find(text, seconds=30, cls=None):
    end = time.time() + seconds
    while True:
        nodes = screen()
        for said, kind, at in nodes:
            if text.lower() in said.lower() and (cls is None or cls in kind):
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


sh("settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
adb("logcat", "-c", check=False)
adb("install", "-r", APK)
sh("am", "start", "-W", "-n", f"{PKG}/.MainActivity")
find("Continue with mobile", 120)
snap("welcome")
tap("Continue with mobile")
find("9876543210")                       # every field is filled in: nothing is typed on the way in
snap("phone")
tap("Continue", cls="Button")
find("482913")
tap("Continue", cls="Button")
find("Asha Verma")
tap("Get started")
find("Your budget")
snap("budget")

back()                                   # Back closes the sheet, not the app
find("ready to shop")
snap("agents")
tap("Speak to OfferMate")                # before any other native call: the app's first answer must arrive by itself
find("Download 57 MB")
snap("voice")
back()
find("ready to shop")
tap("Set your budget", cls="Button")
tap("Confirm my budget", cls="Button")
tap("Use fingerprint", cls="Button")
tap("Approve with passkey", cls="Button")
find("Left to spend")
snap("budget-on")
sh("settings", "put", "system", "font_scale", "1.3")    # the larger text many people use: for looking at
time.sleep(4)
snap("larger-text")
sh("settings", "put", "system", "font_scale", "1.0")
time.sleep(4)
tap("Stores")
snap("stores")
tap("Check again")                       # the app's native side reads the banks' pages; whether they answer is not ours
time.sleep(8)
snap("offers-again")
tap("Flipkart")
snap("store")
tap("Shop on Flipkart")
time.sleep(12)
snap("inside-a-store")


def says(text):
    return next((at for said, _, at in screen() if text.lower() in said.lower()), None)


# a real product, read as the shopper sees it. The store's site is not ours: if it changes, this is a note, not a failure
shown = False
w, h = map(int, re.findall(r"\d+", sh("wm", "size"))[:2])


def touch(x, y, wait):
    """By place, in parts of the screen: a store's moving page can't be read."""
    sh("input", "tap", str(int(w * x)), str(int(h * y)))
    time.sleep(wait)


touch(.5, .244, 4)                       # the store's search box
sh("input", "text", "wireless%sheadphones")
sh("input", "keyevent", "KEYCODE_ENTER")
time.sleep(10)
snap("search")
touch(.73, .70, 15)                      # a product's picture in the results
snap("product-in-store")
touch(.85, .942, 4)                      # our "Buy it for me"
shown = says("What your agents can take off") is not None
if shown:
    snap("product")
    print("read at the store:", [said for said, _, _ in screen() if said][:24])
    back()
else:
    print("::warning::no product was read at the store: see the screenshots")
    touch(.07, .084, 3)                  # our Close
for _ in range(4):
    if says("Left to spend"):
        break
    back()
find("Left to spend")

# a link shared from another app
sh("am start -W -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "
   f"'Running shoes https://www.myntra.com/sports-shoes/acme/running-shoes/12345678/buy' -n {PKG}/.MainActivity")
find("running shoes")
snap("shared-link")
for _ in range(5):                       # Back leaves the app at the end, as Android apps do
    if not front():
        break
    back()
if front():
    raise SystemExit("Back never leaves the app")
sh("am", "start", "-W", "-n", f"{PKG}/.MainActivity")
find("Agents")
snap("back-again")

# started anew, the app finds its keys again; they are in Android's key store, not in a file of the app
sh("am", "force-stop", PKG)
sh("am", "start", "-W", "-n", f"{PKG}/.MainActivity")
for _ in range(60):
    if says("Left to spend") or says("Continue with mobile"):
        break
    crashed()
    time.sleep(1)
else:
    snap("no-second-start")
    raise SystemExit("the app does not start a second time")
adb("root")
adb("wait-for-device")
files = sh("find", f"/data/data/{PKG}", "-name", "'keystore.*'").split()
if [f.rsplit("/", 1)[1] for f in files] != ["keystore.hardware"]:
    raise SystemExit(f"the app's keys are not in the phone's key store: {files}")
crashed()
print(f"walked {step} screens")
