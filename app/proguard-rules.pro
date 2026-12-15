# Keep kotlinx.serialization generated serializers.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class com.scenecue.domain.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.scenecue.domain.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
