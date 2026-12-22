# RecapStudio Android Release ProGuard / R8 Keep Rules

# Keep Kotlinx Serialization models & serializers for Rust recap-core & Go Backend contracts
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class studio.recap.android.core.** {
    *** Companion;
}
-keepclasseswithmembers class studio.recap.android.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class studio.recap.android.data.** {
    *** Companion;
}
-keepclasseswithmembers class studio.recap.android.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep AndroidX Media3 Transformer & Effect classes
-keep class androidx.media3.transformer.** { *; }
-keep class androidx.media3.effect.** { *; }
