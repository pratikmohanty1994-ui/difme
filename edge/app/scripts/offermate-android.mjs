// Puts OfferMate's shell into the Android project that `tauri android init` generated: the activity, the page reader,
// the icon, light system bars, portrait, no cloud backup of the app's data, the microphone (ADR-048; asked for the first time the person taps it), and product links shared from other apps.
// Every edit must find exactly what it expects, so a new Tauri template fails the build instead of dropping a piece.
import { execFileSync } from "node:child_process";
import { copyFileSync, cpSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const at = (p) => fileURLToPath(new URL(`../${p}`, import.meta.url));
const own = at("android/offermate/"), project = at("src-tauri/gen/android/app/"), main = `${project}src/main/`;

function edit(file, pairs) {
  let text = readFileSync(file, "utf8");
  for (const [from, to] of pairs) {
    if (text.split(from).length !== 2) throw new Error(`${file}: expected once: ${from}`);
    text = text.replace(from, () => to);
  }
  writeFileSync(file, text);
}

const activity = readdirSync(`${main}java`, { recursive: true }).map(String).filter((f) => f.endsWith("MainActivity.kt"));
if (activity.length !== 1) throw new Error(`expected one MainActivity.kt, found ${activity.length}`);
const pkg = /^package ([\w.]+)$/m.exec(readFileSync(`${main}java/${activity[0]}`, "utf8"))[1];
// the bank pages of a card payment that are not on a bank's own .bank.in address, comma-separated
const otpHosts = (process.env.DIFME_OFFERMATE_OTP_HOSTS ?? "").split(",").map((h) => h.trim().toLowerCase()).filter(Boolean);
for (const h of otpHosts) if (!/^([a-z0-9-]+\.)+[a-z]{2,}$/.test(h)) throw new Error(`DIFME_OFFERMATE_OTP_HOSTS: not a host name: ${h}`);
writeFileSync(`${main}java/${activity[0]}`, readFileSync(`${own}MainActivity.kt`, "utf8").replace("__PACKAGE__", pkg).replace("__OTP_HOSTS__", otpHosts.join(",")));
writeFileSync(`${main}java/${activity[0].replace("MainActivity.kt", "Speaker.kt")}`, readFileSync(`${own}Speaker.kt`, "utf8").replace("__PACKAGE__", pkg));

mkdirSync(`${main}assets`, { recursive: true });
for (const js of ["reader.js", "otp.js"]) copyFileSync(`${own}${js}`, `${main}assets/${js}`);
copyFileSync(`${own}offermate.pro`, `${project}offermate.pro`);

// androidx's emoji fonts come from Google Play services, and Android ends an app that uses them when those update themselves.
// The app's own page draws all its text, so it does without.
edit(`${main}AndroidManifest.xml`, [
  ['<manifest xmlns:android="http://schemas.android.com/apk/res/android"', '<manifest xmlns:android="http://schemas.android.com/apk/res/android" xmlns:tools="http://schemas.android.com/tools"'],
  ["    </application>", `        <provider android:name="androidx.startup.InitializationProvider" android:authorities="\${applicationId}.androidx-startup" android:exported="false" tools:node="merge">
            <meta-data android:name="androidx.emoji2.text.EmojiCompatInitializer" tools:node="remove" />
        </provider>
    </application>`],
  ["    <application\n", `    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />
    <uses-feature android:name="android.hardware.microphone" android:required="false" />
    <queries><intent><action android:name="android.intent.action.TTS_SERVICE" /></intent></queries>
    <application\n`],
  ["<application\n", '<application\n        android:allowBackup="false"\n        android:fullBackupContent="false"\n'],
  ['            android:launchMode="singleTask"\n', '            android:launchMode="singleTask"\n            android:screenOrientation="portrait"\n            android:windowSoftInputMode="adjustResize"\n'],
  ["            </intent-filter>\n        </activity>", `            </intent-filter>
            <intent-filter>
                <action android:name="android.intent.action.SEND" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="text/plain" />
            </intent-filter>
        </activity>`],
]);
for (const dir of ["values", "values-night"]) {
  const file = `${main}res/${dir}/themes.xml`;
  edit(file, [["Theme.Material3.DayNight.NoActionBar", "Theme.Material3.Light.NoActionBar"], ["</style>", '    <item name="android:windowBackground">@color/offermate_page</item>\n    </style>']]);
}
writeFileSync(`${main}res/values/offermate.xml`, '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="offermate_page">#F8FAFC</color>\n</resources>\n');

// into a folder of its own: the default would also replace the wallet's icons in src-tauri/icons
const icons = mkdtempSync(join(tmpdir(), "offermate-icon-"));
execFileSync("npx", ["tauri", "icon", `${own}icon/icon.json`, "--output", icons], { cwd: at("."), stdio: "ignore" });
if (existsSync(`${icons}/android`)) cpSync(`${icons}/android`, `${main}res`, { recursive: true });
rmSync(icons, { recursive: true });
if (!existsSync(`${main}res/mipmap-anydpi-v26/ic_launcher.xml`)) throw new Error("the icon was not written");
