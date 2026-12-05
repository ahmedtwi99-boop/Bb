package com.zone.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.JavascriptInterface
import android.widget.Toast
import org.json.JSONException
import org.json.JSONObject

/**
 * الجسر بين الواجهة (JavaScript) والمشغّل الأصلي. يظهر في الصفحة باسم ZonePlayer.
 * يشتغل فقط مع الصفحات الموثوقة (الواجهة المدمجة أو نطاق الواجهة المحدد).
 */
class Bridge(private val act: MainActivity, private val eng: PlayerEngine) {

    private fun ui(f: () -> Unit) {
        if (!act.trusted) return
        act.runOnUiThread {
            try { f() } catch (e: Exception) { eng.log("خطأ بالجسر: ${e.javaClass.simpleName} ${e.message}") }
        }
    }

    // ---- تشغيل ----
    @JavascriptInterface fun load(json: String) = ui {
        try {
            eng.load(LoadConfig.parse(JSONObject(json)))
        } catch (e: IllegalArgumentException) {
            eng.fail(e.message ?: "إعداد غير صالح")
        } catch (e: JSONException) {
            eng.fail("JSON غير صالح")
        }
    }
    @JavascriptInterface fun play() = ui { eng.play() }
    @JavascriptInterface fun pause() = ui { eng.pause() }
    @JavascriptInterface fun toggle() = ui { eng.toggle() }
    @JavascriptInterface fun stop() = ui { eng.stop() }
    @JavascriptInterface fun seekTo(ms: Double) = ui { eng.seekTo(ms.toLong()) }
    @JavascriptInterface fun seekBy(ms: Double) = ui { eng.seekBy(ms.toLong()) }
    @JavascriptInterface fun goLive() = ui { eng.goLive() }
    @JavascriptInterface fun setSpeed(s: Double) = ui { eng.setSpeed(s.toFloat()) }
    @JavascriptInterface fun setVolume(v: Double) = ui { eng.setVolume(v.toFloat()) }
    @JavascriptInterface fun setMuted(m: Boolean) = ui { eng.setMuted(m) }
    @JavascriptInterface fun setResize(mode: String) = ui { eng.setResize(mode) }
    @JavascriptInterface fun selectTrack(kind: String, id: String) = ui { eng.select(kind, id) }
    @JavascriptInterface fun setMaxHeight(h: Double) = ui { eng.setMaxHeight(h.toInt()) }

    // ---- قراءة الحالة ----
    @JavascriptInterface fun getState(): String = eng.lastState
    @JavascriptInterface fun getTime(): String = eng.lastTime
    @JavascriptInterface fun getTracks(): String = eng.lastTracks
    @JavascriptInterface fun getLogs(): String = eng.logsJson()
    @JavascriptInterface fun clearLogs() { eng.clearLogs() }
    @JavascriptInterface fun getLaunchUrl(): String = act.launchUrl
    @JavascriptInterface fun getInfo(): String = JSONObject()
        .put("version", BuildConfig.VERSION_NAME)
        .put("code", BuildConfig.VERSION_CODE)
        .put("sdk", Build.VERSION.SDK_INT)
        .put("device", Build.MANUFACTURER + " " + Build.MODEL)
        .put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "")
        .put("uiUrl", act.currentUiUrl())
        .put("bundled", act.usingBundled)
        .put("pauseInBackground", act.pauseInBackground)
        .put("texture", act.useTexture)
        .toString()

    // ---- فحص الرابط (تشخيص) ----
    @JavascriptInterface fun probe(json: String) {
        if (!act.trusted) return
        Thread {
            val out = JSONObject().put("t", "probe")
            try {
                val j = JSONObject(json)
                out.put("id", j.optString("id"))
                val url = j.optString("url").trim()
                require(url.startsWith("http://") || url.startsWith("https://")) { "الرابط لازم يبدأ بـ http:// أو https://" }
                val cl = NetKit.client(NetKit.parseNet(j)) { eng.log(it) }
                out.put("result", NetKit.probe(cl, url, 2048))
            } catch (e: Exception) {
                out.put("result", JSONObject().put("error", e.message ?: e.javaClass.simpleName))
            }
            act.emit(out)
        }.start()
    }

    // ---- الواجهة والتطبيق ----
    @JavascriptInterface fun ready() { act.uiReady = true }
    @JavascriptInterface fun setUiUrl(url: String): Boolean {
        val u = url.trim()
        if (u.isNotEmpty() && !u.startsWith("https://")) return false
        act.prefs.edit().putString("ui_url", u).apply()
        return true
    }
    @JavascriptInterface fun reloadUi() = act.runOnUiThread { act.loadUi() }
    @JavascriptInterface fun useBundledUi() = act.runOnUiThread { act.loadBundled("اختيار يدوي") }
    @JavascriptInterface fun setPauseInBackground(b: Boolean) { act.pauseInBackground = b; act.prefs.edit().putBoolean("pause_bg", b).apply() }
    @JavascriptInterface fun setTexture(b: Boolean) {
        act.prefs.edit().putBoolean("texture", b).apply()
        act.runOnUiThread { act.recreate() }
    }
    @JavascriptInterface fun setDebugWeb(b: Boolean) { act.prefs.edit().putBoolean("debug_web", b).apply() }
    @JavascriptInterface fun setOrientation(mode: String) = act.runOnUiThread { act.applyOrientation(mode) }
    @JavascriptInterface fun pip() = act.runOnUiThread { act.pip() }
    @JavascriptInterface fun exit() = act.runOnUiThread { act.finish() }

    @JavascriptInterface fun copy(text: String) = act.runOnUiThread {
        val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("zone", text))
        Toast.makeText(act, "تم النسخ", Toast.LENGTH_SHORT).show()
    }
    @JavascriptInterface fun openExternal(url: String) = act.runOnUiThread {
        try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
    }
}
