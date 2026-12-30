# The gomobile AAR ships its own consumer rules; these are the same, restated in case
# the local-AAR path ever stops applying them.
-keep class go.** { *; }
-keep class libv2ray.** { *; }

# The subscription logos' SVG renderer; it reads its own classes reflectively.
-keep class com.caverock.androidsvg.** { *; }

# FoxyVPN's sing-box engine (ported from FoxyVPN).
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class io.nekohasekai.libbox.** { *; }
-dontwarn io.nekohasekai.libbox.**
-keep class go.** { *; }
-dontwarn go.**
-keep class com.vauth.foxyvpn.vpn.FoxyPlatformInterface { *; }
-keep class * implements io.nekohasekai.libbox.PlatformInterface { *; }
-keep class * implements io.nekohasekai.libbox.CommandServerHandler { *; }
-keep class * implements io.nekohasekai.libbox.CommandClientHandler { *; }
-keep class * implements io.nekohasekai.libbox.AutoRedirectHandler { *; }
-keep class com.vauth.foxyvpn.data.** { *; }
-keep class com.vauth.foxyvpn.vpn.IpLocationInfo { *; }
-keep class com.vauth.foxyvpn.vpn.VpnLiveStats { *; }
-keepattributes JavascriptInterface, *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
