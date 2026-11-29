-keep class com.google.mlkit.** { *; }
-keep class com.assistant.EngineData { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn com.google.mlkit.**
# Stale keeps removed (batch 5): the two SmartAssistAccessibilityEngine
# keeps below named paths that do not exist
# (com.assistant.overlay.interceptor.* and
# com.assistant.adapter.smartassist.*). The live class is
# com.assistant.SmartAssistAccessibilityEngine and it is already kept by
# core/consumer-rules.pro ("* extends AccessibilityService") plus the
# manifest service declaration — no app keep is needed.
-keep class com.assistant.adapter.** extends android.app.Service { *; }
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**

# #149 (2026-11-29): Shizuku UserService is loaded by the Shizuku server
# via reflection (tries the (Context) constructor, then the no-arg one)
# — neither constructor is ever called from app code, so R8 member-level
# shrinking stripped them AND the whole implementation: the v334 APK's
# dex shows the service class (Ln0/Y4) as PUBLIC ABSTRACT with zero
# constructors and zero methods (v334 engine run: 41 requests sent,
# all timed out, 0 connected). Keep the service class, both
# constructors, and the AIDL Stub so the server can instantiate it.
-keep class com.assistant.ShellUserService { <init>(...); *; }
-keep class com.assistant.IShellService** { *; }
