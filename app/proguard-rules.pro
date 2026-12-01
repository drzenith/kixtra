# Kept for the hidden WebView (Cloudflare fallback): JavaScript calls these by name.
-keepclassmembers class com.drzenith.kixtra.net.WebFetcher$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}

# Readable crash stack traces.
-keepattributes SourceFile,LineNumberTable
