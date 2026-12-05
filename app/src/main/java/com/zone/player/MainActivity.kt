package com.zone.player

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import org.json.JSONObject

@OptIn(UnstableApi::class)
class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var engine: PlayerEngine
    private val main = Handler(Looper.getMainLooper())
    private var fallbackDone = false
    private var lastBack = 0L
    private var uiHost: String = ""
    private var watchdog: Runnable? = null

    val prefs: SharedPreferences by lazy { getSharedPreferences("zp", MODE_PRIVATE) }
    @Volatile var trusted = false
    @Volatile var uiReady = false
    @Volatile var launchUrl: String = ""
    var usingBundled = false
    var pauseInBackground = true
    var useTexture = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        applyOrientation(prefs.getString("orientation", "landscape") ?: "landscape")
        pauseInBackground = prefs.getBoolean("pause_bg", true)
        useTexture = prefs.getBoolean("texture", false)
        launchUrl = intent?.dataString ?: ""

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        val pv = layoutInflater.inflate(
            if (useTexture) R.layout.player_texture else R.layout.player_surface, root, false
        ) as PlayerView
        root.addView(pv)

        WebView.setWebContentsDebuggingEnabled(prefs.getBoolean("debug_web", false))
        web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
        web.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.userAgentString = s.userAgentString + " ZonePlayer/" + BuildConfig.VERSION_NAME
        web.webViewClient = client
        root.addView(web)
        setContentView(root)

        engine = PlayerEngine(applicationContext, pv) { emit(it) }
        web.addJavascriptInterface(Bridge(this, engine), "ZonePlayer")
        hideSystemUi()
        loadUi()
    }

    // ---------- الواجهة ----------
    fun currentUiUrl(): String = prefs.getString("ui_url", BuildConfig.DEFAULT_UI_URL) ?: ""

    fun loadUi() {
        fallbackDone = false
        uiReady = false
        trusted = false
        watchdog?.let { main.removeCallbacks(it) }
        val u = currentUiUrl().trim()
        if (u.isEmpty() || !u.startsWith("https://")) {
            loadBundled(if (u.isEmpty()) "" else "الرابط لازم https")
            return
        }
        usingBundled = false
        uiHost = Uri.parse(u).host ?: ""
        web.loadUrl(u + (if (u.contains("?")) "&" else "?") + "zp=1&av=" + BuildConfig.VERSION_NAME)
        val w = Runnable { if (!uiReady) fallback("انتهت مهلة تحميل الواجهة") }
        watchdog = w
        main.postDelayed(w, 12000)
    }

    fun loadBundled(reason: String) {
        usingBundled = true
        trusted = true
        val q = if (reason.isEmpty()) "" else "?reason=" + Uri.encode(reason)
        web.loadUrl("file:///android_asset/ui/index.html$q")
    }

    private fun fallback(reason: String) {
        if (fallbackDone || usingBundled) return
        fallbackDone = true
        if (::engine.isInitialized) engine.log("الواجهة البعيدة فشلت ($reason) ← الواجهة المدمجة")
        loadBundled(reason)
    }

    private fun isTrusted(url: String): Boolean {
        if (url.startsWith("file:///android_asset/")) return true
        val u = Uri.parse(url)
        if (u.scheme != "https") return false
        val h = u.host ?: return false
        if (h == uiHost && uiHost.isNotEmpty()) return true
        return BuildConfig.TRUSTED_HOSTS.split(',').map { it.trim() }.filter { it.isNotEmpty() }.any { it == h }
    }

    private val client = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val u = request.url.toString()
            if (isTrusted(u)) return false
            if (::engine.isInitialized) engine.log("تم منع التنقّل إلى: $u")
            return true
        }
        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
            trusted = isTrusted(url)
        }
        override fun onPageFinished(view: WebView, url: String) {
            if (isTrusted(url)) { uiReady = true; watchdog?.let { main.removeCallbacks(it) } }
        }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) fallback("خطأ تحميل الواجهة: ${error.description}")
        }
        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (request.isForMainFrame && errorResponse.statusCode >= 400) fallback("HTTP ${errorResponse.statusCode}")
        }
    }

    /** إرسال حدث للواجهة. */
    fun emit(o: JSONObject) {
        val s = o.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        main.post {
            if (::web.isInitialized && trusted) web.evaluateJavascript("window.__zoneEvt&&window.__zoneEvt($s)", null)
        }
    }

    // ---------- النظام ----------
    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN)
    }

    fun applyOrientation(mode: String) {
        prefs.edit().putString("orientation", mode).apply()
        requestedOrientation = when (mode) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "auto" -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    fun pip() {
        if (Build.VERSION.SDK_INT >= 26) {
            try { enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().build()) }
            catch (e: Exception) { engine.log("صورة داخل صورة غير متاحة") }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        emit(JSONObject().put("t", "pip").put("on", isInPictureInPictureMode))
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val u = intent?.dataString ?: return
        launchUrl = u
        emit(JSONObject().put("t", "intent").put("url", u))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    override fun onStop() {
        super.onStop()
        if (pauseInBackground && !isInPictureInPictureMode && ::engine.isInitialized) engine.pauseForBackground()
    }

    override fun onDestroy() {
        if (::engine.isInitialized) engine.release()
        if (::web.isInitialized) { web.removeJavascriptInterface("ZonePlayer"); web.destroy() }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("(function(){try{return window.onZoneBack?!!window.onZoneBack():false}catch(e){return false}})()") { r ->
            if (r != "true") {
                val now = System.currentTimeMillis()
                if (now - lastBack < 1800) finish()
                else { lastBack = now; Toast.makeText(this, "اضغط رجوع مرة ثانية للخروج", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (::engine.isInitialized) {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { engine.toggle(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { engine.play(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { engine.pause(); return true }
                KeyEvent.KEYCODE_MEDIA_STOP -> { engine.stop(); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { engine.seekBy(15000); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { engine.seekBy(-15000); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
