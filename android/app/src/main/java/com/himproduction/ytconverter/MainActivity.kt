package com.himproduction.ytconverter

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val appInstance: YTConverterApp
        get() = application as YTConverterApp
    private val engine: ConversionEngine
        get() = appInstance.engine

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mediaPlayer: MediaPlayer? = null
    private var pendingSharedUrl: String? = null
    private var pageLoaded = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#121212")
        window.navigationBarColor = Color.parseColor("#121212")

        requestNeededPermissions()
        pendingSharedUrl = extractShareIntentUrl(intent)

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageLoaded = true
                    pushJsEvent("window.__onEngineReady", buildHealthJson())
                    pushJsEvent("window.__onJobsSync", engine.getJobsArray().toString())
                    pendingSharedUrl?.let { shared ->
                        pushJsEvent("window.__onSharedUrl", JSONObject.quote(shared))
                        pendingSharedUrl = null
                    }
                }
            }
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }

        setContentView(webView)
        webView.loadUrl("file:///android_asset/mobile_ui.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ if (window.__handleAndroidBack) return window.__handleAndroidBack(); return false; })()"
                ) { handled ->
                    if (handled != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        engine.setListeners(
            onJobUpdate = { jobJson ->
                pushJsEvent("window.__onJobUpdate", jobJson.toString())
            },
            onActiveCountChanged = { activeCount ->
                runOnUiThread {
                    if (activeCount > 0) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        )
        appInstance.setEngineStatusListener {
            pushJsEvent("window.__onEngineReady", buildHealthJson())
        }
        // Re-sync live background job progress & history whenever returning to the app
        if (pageLoaded) {
            pushJsEvent("window.__onEngineReady", buildHealthJson())
            pushJsEvent("window.__onJobsSync", engine.getJobsArray().toString())
            pushJsEvent("window.__onHistorySync", engine.getHistoryArray().toString())
        }
    }

    override fun onStop() {
        // Detach UI callbacks cleanly while DownloadForegroundService keeps working in background!
        engine.setListeners(null, null)
        appInstance.setEngineStatusListener(null)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val shared = extractShareIntentUrl(intent)
        if (!shared.isNullOrBlank()) {
            if (pageLoaded) {
                pushJsEvent("window.__onSharedUrl", JSONObject.quote(shared))
            } else {
                pendingSharedUrl = shared
            }
        }
    }

    private fun requestNeededPermissions() {
        val toRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                toRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                toRequest.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (toRequest.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, toRequest.toTypedArray(), 1001)
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Exception) {
            true
        }
    }

    private fun extractShareIntentUrl(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            return engine.extractFirstYouTubeUrl(sharedText)
        }
        return null
    }

    /** Safely pushes JSON into WebView (escapes U+2028/U+2029 line separators) */
    private fun pushJsEvent(fnName: String, jsonLiteral: String) {
        val safe = jsonLiteral.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript("if (typeof $fnName === 'function') { $fnName($safe); }", null)
            }
        }
    }

    private fun buildHealthJson(): String {
        val app = appInstance
        return JSONObject().apply {
            put("version", "2.1.0")
            put("engine_ready", app.engineReady)
            put("ytdlp_updating", app.ytDlpUpdating)
            put("init_error", app.initError ?: "")
            put("yt_dlp_version", if (app.engineReady) engine.getYtDlpVersion() else "starting...")
            put("battery_unrestricted", isIgnoringBatteryOptimizations())
            put("settings", engine.getSettings())
        }.toString()
    }

    private fun playNativeIntroChime() {
        runOnUiThread {
            try {
                if (!engine.getSettings().optBoolean("intro_sound", true)) return@runOnUiThread
                mediaPlayer?.release()
                mediaPlayer = MediaPlayer.create(this, R.raw.intro_sound)?.apply {
                    setOnCompletionListener { mp ->
                        mp.release()
                        if (mediaPlayer === mp) mediaPlayer = null
                    }
                    start()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveContentUri(entry: JSONObject): Uri? {
        val uriStr = entry.optString("uri", "")
        if (uriStr.startsWith("content://")) {
            return Uri.parse(uriStr)
        }
        val filePath = entry.optString("file_path", "")
        if (filePath.isNotBlank()) {
            val file = File(filePath)
            if (file.exists()) {
                return FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            }
        }
        return null
    }

    override fun onDestroy() {
        mediaPlayer?.release()
        mediaPlayer = null
        uiScope.cancel()
        super.onDestroy()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun getHealth(): String = buildHealthJson()

        @JavascriptInterface
        fun getJobs(): String = engine.getJobsArray().toString()

        @JavascriptInterface
        fun clearFinishedJobs() {
            engine.clearFinishedJobs()
            pushJsEvent("window.__onJobsSync", engine.getJobsArray().toString())
        }

        @JavascriptInterface
        fun saveSettings(jsonStr: String): String {
            return engine.saveSettings(jsonStr).toString()
        }

        @JavascriptInterface
        fun playIntroSound() {
            playNativeIntroChime()
        }

        @JavascriptInterface
        fun requestClipboardPaste() {
            runOnUiThread {
                var clipText = ""
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val item = cm.primaryClip?.getItemAt(0)
                    clipText = item?.coerceToText(this@MainActivity)?.toString() ?: ""
                } catch (_: Exception) {
                }
                pushJsEvent("window.__onClipboardText", JSONObject.quote(clipText))
            }
        }

        @JavascriptInterface
        fun requestBackgroundPermission() {
            runOnUiThread {
                try {
                    @SuppressLint("BatteryLife")
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                        Toast.makeText(this@MainActivity, "Open Android Battery Settings to allow background activity.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun inspectUrl(url: String) {
            uiScope.launch(Dispatchers.IO) {
                val ready = appInstance.initDeferred.await()
                if (!ready) {
                    val err = JSONObject().put("ok", false)
                        .put("error", "Engine failed to initialize: ${appInstance.initError ?: "Unknown error"}")
                    pushJsEvent("window.__onInspectResult", err.toString())
                    return@launch
                }
                try {
                    val data = engine.inspectUrl(url)
                    val res = JSONObject().put("ok", true).put("data", data)
                    pushJsEvent("window.__onInspectResult", res.toString())
                } catch (e: Exception) {
                    val err = JSONObject().put("ok", false)
                        .put("error", e.message ?: "Could not fetch video info.")
                    pushJsEvent("window.__onInspectResult", err.toString())
                }
            }
        }

        @JavascriptInterface
        fun enqueueJob(payloadJson: String): String {
            return try {
                if (!appInstance.engineReady) {
                    return JSONObject().put("ok", false)
                        .put("error", "Conversion engine is still starting. Try again in a moment.")
                        .toString()
                }
                val res = engine.enqueueConversion(payloadJson)
                JSONObject().put("ok", true).put("job_id", res.getString("job_id")).toString()
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: "Failed to queue job.").toString()
            }
        }

        @JavascriptInterface
        fun cancelJob(jobId: String): Boolean = engine.cancelJob(jobId)

        @JavascriptInterface
        fun getHistory(): String = engine.getHistoryArray().toString()

        @JavascriptInterface
        fun openFile(jobId: String) {
            val entry = engine.findHistoryEntry(jobId) ?: return
            val uri = resolveContentUri(entry) ?: return
            val mime = entry.optString("mime_type", "*/*")
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, mime)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Open with"))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "No player app found to open this file.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun shareFile(jobId: String) {
            val entry = engine.findHistoryEntry(jobId) ?: return
            val uri = resolveContentUri(entry) ?: return
            val mime = entry.optString("mime_type", "*/*")
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Share media"))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Could not share this file.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun deleteFile(jobId: String): Boolean = engine.deleteHistoryEntry(jobId)

        @JavascriptInterface
        fun updateYtDlp(preferNightly: Boolean) {
            uiScope.launch(Dispatchers.IO) {
                appInstance.initDeferred.await()
                val res = engine.updateYtDlp(preferNightly)
                pushJsEvent("window.__onYtDlpUpdated", res.toString())
                pushJsEvent("window.__onEngineReady", buildHealthJson())
            }
        }
    }
}
