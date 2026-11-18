# Haze is open source: renaming classes hides nothing, and it is the part of
# R8 that breaks libraries which find classes by name at runtime (kmp-tor,
# Ktor, kotlinx.serialization). Shrinking and optimizing still apply.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# BouncyCastle
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# kmp-tor (embedded Tor) — uses reflection / native resource loading
-keep class io.matthewnelson.** { *; }
-dontwarn io.matthewnelson.**

# Ktor's IntelliJ debugger detector reads java.lang.management, which exists
# on a desktop JVM only; on Android that code path is never reached.
-dontwarn java.lang.management.**
