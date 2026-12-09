-keep class org.drinkless.tdlib.** { *; }
-dontwarn org.drinkless.tdlib.**

# Keep kotlinx.serialization models & generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.infinity.dailygroupmessenger.model.** { *; }

# Hosted bot engine: config models + generated serializers + native modules survive R8.
-keep class com.infinity.dailygroupmessenger.bot.**$$serializer { *; }
-keepclassmembers class com.infinity.dailygroupmessenger.bot.** {
    *** Companion;
}
-keepclasseswithmembers class com.infinity.dailygroupmessenger.bot.** {
    kotlinx.serialization.KSerializer serializer(...);
}
