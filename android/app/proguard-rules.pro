# Keep kotlinx.serialization serializers and protocol models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.photosend.android.protocol.**$$serializer { *; }
-keepclassmembers class com.photosend.android.protocol.** {
    *** Companion;
}
-keepclasseswithmembers class com.photosend.android.protocol.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.photosend.android.model.**$$serializer { *; }
-keepclassmembers class com.photosend.android.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.photosend.android.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.photosend.android.update.**$$serializer { *; }
-keepclassmembers class com.photosend.android.update.** {
    *** Companion;
}
-keepclasseswithmembers class com.photosend.android.update.** {
    kotlinx.serialization.KSerializer serializer(...);
}
