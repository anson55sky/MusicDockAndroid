# jaudiotagger 通过反射加载各类格式的读写器，必须整体保留
-keep class org.jaudiotagger.** { *; }
-dontwarn org.jaudiotagger.**

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# 本工程 release 默认不混淆，以上规则仅在你手动开启 minify 时生效
