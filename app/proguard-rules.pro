# Chaquopy loads Python and JNI bridges reflectively; keep its entry points
# if a future release build enables shrinking (currently minify is off).
-keep class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**
