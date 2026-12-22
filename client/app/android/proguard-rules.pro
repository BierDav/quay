# Quay release R8 / ProGuard keep rules.
# Keep kotlinx.serialization serializers, Ktor engines, PowerSync JNI bindings, Koin, and Media3.

-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod

# kotlinx.serialization
-keep,includedescriptorclasses class quay.**$$serializer { *; }
-keepclassmembers class quay.** {
    *** Companion;
}
-keepclasseswithmembers class quay.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# PowerSync native SQLite bindings
-keep class com.powersync.** { *; }
-keep class co.touchlab.sqliter.** { *; }

# Koin reflection / scope metadata
-keep class org.koin.** { *; }

# Media3 ExoPlayer / HLS
-keep class androidx.media3.** { *; }

# Quay's source is public, so its names are no secret, and crash reports stay readable without a mapping file.
-dontobfuscate
-keepattributes SourceFile, LineNumberTable
