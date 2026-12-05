@file:OptIn(UnstableApi::class)

package com.zone.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

class Sub(val url: String, val lang: String?, val label: String?)

/** إعداد تشغيل واحد. شكل الـJSON موثّق في README. */
class LoadConfig(
    val url: String,
    val type: String,
    val net: NetConfig,
    val drmType: String,
    val drmKey: String,
    val licenseUrl: String,
    val licenseHeaders: Map<String, String>,
    val subs: List<Sub>,
    val startMs: Long,
    val maxRetries: Int,
    val maxHeight: Int,
    val minBuf: Int,
    val maxBuf: Int,
    val playBuf: Int,
    val rebuf: Int
) {
    companion object {
        fun parse(j: JSONObject): LoadConfig {
            val url = j.optString("url").trim()
            require(url.startsWith("http://") || url.startsWith("https://")) { "الرابط لازم يبدأ بـ http:// أو https://" }
            val op = j.optJSONObject("options") ?: JSONObject()
            val drm = j.optJSONObject("drm") ?: JSONObject()
            val lh = LinkedHashMap<String, String>()
            drm.optJSONObject("licenseHeaders")?.let { o -> o.keys().forEach { k -> lh[k] = o.optString(k) } }
            val subs = ArrayList<Sub>()
            j.optJSONArray("subtitles")?.let { a ->
                for (i in 0 until a.length()) {
                    val s = a.optJSONObject(i) ?: continue
                    val u = s.optString("url")
                    if (u.isNotEmpty()) subs.add(Sub(u, s.optString("lang").ifEmpty { null }, s.optString("label").ifEmpty { null }))
                }
            }
            val minBuf = op.optInt("minBufferMs", 15000).coerceAtLeast(1000)
            return LoadConfig(
                url = url,
                type = j.optString("type", "auto").lowercase().ifEmpty { "auto" },
                net = NetKit.parseNet(j),
                drmType = drm.optString("type", "none").lowercase().ifEmpty { "none" },
                drmKey = drm.optString("key"),
                licenseUrl = drm.optString("licenseUrl"),
                licenseHeaders = lh,
                subs = subs,
                startMs = j.optLong("startMs", 0),
                maxRetries = op.optInt("maxRetries", 3).coerceIn(0, 20),
                maxHeight = op.optInt("maxHeight", 0),
                minBuf = minBuf,
                maxBuf = op.optInt("maxBufferMs", 50000).coerceAtLeast(minBuf),
                playBuf = op.optInt("bufferForPlaybackMs", 1500).coerceIn(250, minBuf),
                rebuf = op.optInt("rebufferMs", 3000).coerceIn(250, minBuf)
            )
        }
    }
}

