package com.himproduction.ytconverter

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.roundToInt

class ConversionEngine(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("him_yt_converter_prefs", Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadExecutor()

    private val jobs = ConcurrentHashMap<String, JSONObject>()
    private val cancelledFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val activeCounter = AtomicInteger(0)
    private val lastNotifUpdateMs = AtomicLong(0L)

    @Volatile
    private var jobUpdateListener: ((JSONObject) -> Unit)? = null

    @Volatile
    private var activeCountListener: ((Int) -> Unit)? = null

    fun setListeners(
        onJobUpdate: ((JSONObject) -> Unit)?,
        onActiveCountChanged: ((Int) -> Unit)?
    ) {
        jobUpdateListener = onJobUpdate
        activeCountListener = onActiveCountChanged
        activeCountListener?.invoke(activeCounter.get())
    }

    private val allowedHosts = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "youtu.be",
        "www.youtu.be",
        "music.youtube.com",
        "youtube-nocookie.com",
        "www.youtube-nocookie.com"
    )
    private val validBitrates = setOf(64, 128, 192, 256, 320)
    private val ansiRegex = Regex("""\u001B\[[0-9;]*[A-Za-z]""")
    private val percentRegex = Regex("""\[download\]\s+(\d+(?:\.\d+)?)%""")
    private val genericPercentRegex = Regex("""(\d+(?:\.\d+)?)%""")
    private val speedRegex = Regex("""at\s+([0-9.]+\s*[KMG]?i?B/s)""")
    private val etaRegex = Regex("""ETA\s+([0-9:]+)""")
    private val fragRegex = Regex("""\(frag\s+(\d+)/(\d+)\)""")

    private val workRoot: File
        get() = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "work").apply { mkdirs() }

    init {
        try {
            workRoot.listFiles()?.forEach { it.deleteRecursively() }
        } catch (_: Exception) {
        }
    }

    /** Safe nullable string reader — fixes org.json returning literal "null" for JSON null! */
    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val v = optString(key, "").trim()
        return if (v.isEmpty() || v.equals("null", ignoreCase = true)) null else v
    }

    fun getActiveCount(): Int = activeCounter.get()

    fun getJobsArray(): JSONArray {
        val list = jobs.values.map { obj ->
            synchronized(obj) { JSONObject(obj.toString()) }
        }.sortedByDescending { it.optDouble("created_at", 0.0) }
        val arr = JSONArray()
        list.take(30).forEach { arr.put(it) }
        return arr
    }

    fun clearFinishedJobs() {
        val toRemove = jobs.entries
            .filter { it.value.optString("status") in setOf("done", "error", "cancelled") }
            .map { it.key }
        toRemove.forEach {
            jobs.remove(it)
            cancelledFlags.remove(it)
        }
    }

    fun getSettings(): JSONObject {
        return JSONObject().apply {
            put("intro_animation", prefs.getBoolean("intro_animation", true))
            put("intro_sound", prefs.getBoolean("intro_sound", true))
            put("auto_update_ytdlp", prefs.getBoolean("auto_update_ytdlp", true))
        }
    }

    fun saveSettings(jsonStr: String): JSONObject {
        val incoming = JSONObject(jsonStr)
        val editor = prefs.edit()
        if (incoming.has("intro_animation")) {
            editor.putBoolean("intro_animation", incoming.optBoolean("intro_animation", true))
        }
        if (incoming.has("intro_sound")) {
            editor.putBoolean("intro_sound", incoming.optBoolean("intro_sound", true))
        }
        if (incoming.has("auto_update_ytdlp")) {
            editor.putBoolean("auto_update_ytdlp", incoming.optBoolean("auto_update_ytdlp", true))
        }
        editor.apply()
        return getSettings()
    }

    fun shouldAutoUpdateYtDlp(): Boolean {
        if (!prefs.getBoolean("auto_update_ytdlp", true)) return false
        val lastCheck = prefs.getLong("last_ytdlp_update_ms", 0L)
        val twelveHoursMs = 12L * 60L * 60L * 1000L
        return (System.currentTimeMillis() - lastCheck) >= twelveHoursMs
    }

    fun getYtDlpVersion(): String {
        return try {
            YoutubeDL.getInstance().version(appContext) ?: "bundled"
        } catch (_: Exception) {
            "bundled"
        }
    }

    fun updateYtDlp(preferNightly: Boolean = true): JSONObject {
        val channels = if (preferNightly) {
            listOf(
                "NIGHTLY" to YoutubeDL.UpdateChannel.NIGHTLY,
                "STABLE" to YoutubeDL.UpdateChannel.STABLE
            )
        } else {
            listOf(
                "STABLE" to YoutubeDL.UpdateChannel.STABLE,
                "NIGHTLY" to YoutubeDL.UpdateChannel.NIGHTLY
            )
        }

        var lastErr = "Update failed"
        for ((channelName, channel) in channels) {
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(appContext, channel)
                prefs.edit().putLong("last_ytdlp_update_ms", System.currentTimeMillis()).apply()
                return JSONObject().apply {
                    put("ok", true)
                    put("channel", channelName)
                    put("status", status?.name ?: "DONE")
                    put("version", getYtDlpVersion())
                }
            } catch (e: Exception) {
                lastErr = stripAnsi(e.message ?: e.toString())
                Log.w(TAG, "yt-dlp update on $channelName failed: $lastErr")
            }
        }
        return JSONObject().apply {
            put("ok", false)
            put("error", lastErr)
            put("version", getYtDlpVersion())
        }
    }

    fun isYouTubeUrl(raw: String): Boolean {
        return try {
            val u = URI(raw.trim())
            val scheme = u.scheme?.lowercase() ?: return false
            val host = u.host?.lowercase() ?: return false
            (scheme == "http" || scheme == "https") && host in allowedHosts
        } catch (_: Exception) {
            false
        }
    }

    fun isPlaylistUrl(raw: String): Boolean {
        return try {
            val u = URI(raw.trim())
            val path = u.path?.lowercase() ?: ""
            val query = u.query ?: ""
            val hasList = query.split("&").any { it.startsWith("list=") }
            val hasV = query.split("&").any { it.startsWith("v=") }
            path.contains("/playlist") || (hasList && !hasV)
        } catch (_: Exception) {
            false
        }
    }

    fun extractFirstYouTubeUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val regex = Regex("""https?://[^\s<>"]+""")
        for (match in regex.findAll(text)) {
            val candidate = match.value.trimEnd('.', ',', ')', ']')
            if (isYouTubeUrl(candidate)) return candidate
        }
        return null
    }

    fun inspectUrl(rawUrl: String): JSONObject {
        val url = rawUrl.trim()
        if (!isYouTubeUrl(url)) {
            throw IllegalArgumentException("Only valid YouTube URLs are supported.")
        }

        val request = YoutubeDLRequest(url).apply {
            addOption("--dump-single-json")
            addOption("--no-warnings")
            addOption("--socket-timeout", "20")
            if (isPlaylistUrl(url)) {
                addOption("--flat-playlist")
                addOption("--ignore-errors")
                addOption("--playlist-end", "50")
            } else {
                addOption("--no-playlist")
            }
        }

        val response = YoutubeDL.getInstance().execute(request)
        val rawOut = response.out.trim()
        val jsonStart = rawOut.indexOf('{')
        if (jsonStart < 0) {
            val err = stripAnsi(response.err).ifBlank { "No metadata returned by yt-dlp." }
            throw RuntimeException(err)
        }
        val info = JSONObject(rawOut.substring(jsonStart))

        if (isPlaylistUrl(url) || info.optString("_type") == "playlist") {
            return buildPlaylistResult(info)
        }
        return buildVideoResult(info, url)
    }

    private fun buildPlaylistResult(info: JSONObject): JSONObject {
        val rawEntries = info.optJSONArray("entries") ?: JSONArray()
        val entries = JSONArray()
        for (i in 0 until rawEntries.length()) {
            val item = rawEntries.optJSONObject(i) ?: continue
            val vid = item.optCleanString("id") ?: ""
            var vurl = item.optCleanString("url") ?: ""
            if (vurl.isBlank() && vid.isNotBlank()) {
                vurl = "https://www.youtube.com/watch?v=$vid"
            } else if (vurl.isNotBlank() && !vurl.startsWith("http")) {
                vurl = "https://www.youtube.com/watch?v=$vurl"
            }
            if (vurl.isBlank()) continue
            entries.put(JSONObject().apply {
                put("id", vid)
                put("url", vurl)
                put("title", item.optCleanString("title") ?: "Untitled Video")
                put("duration_str", formatDuration(item.optLong("duration", 0L)))
            })
        }
        return JSONObject().apply {
            put("type", "playlist")
            put("title", info.optCleanString("title") ?: "YouTube Playlist")
            put("channel", info.optCleanString("uploader") ?: info.optCleanString("channel") ?: "Playlist")
            put("count", entries.length())
            put("entries", entries)
        }
    }

    private fun buildVideoResult(info: JSONObject, fallbackUrl: String): JSONObject {
        val formats = info.optJSONArray("formats") ?: JSONArray()

        var bestAudioRank = -1.0
        var bestAudioSize = 0L
        val buckets = LinkedHashMap<Pair<Int, Int>, MutableList<JSONObject>>()

        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val vcodec = f.optCleanString("vcodec") ?: "none"
            val acodec = f.optCleanString("acodec") ?: "none"
            val ext = f.optCleanString("ext") ?: ""
            val fsize = f.optLong("filesize", 0L).takeIf { it > 0L }
                ?: f.optLong("filesize_approx", 0L)

            if (vcodec == "none" && acodec != "none") {
                val abr = f.optDouble("abr", 0.0)
                val rank = (if (ext == "m4a") 10000.0 else 0.0) + abr
                if (rank > bestAudioRank) {
                    bestAudioRank = rank
                    bestAudioSize = fsize
                }
                continue
            }

            val height = f.optInt("height", 0)
            if (height <= 0 || vcodec == "none") continue
            val rawFps = f.optDouble("fps", 30.0).roundToInt()
            val fpsTier = if (rawFps >= 50) rawFps else 30
            buckets.getOrPut(Pair(height, fpsTier)) { mutableListOf() }.add(f)
        }

        val sortedKeys = buckets.keys.sortedWith(
            compareByDescending<Pair<Int, Int>> { it.first }.thenByDescending { it.second }
        )

        val resolutions = JSONArray()
        for (key in sortedKeys) {
            val (height, fpsTier) = key
            val candidates = buckets[key] ?: continue
            val best = candidates.maxWithOrNull(
                compareBy<JSONObject> { codecRank(it.optCleanString("vcodec") ?: "", it.optCleanString("ext") ?: "") }
                    .thenBy { it.optDouble("tbr", 0.0) }
            ) ?: continue

            val acodec = best.optCleanString("acodec") ?: "none"
            val hasAudio = acodec != "none"
            val vSize = best.optLong("filesize", 0L).takeIf { it > 0L }
                ?: best.optLong("filesize_approx", 0L)
            val estSize = if (vSize > 0L) {
                vSize + if (hasAudio) 0L else bestAudioSize
            } else {
                0L
            }

            resolutions.put(JSONObject().apply {
                put("format_id", best.optCleanString("format_id") ?: "best")
                put("height", height)
                put("fps", fpsTier)
                put("label", resolutionLabel(height, fpsTier))
                put("codec", shortCodec(best.optCleanString("vcodec") ?: ""))
                put("has_audio", hasAudio)
                if (estSize > 0L) put("est_size_bytes", estSize) else put("est_size_bytes", JSONObject.NULL)
            })
        }

        val bitrates = JSONArray().apply {
            listOf(320, 256, 192, 128, 64).forEach { put(it) }
        }

        return JSONObject().apply {
            put("type", "video")
            put("id", info.optCleanString("id") ?: "")
            put("url", info.optCleanString("webpage_url") ?: fallbackUrl)
            put("title", info.optCleanString("title") ?: "Untitled Video")
            put("channel", info.optCleanString("uploader") ?: info.optCleanString("channel") ?: "Unknown Channel")
            put("duration", info.optLong("duration", 0L))
            put("duration_str", formatDuration(info.optLong("duration", 0L)))
            put("view_count", info.optLong("view_count", 0L))
            put("thumbnail", info.optCleanString("thumbnail") ?: "")
            put("resolutions", resolutions)
            put("mp3_bitrates", bitrates)
        }
    }

    fun enqueueConversion(payloadJson: String): JSONObject {
        val req = JSONObject(payloadJson)
        val url = req.optCleanString("url") ?: ""
        if (!isYouTubeUrl(url)) {
            throw IllegalArgumentException("Only valid YouTube URLs are supported.")
        }
        val mode = (req.optCleanString("mode") ?: "mp4").lowercase()
        if (mode != "mp4" && mode != "mp3") {
            throw IllegalArgumentException("Only MP4 and MP3 formats are supported.")
        }
        val bitrate = req.optInt("bitrate", 320)
        if (mode == "mp3" && bitrate !in validBitrates) {
            throw IllegalArgumentException("Choose a valid MP3 bitrate (64–320 kbps).")
        }

        // Trim is strictly OPTIONAL: default = complete YouTube video/audio length!
        val trimEnabled = req.optBoolean("trim_enabled", false)
        val startTime = if (trimEnabled) req.optCleanString("start_time") else null
        val endTime = if (trimEnabled) req.optCleanString("end_time") else null
        val startSec = parseTimestamp(startTime)
        val endSec = parseTimestamp(endTime)
        if (startSec != null && endSec != null && endSec <= startSec) {
            throw IllegalArgumentException("End time must be greater than start time.")
        }

        val jobId = UUID.randomUUID().toString().replace("-", "").take(12)
        val title = req.optCleanString("title") ?: url
        val formatId = req.optCleanString("format_id") ?: "best"
        val jobObj = JSONObject().apply {
            put("job_id", jobId)
            put("url", url)
            put("mode", mode)
            put("title", title)
            put("status", "queued")
            put("stage", "Waiting in queue...")
            put("percent", 0.0)
            put("speed", "")
            put("eta", "")
            put("filename", "")
            put("filesize", 0L)
            put("error", "")
            put("created_at", System.currentTimeMillis() / 1000.0)
        }

        jobs[jobId] = jobObj
        cancelledFlags[jobId] = AtomicBoolean(false)
        emitUpdate(jobId)

        val count = activeCounter.incrementAndGet()
        activeCountListener?.invoke(count)
        DownloadForegroundService.startOrUpdate(
            appContext,
            title = title,
            stage = "Starting download...",
            percent = 0,
            activeCount = count
        )

        worker.execute {
            try {
                executeJob(
                    jobId = jobId,
                    url = url,
                    mode = mode,
                    formatId = formatId,
                    hasAudio = req.optBoolean("has_audio", false),
                    bitrate = bitrate,
                    embedThumbnail = req.optBoolean("embed_thumbnail", true),
                    forceH264 = req.optBoolean("force_h264", false),
                    startSec = startSec,
                    endSec = endSec,
                    fallbackTitle = title
                )
            } finally {
                val remaining = activeCounter.decrementAndGet().coerceAtLeast(0)
                activeCountListener?.invoke(remaining)
                if (remaining == 0) {
                    DownloadForegroundService.stop(appContext)
                }
            }
        }

        return JSONObject().put("job_id", jobId)
    }

    fun cancelJob(jobId: String): Boolean {
        val flag = cancelledFlags[jobId] ?: return false
        flag.set(true)
        try {
            YoutubeDL.getInstance().destroyProcessById(jobId)
        } catch (_: Exception) {
        }
        val current = jobs[jobId]
        if (current != null && current.optString("status") == "queued") {
            updateJob(jobId) {
                put("status", "cancelled")
                put("stage", "Cancelled")
                put("speed", "")
                put("eta", "")
            }
        }
        return true
    }

    fun cancelAll() {
        cancelledFlags.keys.forEach { cancelJob(it) }
    }

    private fun executeJob(
        jobId: String,
        url: String,
        mode: String,
        formatId: String,
        hasAudio: Boolean,
        bitrate: Int,
        embedThumbnail: Boolean,
        forceH264: Boolean,
        startSec: Double?,
        endSec: Double?,
        fallbackTitle: String
    ) {
        val cancelFlag = cancelledFlags[jobId] ?: AtomicBoolean(false)
        if (cancelFlag.get()) {
            updateJob(jobId) {
                put("status", "cancelled")
                put("stage", "Cancelled")
            }
            return
        }

        val jobTempDir = File(workRoot, jobId).apply { mkdirs() }
        val expectsTwoStreams = (mode == "mp4" && !hasAudio)
        val streamIndex = AtomicInteger(0)
        val lastUiPushMs = AtomicLong(0L)
        val maxObservedPct = AtomicInteger(0)

        fun buildRequest(allowThumbEmbed: Boolean): YoutubeDLRequest {
            return YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-mtime")
                addOption("--restrict-filenames")
                // CRITICAL: --newline + --progress ensure real-time line-by-line progress (fixes 1% -> 98% jump!)
                addOption("--newline")
                addOption("--progress")
                addOption("--retries", "3")
                addOption("--fragment-retries", "3")
                addOption("--socket-timeout", "25")
                addOption("-o", File(jobTempDir, "%(title).95B.%(ext)s").absolutePath)

                if (startSec != null || endSec != null) {
                    val sStr = startSec?.let { formatSectionTime(it) } ?: "0"
                    val eStr = endSec?.let { formatSectionTime(it) } ?: "inf"
                    addOption("--download-sections", "*$sStr-$eStr")
                    addOption("--force-keyframes-at-cuts")
                }

                if (mode == "mp4") {
                    val fmt = if (formatId != "best") {
                        if (hasAudio) formatId else "$formatId+bestaudio[ext=m4a]/$formatId+bestaudio"
                    } else {
                        "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best"
                    }
                    addOption("-f", fmt)
                    addOption("--merge-output-format", "mp4")
                    if (forceH264) {
                        addOption("--recode-video", "mp4")
                        addOption(
                            "--postprocessor-args",
                            "VideoConvertor:-c:v libx264 -preset fast -crf 20 -c:a aac -b:a 192k -movflags +faststart"
                        )
                    }
                } else {
                    addOption("-f", "bestaudio/best")
                    addOption("-x")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "${bitrate}K")
                    addOption("--add-metadata")
                    if (allowThumbEmbed) {
                        addOption("--embed-thumbnail")
                    }
                }
            }
        }

        val callback: (Float, Long, String) -> Unit = { progress, etaInSeconds, line ->
            if (!cancelFlag.get()) {
                val cleanLine = stripAnsi(line)

                // Track when yt-dlp moves from video stream -> audio stream
                if (cleanLine.startsWith("[download] Destination:")) {
                    streamIndex.incrementAndGet()
                }

                val isPostProc = cleanLine.startsWith("[ExtractAudio]") ||
                    cleanLine.startsWith("[Merger]") ||
                    cleanLine.startsWith("[EmbedThumbnail]") ||
                    cleanLine.startsWith("[VideoConvertor]") ||
                    cleanLine.startsWith("[Metadata]") ||
                    cleanLine.startsWith("[Fixup")

                val now = System.currentTimeMillis()
                if (isPostProc) {
                    val ppStage = when {
                        cleanLine.startsWith("[Merger]") -> "Merging video & audio..."
                        cleanLine.startsWith("[ExtractAudio]") -> "Converting audio to MP3..."
                        cleanLine.startsWith("[EmbedThumbnail]") -> "Embedding cover art..."
                        cleanLine.startsWith("[VideoConvertor]") -> "Re-encoding H.264/AAC..."
                        else -> "Finalizing file..."
                    }
                    updateJob(jobId) {
                        put("status", "converting")
                        put("stage", ppStage)
                        put("percent", 96.0)
                        put("speed", "")
                        put("eta", "")
                    }
                    DownloadForegroundService.startOrUpdate(
                        appContext, fallbackTitle, ppStage, 96, activeCounter.get()
                    )
                } else {
                    // Parse raw percentage from callback OR directly from yt-dlp output line
                    var rawPct: Double? = when {
                        progress >= 0f -> progress.toDouble()
                        else -> {
                            percentRegex.find(cleanLine)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                                ?: genericPercentRegex.find(cleanLine)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                                ?: fragRegex.find(cleanLine)?.let { m ->
                                    val cur = m.groupValues[1].toDoubleOrNull()
                                    val tot = m.groupValues[2].toDoubleOrNull()
                                    if (cur != null && tot != null && tot > 0.0) (cur / tot) * 100.0 else null
                                }
                        }
                    }

                    if (rawPct != null) {
                        rawPct = rawPct.coerceIn(0.0, 100.0)
                        // Map dual-stream MP4 cleanly: stream 1 (video) = 0..78%, stream 2 (audio) = 78..94%
                        val mappedPct = if (expectsTwoStreams) {
                            val idx = streamIndex.get().coerceAtLeast(1)
                            if (idx <= 1) rawPct * 0.78 else 78.0 + (rawPct * 0.16)
                        } else {
                            rawPct * 0.94
                        }
                        val rounded = ((mappedPct * 10.0).roundToInt() / 10.0).coerceIn(1.0, 95.0)
                        val stageLabel = if (expectsTwoStreams) {
                            if (streamIndex.get() <= 1) "Downloading video..." else "Downloading audio..."
                        } else {
                            if (mode == "mp3") "Downloading audio..." else "Downloading video..."
                        }

                        val speed = speedRegex.find(cleanLine)?.groupValues?.getOrNull(1) ?: ""
                        val etaStr = when {
                            etaInSeconds > 0 -> formatDuration(etaInSeconds)
                            else -> etaRegex.find(cleanLine)?.groupValues?.getOrNull(1) ?: ""
                        }

                        val intPct = rounded.roundToInt()
                        val shouldEmit = (now - lastUiPushMs.get() >= 180L) || (intPct != maxObservedPct.get())
                        if (shouldEmit) {
                            lastUiPushMs.set(now)
                            maxObservedPct.set(intPct)
                            updateJob(jobId) {
                                put("status", "downloading")
                                put("stage", stageLabel)
                                put("percent", rounded)
                                if (speed.isNotBlank()) put("speed", speed)
                                if (etaStr.isNotBlank()) put("eta", etaStr)
                            }
                            if (now - lastNotifUpdateMs.get() >= 700L) {
                                lastNotifUpdateMs.set(now)
                                val notifText = buildString {
                                    append("$stageLabel $intPct%")
                                    if (speed.isNotBlank()) append(" · $speed")
                                }
                                DownloadForegroundService.startOrUpdate(
                                    appContext, fallbackTitle, notifText, intPct, activeCounter.get()
                                )
                            }
                        }
                    }
                }
            }
        }

        try {
            updateJob(jobId) {
                put("status", "downloading")
                put("stage", "Connecting to YouTube...")
                put("percent", 1.0)
            }

            try {
                YoutubeDL.getInstance().execute(buildRequest(embedThumbnail), jobId, callback)
            } catch (firstErr: Exception) {
                if (cancelFlag.get()) throw firstErr
                if (mode == "mp3" && embedThumbnail) {
                    Log.w(TAG, "MP3 embed-thumbnail failed, retrying without cover art: ${firstErr.message}")
                    jobTempDir.listFiles()?.forEach { it.delete() }
                    streamIndex.set(0)
                    updateJob(jobId) {
                        put("stage", "Retrying MP3 without thumbnail...")
                    }
                    YoutubeDL.getInstance().execute(buildRequest(false), jobId, callback)
                } else {
                    throw firstErr
                }
            }

            if (cancelFlag.get()) {
                updateJob(jobId) {
                    put("status", "cancelled")
                    put("stage", "Cancelled by user")
                    put("speed", "")
                    put("eta", "")
                }
                jobTempDir.deleteRecursively()
                return
            }

            val ext = ".$mode"
            val outputFile = jobTempDir.listFiles()
                ?.firstOrNull { it.isFile && it.name.endsWith(ext, ignoreCase = true) }
                ?: throw RuntimeException("Expected ${mode.uppercase()} output file was not created.")

            updateJob(jobId) {
                put("status", "converting")
                put("stage", "Saving to YTConverter...")
                put("percent", 99.0)
            }

            val mimeType = if (mode == "mp4") "video/mp4" else "audio/mpeg"
            val prettyStem = sanitizeFilename(fallbackTitle.ifBlank { outputFile.nameWithoutExtension })
            val desiredName = "$prettyStem$ext"
            val published = publishToDownloads(outputFile, desiredName, mimeType)

            val fileSize = outputFile.length()
            jobTempDir.deleteRecursively()

            val finishedAt = System.currentTimeMillis() / 1000.0
            updateJob(jobId) {
                put("status", "done")
                put("stage", "Saved to YTConverter")
                put("percent", 100.0)
                put("speed", "")
                put("eta", "")
                put("filename", published.displayName)
                put("filesize", fileSize)
                put("uri", published.uriString)
                put("file_path", published.filePath ?: "")
                put("mime_type", mimeType)
                put("finished_at", finishedAt)
            }

            jobs[jobId]?.let { appendHistory(it) }
            DownloadForegroundService.showCompletedNotification(appContext, published.displayName, true)
        } catch (e: Exception) {
            jobTempDir.deleteRecursively()
            if (cancelFlag.get()) {
                updateJob(jobId) {
                    put("status", "cancelled")
                    put("stage", "Cancelled by user")
                    put("speed", "")
                    put("eta", "")
                }
            } else {
                val errMsg = stripAnsi(e.message ?: e.toString()).take(280)
                Log.e(TAG, "Job $jobId failed: $errMsg", e)
                updateJob(jobId) {
                    put("status", "error")
                    put("stage", "Failed")
                    put("error", errMsg)
                    put("speed", "")
                    put("eta", "")
                }
                DownloadForegroundService.showCompletedNotification(appContext, fallbackTitle, false)
            }
        }
    }

    private data class PublishedFile(
        val displayName: String,
        val uriString: String,
        val filePath: String?
    )

    private fun publishToDownloads(source: File, desiredName: String, mimeType: String): PublishedFile {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, desiredName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/YTConverter")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
                ?: throw RuntimeException("Could not create file in Downloads/YTConverter.")

            try {
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { input ->
                        input.copyTo(out)
                    }
                } ?: throw RuntimeException("Could not open MediaStore output stream.")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)

                var actualName = desiredName
                resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val n = c.getString(0)
                        if (!n.isNullOrBlank()) actualName = n
                    }
                }
                PublishedFile(actualName, uri.toString(), null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "YTConverter"
            ).apply { mkdirs() }
            val dest = uniqueLegacyDest(downloadsDir, desiredName)
            source.copyTo(dest, overwrite = true)
            MediaScannerConnection.scanFile(appContext, arrayOf(dest.absolutePath), arrayOf(mimeType), null)
            PublishedFile(dest.name, Uri.fromFile(dest).toString(), dest.absolutePath)
        }
    }

    private fun uniqueLegacyDest(dir: File, filename: String): File {
        val candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val stem = if (dot > 0) filename.substring(0, dot) else filename
        val ext = if (dot > 0) filename.substring(dot) else ""
        var idx = 2
        while (true) {
            val next = File(dir, "$stem ($idx)$ext")
            if (!next.exists()) return next
            idx++
        }
    }

    // ------------------------------------------------------------------
    // Persistent History Helpers
    // ------------------------------------------------------------------
    @Synchronized
    fun getHistoryArray(): JSONArray {
        val raw = prefs.getString("history_json", "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        val valid = JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (isEntryAccessible(obj)) {
                valid.put(obj)
            }
        }
        if (valid.length() != arr.length()) {
            prefs.edit().putString("history_json", valid.toString()).apply()
        }
        return valid
    }

    @Synchronized
    private fun appendHistory(job: JSONObject) {
        val existing = getHistoryArray()
        val entry = JSONObject().apply {
            put("job_id", job.optString("job_id"))
            put("mode", job.optString("mode"))
            put("title", job.optString("title"))
            put("filename", job.optString("filename"))
            put("filesize", job.optLong("filesize", 0L))
            put("uri", job.optString("uri"))
            put("file_path", job.optString("file_path"))
            put("mime_type", job.optString("mime_type"))
            put("finished_at", job.optDouble("finished_at", System.currentTimeMillis() / 1000.0))
        }
        val next = JSONArray()
        next.put(entry)
        for (i in 0 until min(existing.length(), 59)) {
            val item = existing.optJSONObject(i) ?: continue
            if (item.optString("job_id") != entry.optString("job_id")) {
                next.put(item)
            }
        }
        prefs.edit().putString("history_json", next.toString()).apply()
    }

    @Synchronized
    fun findHistoryEntry(jobId: String): JSONObject? {
        val active = jobs[jobId]
        if (active != null && (active.optCleanString("uri") != null || active.optCleanString("file_path") != null)) {
            return active
        }
        val arr = getHistoryArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("job_id") == jobId) return obj
        }
        return null
    }

    @Synchronized
    fun deleteHistoryEntry(jobId: String): Boolean {
        val arr = getHistoryArray()
        val next = JSONArray()
        var target: JSONObject? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("job_id") == jobId) {
                target = obj
            } else {
                next.put(obj)
            }
        }
        prefs.edit().putString("history_json", next.toString()).apply()
        jobs.remove(jobId)

        if (target != null) {
            val uriStr = target.optCleanString("uri") ?: ""
            val filePath = target.optCleanString("file_path") ?: ""
            try {
                if (uriStr.startsWith("content://")) {
                    appContext.contentResolver.delete(Uri.parse(uriStr), null, null)
                } else if (filePath.isNotBlank()) {
                    File(filePath).delete()
                }
            } catch (_: Exception) {
            }
        }
        return true
    }

    private fun isEntryAccessible(obj: JSONObject): Boolean {
        val uriStr = obj.optCleanString("uri") ?: ""
        val filePath = obj.optCleanString("file_path") ?: ""
        return try {
            when {
                uriStr.startsWith("content://") -> {
                    appContext.contentResolver.query(Uri.parse(uriStr), arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use {
                        it.moveToFirst()
                    } ?: false
                }
                filePath.isNotBlank() -> File(filePath).exists()
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    // Formatting & Parsing Helpers
    // ------------------------------------------------------------------
    private fun updateJob(jobId: String, block: JSONObject.() -> Unit) {
        val obj = jobs[jobId] ?: return
        synchronized(obj) {
            obj.block()
        }
        emitUpdate(jobId)
    }

    private fun emitUpdate(jobId: String) {
        val obj = jobs[jobId] ?: return
        val snapshot = synchronized(obj) { JSONObject(obj.toString()) }
        jobUpdateListener?.invoke(snapshot)
    }

    private fun stripAnsi(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return ansiRegex.replace(text, "").trim()
    }

    private fun sanitizeFilename(name: String): String {
        val cleaned = name.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '.')
            .take(96)
            .trimEnd(' ', '.')
        return cleaned.ifBlank { "YTConverter_Download" }
    }

    /** Accepts seconds ("90"), MM:SS ("01:30"), HH:MM:SS ("1:02:03"), or dot-separated ("01.30" / "00.01.30") */
    private fun parseTimestamp(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val normalized = raw.trim().replace(" ", "")
        if (normalized.isEmpty() || normalized.equals("null", ignoreCase = true)) return null

        // Allow both colons and dots (e.g. 01.30 or 00.01.30 or 01:30)
        if (Regex("""^\d+$""").matches(normalized)) {
            return normalized.toDouble()
        }
        val parts = if (normalized.contains(":")) {
            normalized.split(":")
        } else if (normalized.contains(".")) {
            normalized.split(".")
        } else {
            throw IllegalArgumentException("Use MM:SS or HH:MM:SS (e.g. 01:30).")
        }

        if (parts.size !in 2..3) {
            throw IllegalArgumentException("Use MM:SS or HH:MM:SS (e.g. 01:30).")
        }
        val nums = parts.map {
            it.toDoubleOrNull() ?: throw IllegalArgumentException("Trim timestamps must be numbers (e.g. 01:30).")
        }
        if (nums.any { it < 0.0 }) throw IllegalArgumentException("Trim timestamps cannot be negative.")
        return if (nums.size == 2) nums[0] * 60.0 + nums[1] else nums[0] * 3600.0 + nums[1] * 60.0 + nums[2]
    }

    private fun formatSectionTime(sec: Double): String {
        val total = sec.toLong().coerceAtLeast(0L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return String.format("%02d:%02d:%02d", h, m, s)
    }

    private fun formatDuration(seconds: Long): String {
        if (seconds <= 0L) return "0:00"
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    private fun resolutionLabel(height: Int, fps: Int): String {
        val tag = when (height) {
            4320 -> "8K"
            2160 -> "4K"
            1440 -> "2K"
            1080 -> "FHD"
            720 -> "HD"
            else -> null
        }
        val sb = StringBuilder("${height}p")
        if (tag != null) sb.append(" ($tag)")
        if (fps >= 50) sb.append(" ${fps}fps")
        return sb.toString()
    }

    private fun codecRank(vcodec: String, ext: String): Int {
        val vc = vcodec.lowercase()
        return when {
            vc.startsWith("avc1") && ext == "mp4" -> 4
            vc.startsWith("avc1") -> 3
            vc.startsWith("av01") -> 2
            vc.startsWith("vp9") || vc.startsWith("vp09") -> 1
            else -> 0
        }
    }

    private fun shortCodec(vcodec: String): String {
        val vc = vcodec.lowercase()
        return when {
            vc.startsWith("avc1") -> "H.264"
            vc.startsWith("av01") -> "AV1"
            vc.startsWith("vp9") || vc.startsWith("vp09") -> "VP9"
            else -> vc.substringBefore(".").uppercase().ifBlank { "VIDEO" }
        }
    }

    companion object {
        private const val TAG = "ConversionEngine"
    }
}
