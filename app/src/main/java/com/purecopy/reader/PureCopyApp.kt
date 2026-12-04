package com.purecopy.reader

import android.app.Application
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.purecopy.reader.core.network.NetworkClientManager
import dagger.hilt.android.HiltAndroidApp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltAndroidApp
class PureCopyApp : Application(), Configuration.Provider, SingletonImageLoader.Factory {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var networkClientManager: NetworkClientManager

    override fun onCreate() {
        super.onCreate()
        installCrashRecorder()
    }

    /**
     * Writes every uncaught exception to
     * Android/data/com.purecopy.reader/files/crash/crash-<time>.txt before the
     * process dies, so a phone-side crash can be diagnosed without adb.
     */
    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { writeCrashLog(thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun writeCrashLog(thread: Thread, error: Throwable) {
        val base = getExternalFilesDir(null) ?: filesDir
        val dir = File(base, "crash").apply { mkdirs() }
        val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        File(dir, "crash-$name.txt").writeText(
            buildString {
                appendLine("CopyCopy ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("time=${Date()}")
                appendLine("thread=${thread.name}")
                appendLine("---")
                appendLine(Log.getStackTraceString(error))
            }
        )
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(context)
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { networkClientManager.imageClient }
                    )
                )
            }
            // Coil 3 has no maxParallelism knob; page fetches are bounded by the
            // shared OkHttp dispatcher (64 requests) instead. Nothing to set here.
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.30)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(512L * 1024L * 1024L)
                    .build()
            }
            .crossfade(150)
            .build()
    }
}