class PlayerEngine(
    private val ctx: Context,
    private val view: PlayerView,
    private val emitFn: (JSONObject) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var bandwidth: DefaultBandwidthMeter? = null
    private var bufKey = ""
    private var cur: LoadConfig? = null
    private var client: OkHttpClient? = null
    private var attempts = ArrayDeque<String>()
    private var loadId = 0
    private var retry = 0
    private var vw = 0
    private var vh = 0
    private var dropped = 0L
    private var lastVolume = 1f
    private val logs = ArrayDeque<String>()

    @Volatile var lastState: String = "{\"t\":\"state\",\"state\":\"idle\"}"
    @Volatile var lastTime: String = "{}"
    @Volatile var lastTracks: String = "{\"video\":[],\"audio\":[],\"text\":[]}"

    // ---------- سجل ----------
    fun log(msg: String) {
        val line = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + msg
        synchronized(logs) {
            logs.addLast(line)
            while (logs.size > 400) logs.removeFirst()
        }
        emit(JSONObject().put("t", "log").put("line", line))
    }

    fun logsJson(): String = synchronized(logs) { JSONArray(logs.toList()).toString() }
    fun clearLogs() = synchronized(logs) { logs.clear() }

    fun emit(o: JSONObject) {
        when (o.optString("t")) {
            "state" -> lastState = o.toString()
            "time" -> lastTime = o.toString()
            "tracks" -> lastTracks = o.toString()
        }
        emitFn(o)
    }

    private fun setState(s: String) {
        emit(JSONObject().put("t", "state").put("state", s).put("playing", player?.isPlaying ?: false).put("kind", attempts.firstOrNull() ?: ""))
    }

    fun fail(msg: String) {
        log("✗ $msg")
        emit(JSONObject().put("t", "error").put("code", 0).put("name", "CONFIG").put("msg", msg))
        setState("error")
    }

    // ---------- المشغّل ----------
    private fun ensurePlayer(c: LoadConfig) {
        val key = "${c.minBuf}/${c.maxBuf}/${c.playBuf}/${c.rebuf}"
        if (player != null && key == bufKey) return
        release()
        bufKey = key
        val lc = DefaultLoadControl.Builder()
            .setBufferDurationsMs(c.minBuf, c.maxBuf, c.playBuf, c.rebuf)
            .build()
        val bm = DefaultBandwidthMeter.Builder(ctx).build()
        bandwidth = bm
        val rf = DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)
        val p = ExoPlayer.Builder(ctx, rf)
            .setLoadControl(lc)
            .setBandwidthMeter(bm)
            .setTrackSelector(DefaultTrackSelector(ctx))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        p.addListener(listener)
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                dropped += droppedFrames
            }
        })
        view.player = p
        player = p
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    fun release() {
        handler.removeCallbacks(tick)
        player?.removeListener(listener)
        player?.release()
        player = null
        view.player = null
    }

    // ---------- التحميل ----------
    fun load(c: LoadConfig) {
        loadId++
        val id = loadId
        cur = c
        retry = 0
        dropped = 0
        ensurePlayer(c)
        player?.stop()
        attempts = ArrayDeque()
        setState("loading")
        log("تحميل: ${NetKit.short(c.url)}")
        val cl = NetKit.client(c.net) { log(it) }
        client = cl
        Thread {
            val kinds = ArrayList<String>()
            var blocked = -1
            if (c.type != "auto") {
                kinds.add(c.type)
            } else {
                var first = guessByExt(c.url)
                if (first == null) {
                    val pr = NetKit.probe(cl, c.url, 1024)
                    val kind = pr.optString("kind", "?")
                    log("كشف النوع من المحتوى: $kind (HTTP ${pr.optInt("status", -1)})")
                    if (pr.has("error")) log("الفحص الأولي: " + pr.optString("error"))
                    if (pr.optInt("status", 0) >= 400) blocked = pr.optInt("status")
                    first = when (kind) {
                        "hls", "dash", "ts", "mp4", "ss" -> kind
                        "xml" -> "dash"
                        else -> null
                    }
                }
                if (first != null) kinds.add(first)
                for (k in listOf("hls", "dash", "ts", "mp4")) if (k !in kinds) kinds.add(k)
            }
            handler.post {
                if (id != loadId) return@post
                if (blocked >= 400) {
                    emit(
                        JSONObject().put("t", "error").put("code", 2004).put("name", "ERROR_CODE_IO_BAD_HTTP_STATUS")
                            .put("status", blocked).put("url", c.url).put("msg", "المصدر رد بـ HTTP $blocked")
                    )
                    setState("error")
                } else {
                    attempts = ArrayDeque(kinds)
                    startAttempt(id)
                }
            }
        }.start()
    }

    fun guessByExt(url: String): String? {
        val path = url.substringBefore('#').substringBefore('?').lowercase()
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> "hls"
            path.endsWith(".mpd") -> "dash"
            path.endsWith(".ism") || path.contains(".ism/") -> "ss"
            path.endsWith(".ts") -> "ts"
            Regex(".*\\.(mp4|m4v|mov|mkv|webm|avi|flv)$").matches(path) -> "mp4"
            !path.contains("/movie/") && !path.contains("/series/") &&
                Regex("^https?://[^/]+/(live/)?[^/]+/[^/]+/\\d+$").matches(path) -> "ts"
            else -> null
        }
    }

    private fun startAttempt(id: Int) {
        if (id != loadId) return
        val c = cur ?: return
        val p = player ?: return
        val cl = client ?: return
        val kind = attempts.firstOrNull() ?: return
        log("المحاولة بنوع: $kind")

        val mime: String? = when (kind) {
            "hls" -> MimeTypes.APPLICATION_M3U8
            "dash" -> MimeTypes.APPLICATION_MPD
            "ss" -> MimeTypes.APPLICATION_SS
            "ts" -> MimeTypes.VIDEO_MP2T
            else -> null
        }
        val ib = MediaItem.Builder().setUri(Uri.parse(c.url))
        if (mime != null) ib.setMimeType(mime)
        if (c.subs.isNotEmpty()) {
            ib.setSubtitleConfigurations(c.subs.map { s ->
                val low = s.url.substringBefore('?').lowercase()
                val m = when {
                    low.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
                    low.endsWith(".ttml") || low.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
                    else -> MimeTypes.TEXT_VTT
                }
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url)).setMimeType(m).setLanguage(s.lang).setLabel(s.label).build()
            })
        }

        val okf = OkHttpDataSource.Factory(cl).setUserAgent(c.net.headers["User-Agent"] ?: NetKit.DEFAULT_UA)
        val msf = DefaultMediaSourceFactory(DefaultDataSource.Factory(ctx, okf), DefaultExtractorsFactory())
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(c.maxRetries + 1))

        // DRM
        when (c.drmType) {
            "clearkey" -> {
                val json = Drm.clearKeyJson(c.drmKey)
                if (json != null) {
                    val mgr = DefaultDrmSessionManager.Builder()
                        .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                        .setMultiSession(true)
                        .build(LocalMediaDrmCallback(json.toByteArray()))
                    msf.setDrmSessionManagerProvider(DrmSessionManagerProvider { mgr })
                    log("DRM: ClearKey (مفاتيح محلية)")
                } else if (c.licenseUrl.isNotEmpty()) {
                    ib.setDrmConfiguration(
                        MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).setLicenseUri(c.licenseUrl)
                            .setLicenseRequestHeaders(c.licenseHeaders).setMultiSession(true).build()
                    )
                    msf.setDrmSessionManagerProvider(DefaultDrmSessionManagerProvider().apply { setDrmHttpDataSourceFactory(okf) })
                } else log("DRM: ClearKey بدون مفتاح صالح (الصيغة kid:key بالهكس)")
            }
            "widevine", "playready" -> {
                val uuid = if (c.drmType == "playready") C.PLAYREADY_UUID else C.WIDEVINE_UUID
                if (c.licenseUrl.isEmpty()) log("DRM: لازم رابط الترخيص")
                ib.setDrmConfiguration(
                    MediaItem.DrmConfiguration.Builder(uuid).setLicenseUri(c.licenseUrl)
                        .setLicenseRequestHeaders(c.licenseHeaders).setMultiSession(true).build()
                )
                msf.setDrmSessionManagerProvider(DefaultDrmSessionManagerProvider().apply { setDrmHttpDataSourceFactory(okf) })
                log("DRM: ${c.drmType}")
            }
        }

        val src = msf.createMediaSource(ib.build())
        // إعادة ضبط اختيارات المسارات السابقة
        var tp = p.trackSelectionParameters.buildUpon().clearOverrides()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        tp = tp.setMaxVideoSize(Int.MAX_VALUE, if (c.maxHeight > 0) c.maxHeight else Int.MAX_VALUE)
        p.trackSelectionParameters = tp.build()

        if (c.startMs > 0) p.setMediaSource(src, c.startMs) else p.setMediaSource(src)
        p.prepare()
        p.playWhenReady = true
    }

    // ---------- أحداث المشغّل ----------
    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> setState("buffering")
                Player.STATE_READY -> { retry = 0; setState("ready") }
                Player.STATE_ENDED -> setState("ended")
                else -> {}
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) { setState(if (isPlaying) "ready" else (player?.let { stateName(it) } ?: "idle")) }
        override fun onPlayerError(error: PlaybackException) { handleError(error) }
        override fun onTracksChanged(tracks: Tracks) { emit(tracksJson()) }
        override fun onVideoSizeChanged(videoSize: VideoSize) { vw = videoSize.width; vh = videoSize.height }
    }

    private fun stateName(p: ExoPlayer): String = when (p.playbackState) {
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        Player.STATE_ENDED -> "ended"
        else -> "idle"
    }

    private fun describe(e: PlaybackException): JSONObject {
        val o = JSONObject().put("code", e.errorCode).put("name", e.errorCodeName).put("msg", e.message ?: "")
        val chain = JSONArray()
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 8) {
            chain.put(t.javaClass.simpleName + ": " + (t.message ?: ""))
            if (t is HttpDataSource.InvalidResponseCodeException) {
                o.put("status", t.responseCode)
                o.put("url", t.dataSpec.uri.toString())
            } else if (t is HttpDataSource.HttpDataSourceException && !o.has("url")) {
                o.put("url", t.dataSpec.uri.toString())
            }
            t = t.cause
            depth++
        }
        o.put("chain", chain)
        return o
    }

    private fun handleError(e: PlaybackException) {
        val p = player ?: return
        val c = cur ?: return
        val d = describe(e)
        log("خطأ ${e.errorCodeName} (${e.errorCode})" + (if (d.has("status")) " HTTP ${d.optInt("status")}" else ""))
        if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            p.seekToDefaultPosition(); p.prepare(); return
        }
        if (e.errorCode in 3001..3004 && attempts.size > 1) {
            attempts.removeFirst()
            log("الصيغة غير مفهومة، نجرّب نوع بديل")
            startAttempt(loadId)
            return
        }
        val io = e.errorCode in 2000..2999
        val st = d.optInt("status", 0)
        val permanentHttp = st in 400..499 && st != 408 && st != 429
        if (io && !permanentHttp && retry < c.maxRetries) {
            retry++
            val id = loadId
            log("إعادة المحاولة $retry/${c.maxRetries}")
            setState("retrying")
            handler.postDelayed({ if (id == loadId) player?.prepare() }, (900L * retry).coerceAtMost(5000L))
            return
        }
        emit(d.put("t", "error"))
        setState("error")
    }

    // ---------- مؤقّت الحالة ----------
    private val tick = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && p.playbackState != Player.STATE_IDLE) {
                val dur = p.duration
                val f = p.videoFormat
                emit(
                    JSONObject().put("t", "time")
                        .put("pos", p.currentPosition)
                        .put("dur", if (dur == C.TIME_UNSET) 0L else dur)
                        .put("buf", p.bufferedPosition)
                        .put("live", p.isCurrentMediaItemLive)
                        .put("playing", p.isPlaying)
                        .put("bw", bandwidth?.bitrateEstimate ?: 0L)
                        .put("vbr", f?.bitrate ?: 0)
                        .put("w", vw).put("h", vh)
                        .put("dropped", dropped)
                )
            }
            handler.postDelayed(this, 500)
        }
    }

    // ---------- المسارات ----------
    fun tracksJson(): JSONObject {
        val v = JSONArray(); val a = JSONArray(); val s = JSONArray()
        val groups = player?.currentTracks?.groups ?: emptyList<Tracks.Group>()
        groups.forEachIndexed { gi, g ->
            val arr = when (g.type) {
                C.TRACK_TYPE_VIDEO -> v
                C.TRACK_TYPE_AUDIO -> a
                C.TRACK_TYPE_TEXT -> s
                else -> null
            } ?: return@forEachIndexed
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                val label = when (g.type) {
                    C.TRACK_TYPE_VIDEO -> (if (f.height > 0) "${f.height}p" else "فيديو ${i + 1}") + (if (f.bitrate > 0) " · ${f.bitrate / 1000}k" else "")
                    C.TRACK_TYPE_AUDIO -> (f.label ?: f.language ?: "صوت ${i + 1}") + (if (f.channelCount > 0) " · ${f.channelCount}ch" else "")
                    else -> f.label ?: f.language ?: "ترجمة ${i + 1}"
                }
                arr.put(
                    JSONObject().put("id", "$gi:$i").put("sel", g.isTrackSelected(i)).put("ok", g.isTrackSupported(i))
                        .put("label", label).put("w", f.width).put("h", f.height).put("br", f.bitrate).put("lang", f.language ?: "")
                )
            }
        }
        return JSONObject().put("t", "tracks").put("video", v).put("audio", a).put("text", s)
    }

    fun select(kind: String, id: String) {
        val p = player ?: return
        val type = when (kind) { "video" -> C.TRACK_TYPE_VIDEO; "audio" -> C.TRACK_TYPE_AUDIO; else -> C.TRACK_TYPE_TEXT }
        val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
        when (id) {
            "auto" -> b.setTrackTypeDisabled(type, false)
            "off" -> b.setTrackTypeDisabled(type, true)
            else -> {
                val parts = id.split(":")
                val g = p.currentTracks.groups.getOrNull(parts.getOrNull(0)?.toIntOrNull() ?: return) ?: return
                val ti = parts.getOrNull(1)?.toIntOrNull() ?: return
                b.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, listOf(ti)))
            }
        }
        p.trackSelectionParameters = b.build()
    }

    fun setMaxHeight(h: Int) {
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(Int.MAX_VALUE, if (h > 0) h else Int.MAX_VALUE).build()
    }

    // ---------- تحكم ----------
    fun play() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_ENDED) p.seekToDefaultPosition()
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
    }
    fun pause() { player?.pause() }
    fun toggle() { if (player?.isPlaying == true) pause() else play() }
    fun stop() {
        loadId++
        player?.stop()
        player?.clearMediaItems()
        setState("idle")
    }
    fun seekTo(ms: Long) { player?.seekTo(ms.coerceAtLeast(0)) }
    fun seekBy(ms: Long) { player?.let { it.seekTo((it.currentPosition + ms).coerceAtLeast(0)) } }
    fun goLive() { player?.seekToDefaultPosition() }
    fun setSpeed(s: Float) { player?.setPlaybackSpeed(s.coerceIn(0.25f, 4f)) }
    fun setVolume(v: Float) { lastVolume = v.coerceIn(0f, 1f); player?.volume = lastVolume }
    fun setMuted(m: Boolean) { player?.volume = if (m) 0f else lastVolume }
    fun setResize(mode: String) {
        view.resizeMode = when (mode) {
            "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }
    fun pauseForBackground() { player?.pause() }
}
