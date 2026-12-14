# Keep Android components declared in AndroidManifest.xml.
-keep class com.phonemon.app.PhoneMonApp { *; }
-keep class com.phonemon.app.ui.MainActivity { *; }
-keep class com.phonemon.app.service.** { *; }
-keep class com.phonemon.app.sync.UsageSyncWorker { *; }

# Keep WorkManager worker constructors invoked by reflection.
-keepclassmembers class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Preserve Kotlin metadata for reflection and runtime checks.
-keepattributes RuntimeVisibleAnnotations,Signature,InnerClasses,EnclosingMethod
