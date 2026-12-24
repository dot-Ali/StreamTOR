package com.app.streamer.engine

/**
 * JNI bindings to `librust_engine.so`.
 *
 * Every call blocks, so always call these from a background thread.
 * The strings are JSON or a plain error message; see `rust-engine/src/lib.rs`.
 */
object RustBridge {
    init {
        System.loadLibrary("rust_engine")
    }

    external fun initEngine(cacheDirPath: String): String

    external fun inspectTorrentFiles(magnet: String): String

    external fun startStream(magnet: String, fileIndex: Int): String

    external fun getStreamStats(): String

    external fun stopStream(): String
}
