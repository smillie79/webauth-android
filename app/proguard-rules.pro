# R8 full-mode rules for au.com.webauth.
#
# Keep file/line metadata so Play Console crash reports stay readable. Class
# names are still obfuscated; only the source-file attribute is rewritten.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# BouncyCastle is used only for Argon2id key derivation. Keep the two entry
# points stable, and silence missing-class warnings for the parts of the jar
# that Argon2 never reaches. Everything else in BC can shrink and obfuscate.
-keep class org.bouncycastle.crypto.generators.Argon2BytesGenerator { *; }
-keep class org.bouncycastle.crypto.params.Argon2Parameters { *; }
-dontwarn org.bouncycastle.**

# Companion identity bridge: the manifest names the service and the AIDL Stub
# is the Binder surface. Keep both names and members stable.
-keep class au.com.webauth.IdentityService { *; }
-keep class au.com.webauth.identity.** { *; }
