// Puts OfferMate's shell into the Android project that `tauri android init` generated: the activity, the page reader,
// the icon, light system bars, portrait, no cloud backup of the app's data, the microphone (ADR-048; asked for the first time the person taps it), and product links shared from other apps.
import { copyFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { activity, at, edit, icon, main, noEmojiFonts, onThePhone, project } from "./android.mjs";

const own = at("android/offermate/"), { file, pkg } = activity();
// the bank pages of a card payment that are not on a bank's own .bank.in address, comma-separated
const otpHosts = (process.env.DIFME_OFFERMATE_OTP_HOSTS ?? "").split(",").map((h) => h.trim().toLowerCase()).filter(Boolean);
for (const h of otpHosts) if (!/^([a-z0-9-]+\.)+[a-z]{2,}$/.test(h)) throw new Error(`DIFME_OFFERMATE_OTP_HOSTS: not a host name: ${h}`);
writeFileSync(file, readFileSync(`${own}MainActivity.kt`, "utf8").replace("__PACKAGE__", pkg).replace("__OTP_HOSTS__", otpHosts.join(",")));
writeFileSync(file.replace("MainActivity.kt", "Speaker.kt"), readFileSync(`${own}Speaker.kt`, "utf8").replace("__PACKAGE__", pkg));

mkdirSync(`${main}assets`, { recursive: true });
for (const js of ["reader.js", "otp.js"]) copyFileSync(`${own}${js}`, `${main}assets/${js}`);
copyFileSync(`${own}offermate.pro`, `${project}offermate.pro`);

edit(`${main}AndroidManifest.xml`, [
  ...noEmojiFonts,
  ["    <application\n", `    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />
    <uses-feature android:name="android.hardware.microphone" android:required="false" />
    <queries><intent><action android:name="android.intent.action.TTS_SERVICE" /></intent></queries>
    <application\n`],
  ...onThePhone,
  ["            </intent-filter>\n        </activity>", `            </intent-filter>
            <intent-filter>
                <action android:name="android.intent.action.SEND" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="text/plain" />
            </intent-filter>
        </activity>`],
]);
for (const dir of ["values", "values-night"]) {
  edit(`${main}res/${dir}/themes.xml`, [["Theme.Material3.DayNight.NoActionBar", "Theme.Material3.Light.NoActionBar"], ["</style>", '    <item name="android:windowBackground">@color/offermate_page</item>\n    </style>']]);
}
writeFileSync(`${main}res/values/offermate.xml`, '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="offermate_page">#F8FAFC</color>\n</resources>\n');

icon(`${own}icon/icon.json`);
