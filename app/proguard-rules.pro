# Preserve annotations and inner class metadata needed by kotlinx.serialization.
-keepattributes *Annotation*, InnerClasses, Signature

# Keep @Serializable models, companions, and generated serializers in PassPrint.
-keep,includedescriptorclasses class family.full.passprint.**$$serializer { *; }
-keepclassmembers class family.full.passprint.** {
    *** Companion;
}
-keepclasseswithmembers class family.full.passprint.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class family.full.passprint.** { *; }

# Keep WorkManager worker instantiated reflectively by WorkManager.
-keep class family.full.passprint.auth.TokenKeepaliveWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Keep PrintService and Activity entrypoints referenced by AndroidManifest.xml.
-keep class family.full.passprint.PassPrintApplication
-keep class family.full.passprint.service.IppPrintService
-keep class family.full.passprint.ui.MainActivity

# Optional TLS/annotation providers referenced dynamically by OkHttp/Okio.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
