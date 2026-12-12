# Keep Kotlinx Serialization serializers & models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.midrive.**$$serializer { *; }
-keepclassmembers class com.midrive.** {
    *** Companion;
}
-keepclasseswithmembers class com.midrive.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Room
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Media3 / ExoPlayer
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Keep custom WorkManager worker constructor
-keep class com.midrive.gallery.data.sync.AutoBackupWorker { *; }

# Keep Rust JNI bridge methods and Kotlinx Serialization DTOs
-keep class com.midrive.gallery.rust.AetherNative { *; }
-keep class com.midrive.gallery.rust.RustCloudStorageProvider$Rust* { *; }

