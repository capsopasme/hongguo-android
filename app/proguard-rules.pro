# R8 for the release APK (0.9.0). Shrinking and code optimisation are on; names are kept (-dontobfuscate) so stack
# traces stay readable and nothing that builds a key from a class or enum name can drift.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,Signature,*Annotation*,InnerClasses,EnclosingMethod

# Enum names are persisted (preferences) and looked up with valueOf().
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# BouncyCastle is used directly (SM3Digest, Base64), never as a JCA provider; parts of the jar it ships with reference
# JDK-only packages that do not exist on Android.
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.awt.**
-dontwarn java.lang.management.**
