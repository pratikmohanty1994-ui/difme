#!/usr/bin/env python3
"""Walks the standalone wallet's demo APK on a running emulator: wallet-apk-walk.py <apk> <screens dir> (ADR-039).
Answers a request, takes an offer, both also as links another app opens, and finds everything again after a restart."""
import time
from apkwalk import back, begin, crashed, find, front, sh, snap, steps, tap

PKG = "dev.difme.wallet.demo"
OFFER = "openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Foid4vci%2Foffers%2Ffolio-1"
REQUEST = "openid4vp://?client_id=demo\\&vct=BankAccountVC"  # & is the phone's shell's otherwise


def link(url):
    sh("am", "start", "-a", "android.intent.action.VIEW", "-d", url, PKG)
    time.sleep(2)


begin(PKG)
find("Bank account", 120)
find("simulated issuers")
snap("home")
tap("details", cls="Button")             # the bank account's card
find("Issued by")
snap("credential")
back()                                   # closes the credential, not the app
tap("A broker asks for your bank account")
find("asks to see")
find("IFSC")
back()                                   # a request is answered, not swiped away
find("asks to see")
snap("request")
tap("Share", cls="Button", exact=True)
find("Shared with vc.difme.local")
snap("shared")
link(OFFER)                              # from another app, with the wallet open
find("from https://vc.difme.local")
snap("offer")
tap("Add to wallet")                     # the demo's code is filled in
find("Mutual fund folio")
find("Added to your wallet")
snap("added")
sh("am", "force-stop", PKG)
link(REQUEST)                            # and with the wallet closed: it opens on the request
find("asks to see", 60)
snap("request-from-a-link")
tap("Don't share", cls="Button", exact=True)
find("Nothing was shared")
find("Mutual fund folio")                # kept
sh("settings", "put", "system", "font_scale", "1.3")
time.sleep(4)
snap("larger-text")
sh("settings", "put", "system", "font_scale", "1.0")
time.sleep(4)
back()
if front():
    raise SystemExit("Back does not leave the app")
crashed()
print(f"walked {steps()} screens")
