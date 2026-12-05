package com.zone.player

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

object Drm {
    private fun hex(s: String): ByteArray? {
        val h = s.trim().replace("-", "")
        if (h.isEmpty() || h.length % 2 != 0) return null
        if (!h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return ByteArray(h.length / 2) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun b64(b: ByteArray): String =
        Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    /** يقبل "kid:key" أو عدة أزواج مفصولة بفاصلة، أو JSON جاهز {"keys":[...]} ويرجع رد ترخيص ClearKey. */
    fun clearKeyJson(spec: String): String? {
        val s = spec.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("{")) return s
        val keys = JSONArray()
        for (part in s.split(',', ';', '\n', ' ')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val kv = p.split(':')
            if (kv.size != 2) return null
            val kid = hex(kv[0]) ?: return null
            val k = hex(kv[1]) ?: return null
            keys.put(JSONObject().put("kty", "oct").put("k", b64(k)).put("kid", b64(kid)))
        }
        if (keys.length() == 0) return null
        return JSONObject().put("keys", keys).put("type", "temporary").toString()
    }
}
