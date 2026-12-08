# Vavan CAD ProGuard / R8 Release Rules

# Keep WebView <-> Kotlin JavascriptInterface bridge intact under R8 minification
-keepattributes JavascriptInterface
-keepattributes *Annotation*

-keepclassmembers class com.vavan.cad.parser.LibreDwgAndroidEngine$JsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.vavan.cad.parser.LibreDwgAndroidEngine$JsBridge { *; }
