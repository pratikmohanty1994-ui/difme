// What our Android builds share: they change the project that `tauri android init` generated. Every edit must find exactly
// what it expects, so a new Tauri template fails the build instead of dropping a piece.
import { execFileSync } from "node:child_process";
import { cpSync, existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

export const at = (p) => fileURLToPath(new URL(`../${p}`, import.meta.url));
export const project = at("src-tauri/gen/android/app/"), main = `${project}src/main/`;

export function edit(file, pairs) {
  let text = readFileSync(file, "utf8");
  for (const [from, to] of pairs) {
    if (text.split(from).length !== 2) throw new Error(`${file}: expected once: ${from}`);
    text = text.replace(from, () => to);
  }
  writeFileSync(file, text);
}

/** The generated activity: its file and package. */
export function activity() {
  const found = readdirSync(`${main}java`, { recursive: true }).map(String).filter((f) => f.endsWith("MainActivity.kt"));
  if (found.length !== 1) throw new Error(`expected one MainActivity.kt, found ${found.length}`);
  const file = `${main}java/${found[0]}`;
  return { file, pkg: /^package ([\w.]+)$/m.exec(readFileSync(file, "utf8"))[1] };
}

/** androidx's emoji fonts come from Google Play services, and Android ends an app that uses them when those update themselves.
 * The app's own page draws all its text, so it does without. */
export const noEmojiFonts = [
  ['<manifest xmlns:android="http://schemas.android.com/apk/res/android"', '<manifest xmlns:android="http://schemas.android.com/apk/res/android" xmlns:tools="http://schemas.android.com/tools"'],
  ["    </application>", `        <provider android:name="androidx.startup.InitializationProvider" android:authorities="\${applicationId}.androidx-startup" android:exported="false" tools:node="merge">
            <meta-data android:name="androidx.emoji2.text.EmojiCompatInitializer" tools:node="remove" />
        </provider>
    </application>`],
];
/** The app's data stays on the phone, and the keyboard makes the page smaller. */
export const onThePhone = [
  ["<application\n", '<application\n        android:allowBackup="false"\n        android:fullBackupContent="false"\n'],
  ['            android:launchMode="singleTask"\n', '            android:launchMode="singleTask"\n            android:screenOrientation="portrait"\n            android:windowSoftInputMode="adjustResize"\n'],
];

/** Draws the icon into a folder of its own: the default would also replace the wallet's icons in src-tauri/icons. */
export function icon(spec) {
  const icons = mkdtempSync(join(tmpdir(), "app-icon-"));
  execFileSync("npx", ["tauri", "icon", spec, "--output", icons], { cwd: at("."), stdio: "ignore" });
  if (existsSync(`${icons}/android`)) cpSync(`${icons}/android`, `${main}res`, { recursive: true });
  rmSync(icons, { recursive: true });
  if (!existsSync(`${main}res/mipmap-anydpi-v26/ic_launcher.xml`)) throw new Error("the icon was not written");
}
