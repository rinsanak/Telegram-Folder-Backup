# TDLib's native methods refer to Java classes, fields, and methods by name.
-keep class org.drinkless.tdlib.** { *; }

# Existing WorkManager rows store these class names across an APK update.
-keep class com.rinsanak.folderbackup.SyncWorker { public <init>(...); }
-keep class com.rinsanak.folderbackup.SyncWorker$Tick { public <init>(...); }
