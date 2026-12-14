# Keep ONNX Runtime, QuickJS, JNI bridge & kotlinx.serialization symbols
-keep class ai.onnxruntime.** { *; }
-keep class com.dokar.quickjs.** { *; }
-keep class com.voxfigura.android.core.nativedsp.** { *; }
-keep class androidx.sqlite.** { *; }

-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod

-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.voxfigura.android.MainActivity$VoxFiguraAndroidBridge {
    *;
}

-keepclassmembers class com.voxfigura.android.** {
    *** Companion;
}

-keep,includedescriptorclasses class com.voxfigura.android.**$$serializer {
    *;
}
-keepclassmembers class com.voxfigura.android.**$$Companion {
    *** serializer(...);
}

# Desktop-only optional references in Ktor CIO / SLF4J / QuickJS JVM transitive libs
-dontwarn org.fusesource.jansi.**
-dontwarn java.lang.management.**
-dontwarn javax.naming.**
-dontwarn org.slf4j.impl.**
