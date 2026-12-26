# Project-specific R8/ProGuard rules for the release build.
# Keep Kadb's classes in case any path relies on reflection during TLS/pairing.
-keep class com.flyfishxu.kadb.** { *; }
