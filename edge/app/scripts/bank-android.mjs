// Puts the bank app's shell into the Android project that `tauri android init` generated: the activity, the job that syncs
// while the app is closed, the icon, portrait, no cloud backup of the app's data.
import { copyFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { activity, at, edit, icon, main, noEmojiFonts, onThePhone, project } from "./android.mjs";

const own = at("android/bank/"), { file, pkg } = activity();
// the demo has nobody's account in it, and its walk on an emulator takes pictures
writeFileSync(file, readFileSync(`${own}MainActivity.kt`, "utf8").replace("__PACKAGE__", pkg).replace("__SECURE__", String(!pkg.endsWith(".demo"))));
mkdirSync(`${main}java/dev/difme/background`, { recursive: true });
copyFileSync(`${own}SyncJob.kt`, `${main}java/dev/difme/background/SyncJob.kt`);
copyFileSync(`${own}bank.pro`, `${project}bank.pro`);

edit(`${main}AndroidManifest.xml`, [
  ...noEmojiFonts,
  ["    <application\n", `    <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <application\n`],
  ...onThePhone,
  ["        </activity>", `        </activity>
        <service android:name="dev.difme.background.SyncJob" android:permission="android.permission.BIND_JOB_SERVICE" android:exported="false" />`],
]);
icon(`${own}icon/icon.json`);
