# The app's own code stays complete: the background workers are started by class
# name, and class names appear in the debug log. Only libraries are reduced.
-keep class com.jimmy0933.myplayer.** { *; }

# Readable names in error reports.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# Different error types are not merged into one: the log must name the real error.
-keep,allowshrinking class * extends java.lang.Throwable
