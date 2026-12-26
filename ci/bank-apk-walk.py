#!/usr/bin/env python3
"""Walks CrestMate's demo APK (the bank app) on a running emulator: bank-apk-walk.py <apk> <screens dir>.
Pays offline with the phone's own core, leaves the app, and runs the sync Android does while it is closed (ADR-016)."""
import re, time
from apkwalk import adb, back, begin, crashed, find, front, sh, snap, steps, tap

PKG = "dev.difme.edge.demo"
REGULAR = "1602"  # SyncJob.kt

begin(PKG)
find("Total in savings", 120)
find("CrestMate", exact=True)
snap("home")
for tab, says in (("Pay", "Send money"), ("Ask DIFME", "What should be done?"), ("Mandates", "What your agents may do"), ("Wallet", "Credentials")):
    tap(tab, cls="Button", exact=True)
    find(says)
    snap(tab.split()[0].lower())
tap("Offline pay")
find("Corner tea stall")                 # filled in: a first payment takes one tap
snap("offline")
tap("Pay", cls="Button", exact=True)
find("it settles at the next sync")
find("1 payment waiting")
snap("paid-offline")
back()                                   # Back goes Home first
find("Total in savings")
sh("settings", "put", "system", "font_scale", "1.3")
time.sleep(4)
snap("larger-text")
sh("settings", "put", "system", "font_scale", "1.0")
time.sleep(4)
back()
if front():
    raise SystemExit("Back does not leave the app")

# closed: Android starts the app's process again for the job alone, without its page
time.sleep(5)
sh("am", "force-stop", PKG)              # this also drops its jobs, so the app is opened and left once more
sh("am", "start", "-W", "-n", f"{PKG}/.MainActivity")
find("Total in savings", 60)
tap("Wallet", cls="Button", exact=True)
tap("Offline pay")
find("1 payment waiting")                # kept in the phone's sealed store
back()
back()
time.sleep(5)
if REGULAR not in sh("dumpsys", "jobscheduler", PKG):
    raise SystemExit("the sync is not planned")
for _ in range(10):
    sh("am", "kill", PKG)                # as Android does when it needs the memory
    if not sh("pidof", PKG, check=False).strip():
        break
    time.sleep(2)
else:
    raise SystemExit("the app does not close")
adb("logcat", "-c", check=False)
print(sh("cmd", "jobscheduler", "run", "-f", PKG, REGULAR).strip())
for _ in range(60):
    said = re.findall(r"DifmeSync\S*\s*:\s*(.*)", adb("logcat", "-d", check=False).decode(errors="replace"))
    if said:
        break
    time.sleep(1)
print("the job said:", said)
if not said or not said[0].startswith("synced:"):
    snap("no-sync")
    raise SystemExit("the sync did not run while the app was closed")
sh("am", "start", "-W", "-n", f"{PKG}/.MainActivity")
find("Total in savings", 60)             # and the app opens on the same store afterwards
tap("Wallet", cls="Button", exact=True)
tap("Offline pay")
find("1 payment waiting")
snap("after-sync")
crashed()
print(f"walked {steps()} screens")
