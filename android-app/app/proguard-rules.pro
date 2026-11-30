# Keep gomobile / gobind JNI bridge classes for embedded Tailscale (tsnet)
-keep class go.** { *; }
-keep class com.antigravity.remote.tsnet.** { *; }
-dontwarn go.**
