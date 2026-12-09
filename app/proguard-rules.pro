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
# The Python engine calls back into Kotlin by method name (sink.log), so keep the bridge intact.
-keep class com.infinity.dailygroupmessenger.bot.pythonengine.** { *; }
-keep interface com.infinity.dailygroupmessenger.bot.pythonengine.** { *; }

# Chaquopy is driven from native code / JNI; keep its runtime classes reachable.
-keep class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**
-keepclassmembers class com.infinity.dailygroupmessenger.bot.** {
    *** Companion;
}
-keepclasseswithmembers class com.infinity.dailygroupmessenger.bot.** {
    kotlinx.serialization.KSerializer serializer(...);
}
