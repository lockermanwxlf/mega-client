# Shrink and optimize, but keep class and member names: crash traces stay readable, and
# names stored on disk (enum names in SharedPreferences) stay stable between versions.
-dontobfuscate

# The MEGA SDK's Java classes are kept by mega-sdk/consumer-rules.pro, because the native
# library looks them up by name.

# The SDK's native filesystem layer looks this class and its members up by name over JNI
# (see the comment in FileWrapper.kt), so R8 must neither remove nor rename them.
-keep class mega.privacy.android.data.filewrapper.** { *; }
