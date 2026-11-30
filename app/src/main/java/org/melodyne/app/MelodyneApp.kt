package org.melodyne.app

import android.app.Application
import android.content.ComponentCallbacks2
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.imageLoader
import coil.memory.MemoryCache
import org.melodyne.app.di.ServiceLocator
import org.melodyne.app.util.CrashLog

class MelodyneApp : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        ServiceLocator.init(this)
        CrashLog.install(ServiceLocator.prefs)
        runCatching { org.melodyne.app.data.update.UpdateScheduler.ensure(this) }
        runCatching { org.melodyne.app.data.local.CacheCleaner.sweepOnStart(this) }
        org.melodyne.app.player.FrugalMonitor.start(this)
    }

    /**
     * Artwork is the app's biggest memory user, so its in-memory cache is kept small (12 MB, a couple of dozen covers),
     * opaque pictures use half-size bitmaps, and the rest waits on disk.
     */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .memoryCache { MemoryCache.Builder(this).maxSizeBytes(12 * 1024 * 1024).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("image_cache")).maxSizeBytes(24L * 1024 * 1024).build() }
        .allowRgb565(true)
        .build()

    /** Once the app is out of sight, the pictures in memory go too; they come back from disk in a moment. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) imageLoader.memoryCache?.clear()
    }
}
