# Kotlin serialization supplies consumer rules. No credentials or endpoints are generated.

# Called by the APK-bundled encryption module via Android WebView.
-keepclassmembers class com.meetspace.core.data.AndroidSecureEngine$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
