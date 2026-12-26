# Readable names in error reports.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# Different error types are not merged into one: the log must name the real error.
-keep,allowshrinking class * extends java.lang.Throwable
