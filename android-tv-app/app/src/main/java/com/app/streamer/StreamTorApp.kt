package com.app.streamer

import android.app.Application
import android.graphics.Bitmap
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache

/**
 * Caps image memory so scrolling never causes an OOM on a 1 GB RAM TV.
 * 16 MB cache, RGB_565 bitmaps (half the RAM of ARGB_8888).
 */
class StreamTorApp : Application(), ImageLoaderFactory {
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this).maxSizeBytes(16L * 1024 * 1024).build()
            }
            .bitmapConfig(Bitmap.Config.RGB_565)
            .crossfade(true)
            .build()
}
