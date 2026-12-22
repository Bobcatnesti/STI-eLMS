# WebView wrapper keeps its classes; nothing reflective beyond the framework.
-keep class ph.sti.elmscache.** { *; }

# zstd-jni links its native methods by class name: R8 must not rename it.
-keep class com.github.luben.zstd.** { *; }
