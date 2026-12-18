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
    private lateinit var engine: ConversionEngine
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mediaPlayer: MediaPlayer? = null
    private var pendingSharedUrl: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#121212")
        window.navigationBarColor = Color.parseColor("#121212")

        engine = ConversionEngine(
            context = applicationContext,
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

        // Legacy storage permission only needed on Android 7-9 (API <= 28)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    1001
                )
            }
        }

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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val shared = extractShareIntentUrl(intent)
        if (!shared.isNullOrBlank()) {
            pushJsEvent("window.__onSharedUrl", JSONObject.quote(shared))
        }
    }

    private fun extractShareIntentUrl(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            return engine.extractFirstYouTubeUrl(sharedText)
        }
        return null
    }

    private fun pushJsEvent(fnName: String, jsonLiteral: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript("$fnName($jsonLiteral);", null)
            }
        }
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
        fun getHealth(): String {
            val app = application as YTConverterApp
            return JSONObject().apply {
                put("version", "2.0.0")
                put("engine_ready", app.engineReady)
                put("init_error", app.initError ?: "")
                put("yt_dlp_version", if (app.engineReady) engine.getYtDlpVersion() else "initializing...")
                put("output_dir", "Downloads/YTConverter")
                put("settings", engine.getSettings())
            }.toString()
        }

        @JavascriptInterface
        fun waitForEngine() {
            val app = application as YTConverterApp
            uiScope.launch(Dispatchers.IO) {
                app.initDeferred.await()
                pushJsEvent("window.__onEngineReady", getHealth())
            }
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
        fun getClipboardText(): String {
            var clipText = ""
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val item = cm.primaryClip?.getItemAt(0)
                    clipText = item?.coerceToText(this@MainActivity)?.toString() ?: ""
                } catch (_: Exception) {
                } finally {
                    latch.countDown()
                }
            }
            latch.await()
            return clipText
        }

        @JavascriptInterface
        fun inspectUrl(url: String) {
            val app = application as YTConverterApp
            uiScope.launch(Dispatchers.IO) {
                val ready = app.initDeferred.await()
                if (!ready) {
                    val err = JSONObject().put("ok", false)
                        .put("error", "Engine failed to initialize: ${app.initError ?: "Unknown error"}")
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
                val app = application as YTConverterApp
                if (!app.engineReady) {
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
        fun cancelJob(jobId: String): Boolean {
            return engine.cancelJob(jobId)
        }

        @JavascriptInterface
        fun getHistory(): String {
            return engine.getHistoryArray().toString()
        }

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
        fun deleteFile(jobId: String): Boolean {
            return engine.deleteHistoryEntry(jobId)
        }

        @JavascriptInterface
        fun updateYtDlp() {
            val app = application as YTConverterApp
            uiScope.launch(Dispatchers.IO) {
                app.initDeferred.await()
                val res = engine.updateYtDlp()
                pushJsEvent("window.__onYtDlpUpdated", res.toString())
            }
        }
    }
}
