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

    lateinit var engine: ConversionEngine
        private set

    @Volatile
    var engineReady: Boolean = false
        private set

    @Volatile
    var initError: String? = null
        private set

    @Volatile
    var ytDlpUpdating: Boolean = false
        private set

    @Volatile
    var lastUpdateNote: String = ""
        private set

    val initDeferred: CompletableDeferred<Boolean> = CompletableDeferred()

    @Volatile
    private var engineStatusListener: (() -> Unit)? = null

    fun setEngineStatusListener(listener: (() -> Unit)?) {
        engineStatusListener = listener
    }

    override fun onCreate() {
        super.onCreate()

        // Application-scoped engine so background jobs survive Activity pause/rotation/close
        engine = ConversionEngine(applicationContext)

        appScope.launch {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                engineReady = true
                initDeferred.complete(true)
                engineStatusListener?.invoke()
                Log.i(TAG, "yt-dlp + FFmpeg initialized cleanly")

                // Auto-update yt-dlp to latest Nightly in the background (once every 12h)
                if (engine.shouldAutoUpdateYtDlp()) {
                    ytDlpUpdating = true
                    engineStatusListener?.invoke()
                    val res = engine.updateYtDlp(preferNightly = true)
                    ytDlpUpdating = false
                    lastUpdateNote = if (res.optBoolean("ok")) {
                        "yt-dlp ${res.optString("version")}"
                    } else {
                        "bundled (${engine.getYtDlpVersion()})"
                    }
                    engineStatusListener?.invoke()
                }
            } catch (e: Exception) {
                initError = e.message ?: e.toString()
                Log.e(TAG, "Failed to initialize youtubedl-android", e)
                initDeferred.complete(false)
                engineStatusListener?.invoke()
            }
        }
    }

    companion object {
        private const val TAG = "YTConverterApp"
    }
}
