# Keep the JNI entry points: Rust looks them up by name.
-keepclasseswithmembernames class com.app.streamer.engine.RustBridge {
    native <methods>;
}

# Media3 and Compose ship their own consumer rules.
-dontwarn org.jetbrains.annotations.**
