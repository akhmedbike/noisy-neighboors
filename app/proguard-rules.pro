# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.nightwatch.noise.**$$serializer { *; }
-keepclassmembers class com.nightwatch.noise.** { *** Companion; }
-keepclasseswithmembers class com.nightwatch.noise.** { kotlinx.serialization.KSerializer serializer(...); }
