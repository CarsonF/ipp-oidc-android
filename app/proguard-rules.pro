# Preserve annotations and inner class metadata needed by kotlinx.serialization.
-keepattributes *Annotation*, InnerClasses, Signature

# Keep @Serializable models, companions, and generated serializers in IPP OIDC.
-keep,includedescriptorclasses class family.full.ippoidc.**$$serializer { *; }
-keepclassmembers class family.full.ippoidc.** {
    *** Companion;
}
-keepclasseswithmembers class family.full.ippoidc.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class family.full.ippoidc.** { *; }

# Keep WorkManager worker instantiated reflectively by WorkManager.
-keep class family.full.ippoidc.auth.TokenKeepaliveWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Keep PrintService and Activity entrypoints referenced by AndroidManifest.xml.
-keep class family.full.ippoidc.IppOidcApplication
-keep class family.full.ippoidc.service.IppPrintService
-keep class family.full.ippoidc.ui.MainActivity

# Optional TLS/annotation providers referenced dynamically by OkHttp/Okio.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
