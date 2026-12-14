# The native library looks up the SWIG-generated classes and their callbacks by name.
# Keep all of them when the app is shrunk. (Narrowing this is part of the deferred
# size work; see DESIGN.md.)
-keep class nz.mega.sdk.** { *; }
