# Chiroot personal APK — minify is disabled for the release build,
# these rules are kept as a safety net if minify is ever enabled.
-keepattributes JavascriptInterface
-keepclassmembers class com.chiroot.personal.MainActivity$* {
    @android.webkit.JavascriptInterface <methods>;
}
