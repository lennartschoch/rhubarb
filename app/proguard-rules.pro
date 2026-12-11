# The xterm.js page calls these through the WebView JavaScript bridge.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
# OkHttp / Okio optional platform classes
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# JSch loads crypto/KEX/cipher/signature classes dynamically by name via Class.forName
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.ietf.jgss.**
# librexterm's JNI entry points are bound by class and method name.
-keep class dev.jwise.rhubarb.ghostty.GhosttyBridge { native <methods>; *; }
