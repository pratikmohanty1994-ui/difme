// Puts the standalone wallet's shell (ADR-039) into the Android project that `tauri android init` generated: the bank app's
// activity without its sync (the wallet holds no money), the icon, portrait, no cloud backup of the app's data.
import { readFileSync, writeFileSync } from "node:fs";
import { activity, at, edit, icon, main, noEmojiFonts, onThePhone, project } from "./android.mjs";

const { file, pkg } = activity();
writeFileSync(file, readFileSync(at("android/bank/MainActivity.kt"), "utf8"));
edit(file, [
  ["__PACKAGE__", pkg],
  ["__SECURE__", String(!pkg.endsWith(".demo"))], // the demo has nobody's credentials, and its walk takes pictures
  ["import dev.difme.background.SyncJob\n", ""],
  ["  override fun onStop() {\n    SyncJob.plan(this)\n    super.onStop()\n  }\n\n", ""],
]);
writeFileSync(`${project}wallet.pro`, "# The app's page calls these by name.\n-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }\n");
edit(`${main}AndroidManifest.xml`, [...noEmojiFonts, ...onThePhone]);
icon(at("android/wallet/icon/icon.json"));
