package com.himproduction.ytconverter

import android.app.Application
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class YTConverterApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var engineReady: Boolean = false
        private set

    @Volatile
    var initError: String? = null
        private set

    val initDeferred: CompletableDeferred<Boolean> = CompletableDeferred()

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                engineReady = true
                initDeferred.complete(true)
                Log.i(TAG, "yt-dlp + FFmpeg initialized cleanly")
            } catch (e: Exception) {
                initError = e.message ?: e.toString()
                Log.e(TAG, "Failed to initialize youtubedl-android", e)
                initDeferred.complete(false)
            }
        }
    }

    companion object {
        private const val TAG = "YTConverterApp"
    }
}
