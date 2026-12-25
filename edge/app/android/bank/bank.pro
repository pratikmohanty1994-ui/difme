# The app's page calls these by name, and Rust finds the job's methods by theirs.
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
-keep class dev.difme.background.SyncJob { *; }
