# R8 is disabled in this build (isMinifyEnabled = false in app/build.gradle.kts), so these rules are
# not exercised by any build or test in this repository. They are a starting point for anyone who
# enables minification downstream; verify the result on a device before relying on it.

# SQLCipher calls into Java from native code; keep its classes and members intact.
-keep class net.zetetic.database.** { *; }

# kotlinx.serialization: keep the generated serializers of PocketHost's @Serializable classes.
-keepattributes *Annotation*, InnerClasses, Signature
-keepclassmembers class dev.pockethost.** {
    *** Companion;
}
-keepclasseswithmembers class dev.pockethost.** {
    kotlinx.serialization.KSerializer serializer(...);
}
