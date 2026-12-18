# Keep WebView JavascriptInterface methods
-keepclassmembers class com.himproduction.ytconverter.MainActivity$AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
-keepattributes *Annotation*

# Keep youtubedl-android classes
-keep class com.yausername.** { *; }
