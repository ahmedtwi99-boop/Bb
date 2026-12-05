package com.zone.player

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** كل إعدادات الشبكة لتشغيل واحد (تُبنى من JSON القادم من الواجهة). */
class NetConfig(
    val headers: Map<String, String>,
    val hostHeaders: List<Pair<String, Map<String, String>>>,
    val insecureTls: Boolean,
    val ipv4Only: Boolean,
    val http11: Boolean,
    val cookies: Boolean,
    val connectMs: Long,
    val readMs: Long,
    val verbose: Boolean
)

class MemCookieJar : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val l = store.getOrPut(url.host) { CopyOnWriteArrayList() }
        for (c in cookies) {
            l.removeAll { it.name == c.name && it.path == c.path }
            l.add(c)
        }
    }
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return store[url.host]?.filter { it.expiresAt > now && it.matches(url) } ?: emptyList()
    }
}

/** يفرض الهيدرز على كل طلب (المانفست والمقاطع والمفاتيح) وكل تحويلة redirect. */
class HeaderInterceptor(private val cfg: NetConfig, private val log: (String) -> Unit) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val b = req.newBuilder()
        val all = LinkedHashMap<String, String>(cfg.headers)
        for ((pat, h) in cfg.hostHeaders) if (NetKit.globMatch(pat, req.url.host)) all.putAll(h)
        for ((k, v) in all) {
            try { b.header(k, v) } catch (e: IllegalArgumentException) { log("هيدر مرفوض (قيمة غير صالحة): $k") }
        }
        val out = b.build()
        val t0 = System.currentTimeMillis()
        try {
            val resp = chain.proceed(out)
            if (!resp.isSuccessful || cfg.verbose) {
                log("${out.method} ${NetKit.short(out.url.toString())} → ${resp.code} (${System.currentTimeMillis() - t0}ms)")
            }
            return resp
        } catch (e: IOException) {
            log("${NetKit.short(out.url.toString())} ✗ ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }
}

object NetKit {
    const val DEFAULT_UA = "okhttp/4.9.0"

    fun short(u: String) = if (u.length > 150) u.substring(0, 150) + "…" else u

    fun globMatch(pattern: String, host: String): Boolean {
        val re = "^" + pattern.split("*").joinToString(".*") { Regex.escape(it) } + "$"
        return Regex(re, RegexOption.IGNORE_CASE).matches(host)
    }

    fun parseNet(j: JSONObject): NetConfig {
        val headers = LinkedHashMap<String, String>()
        j.optJSONObject("headers")?.let { o -> o.keys().forEach { k -> headers[k] = o.optString(k) } }
        j.optString("referer").trim().takeIf { it.isNotEmpty() }?.let { headers["Referer"] = it }
        j.optString("origin").trim().takeIf { it.isNotEmpty() }?.let { headers["Origin"] = it }
        j.optString("userAgent").trim().takeIf { it.isNotEmpty() }?.let { headers["User-Agent"] = it }
        val hostH = ArrayList<Pair<String, Map<String, String>>>()
        j.optJSONObject("hostHeaders")?.let { o ->
            o.keys().forEach { pat ->
                val h = o.optJSONObject(pat) ?: return@forEach
                val m = LinkedHashMap<String, String>()
                h.keys().forEach { k -> m[k] = h.optString(k) }
                hostH.add(Pair(pat, m))
            }
        }
        val op = j.optJSONObject("options") ?: JSONObject()
        return NetConfig(
            headers = headers,
            hostHeaders = hostH,
            insecureTls = op.optBoolean("insecureTls", false),
            ipv4Only = op.optBoolean("ipv4Only", false),
            http11 = op.optBoolean("http11", false),
            cookies = op.optBoolean("cookies", true),
            connectMs = op.optLong("connectTimeoutMs", 10000),
            readMs = op.optLong("readTimeoutMs", 20000),
            verbose = op.optBoolean("verbose", false)
        )
    }

    fun client(cfg: NetConfig, log: (String) -> Unit): OkHttpClient {
        val b = OkHttpClient.Builder()
            .connectTimeout(cfg.connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(cfg.readMs, TimeUnit.MILLISECONDS)
            .writeTimeout(cfg.readMs, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .addNetworkInterceptor(HeaderInterceptor(cfg, log))
        if (cfg.cookies) b.cookieJar(MemCookieJar())
        if (cfg.http11) b.protocols(listOf(Protocol.HTTP_1_1))
        if (cfg.ipv4Only) {
            b.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val all = Dns.SYSTEM.lookup(hostname)
                    val v4 = all.filter { it is Inet4Address }
                    return if (v4.isEmpty()) all else v4
                }
            })
        }
        if (cfg.insecureTls) {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf<TrustManager>(tm), SecureRandom())
            b.sslSocketFactory(ctx.socketFactory, tm)
            b.hostnameVerifier { _, _ -> true }
        }
        return b.build()
    }

    fun sniff(b: ByteArray): String {
        if (b.isEmpty()) return "empty"
        val s = String(b, 0, minOf(b.size, 512), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (s.startsWith("#EXTM3U")) return "hls"
        if (s.contains("<MPD", ignoreCase = true)) return "dash"
        if (s.contains("SmoothStreamingMedia", ignoreCase = true)) return "ss"
        if (b[0] == 0x47.toByte() && (b.size < 189 || b[188] == 0x47.toByte())) return "ts"
        if (b.size > 8 && b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() && b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()) return "mp4"
        if (s.startsWith("<?xml")) return "xml"
        if (s.startsWith("<")) return "html"
        return "unknown"
    }

    private fun printable(b: ByteArray, max: Int): String {
        val sb = StringBuilder()
        for (i in 0 until minOf(b.size, max)) {
            val c = b[i].toInt() and 0xff
            sb.append(if (c == 10 || c == 13 || (c in 32..126)) c.toChar() else '.')
        }
        return sb.toString()
    }

    /** فحص تشخيصي: يرسل الطلب بنفس الهيدرز ويرجع الحالة والهيدرز المرسلة والمستلمة وأول البايتات. */
    fun probe(client: OkHttpClient, url: String, maxBytes: Int = 2048): JSONObject {
        val t0 = System.currentTimeMillis()
        val o = JSONObject()
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                o.put("status", r.code)
                o.put("message", r.message)
                o.put("protocol", r.protocol.toString())
                o.put("finalUrl", r.request.url.toString())
                val rh = JSONObject()
                for (i in 0 until r.headers.size) rh.put(r.headers.name(i), r.headers.value(i))
                o.put("headers", rh)
                val sh = JSONObject()
                val sent = r.networkResponse?.request?.headers
                if (sent != null) for (i in 0 until sent.size) sh.put(sent.name(i), sent.value(i))
                o.put("sentHeaders", sh)
                val ins = r.body?.byteStream()
                val buf = ByteArray(maxBytes)
                var n = 0
                if (ins != null) {
                    while (n < maxBytes) {
                        val k = ins.read(buf, n, maxBytes - n)
                        if (k < 0) break
                        n += k
                    }
                }
                val head = buf.copyOf(n)
                o.put("bytes", n)
                o.put("kind", sniff(head))
                o.put("snippet", printable(head, 500))
            }
        } catch (e: Exception) {
            o.put("error", e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
        o.put("ms", System.currentTimeMillis() - t0)
        return o
    }
}
