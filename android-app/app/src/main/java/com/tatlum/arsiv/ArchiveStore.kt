package com.tatlum.arsiv

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Ortak kuyruk + gonderim mantigi.
 * Hem bildirim dinleyici hem de uygulama icindeki "kendini test et" dugmesi bunu kullanir.
 * Sunucu kapaliysa olaylar dosyada bekler (cekirdek dedup yaptigi icin tekrar gondermek guvenli).
 */
object ArchiveStore {
    const val PREFS = "arsiv_prefs"
    const val KEY_SERVER_URL = "server_url"
    const val DEFAULT_URL = "http://127.0.0.1:8787/ingest"

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var flushing = false
    private val lock = Any()

    fun queueFile(ctx: Context): File = File(ctx.filesDir, "arsiv_queue.jsonl")

    fun serverUrl(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SERVER_URL, DEFAULT_URL)?.takeIf { it.isNotBlank() } ?: DEFAULT_URL

    fun setServerUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SERVER_URL, url).apply()
    }

    const val KEY_BRIDGE_TOKEN = "bridge_token"

    fun bridgeToken(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_BRIDGE_TOKEN, "")?.trim().orEmpty()

    fun setBridgeToken(ctx: Context, token: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_BRIDGE_TOKEN, token.trim()).apply()
    }

    /** Son kopru (bridge) kalp atisinin sonucu: "ok:<ts>" / "err:<ts>:<msg>" — arayuzde gosterilir. */
    fun lastBridgeInfo(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("last_bridge_info", "") ?: ""

    fun setLastBridgeInfo(ctx: Context, info: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("last_bridge_info", info).apply()
    }

    /** Olaylari kuyruga ekler ve gondermeyi dener (arka planda). */
    fun enqueue(ctx: Context, events: List<JSONObject>, recordHistory: Boolean = true) {
        if (events.isEmpty()) return
        val appCtx = ctx.applicationContext
        executor.execute {
            synchronized(lock) {
                queueFile(appCtx).appendText(events.joinToString("\n") { it.toString() } + "\n")
                if (recordHistory) {
                    val h = historyFile(appCtx)
                    val prev = if (h.exists()) h.readLines().filter { it.isNotBlank() } else emptyList()
                    val merged = (prev + events.map { it.toString() }).takeLast(50)
                    h.writeText(merged.joinToString("\n") + "\n")
                }
            }
            flush(appCtx)
        }
    }

    // --- Medya yakalama ayari (bildirimde byte varsa telefonda sakla + motora gonder) ---
    const val KEY_MEDIA_ENABLED = "media_enabled"

    fun mediaEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_MEDIA_ENABLED, true)

    fun setMediaEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_MEDIA_ENABLED, enabled).apply()
    }

    /** Telefonda saklanmis medya dosyasi sayisi (filesDir/medya). */
    fun mediaCount(ctx: Context): Int = try {
        MediaCapture.mediaDir(ctx.applicationContext).listFiles()?.size ?: 0
    } catch (_: Exception) { 0 }

    fun historyFile(ctx: Context): File = File(ctx.filesDir, "arsiv_gecmis.jsonl")

    /** Son yakalanan GERCEK olaylar (self-test haric). Kuyruk bosalsa da gorunur. */
    fun recentCaptured(ctx: Context, n: Int = 5): List<String> {
        val h = historyFile(ctx.applicationContext)
        if (!h.exists()) return emptyList()
        return synchronized(lock) {
            h.readLines().filter { it.isNotBlank() }.takeLast(n).map { line ->
                try {
                    val o = JSONObject(line)
                    "[${o.optString("timestamp")}] ${o.optString("sender_name")}: ${o.optString("text")}"
                } catch (_: Exception) { line }
            }
        }
    }

    fun capturedCount(ctx: Context): Int {
        val h = historyFile(ctx.applicationContext)
        if (!h.exists()) return 0
        return synchronized(lock) { h.readLines().count { it.isNotBlank() } }
    }

    fun flushAsync(ctx: Context) {
        val appCtx = ctx.applicationContext
        executor.execute { flush(appCtx) }
    }

    /**
     * Kuyrugu senkron bosaltmayi dene. BridgeClient kalp atisinda cagirir:
     * motor kapaliyken yakalanan mesaj, motor geri acilinca bir sonraki
     * bildirimi beklemeden gitsin (v3'teki "kuyruk takili kalir" boslugu).
     */
    fun flushNow(ctx: Context) {
        try { flush(ctx.applicationContext) } catch (_: Exception) { }
    }

    fun queueSize(ctx: Context): Int {
        val q = queueFile(ctx.applicationContext)
        if (!q.exists()) return 0
        return synchronized(lock) { q.readLines().count { it.isNotBlank() } }
    }

    private fun flush(ctx: Context) {
        synchronized(lock) {
            if (flushing) return
            flushing = true
        }
        try {
            val q = queueFile(ctx)
            if (!q.exists() || q.length() == 0L) return
            val lines = synchronized(lock) { q.readLines().filter { it.isNotBlank() } }
            val remaining = mutableListOf<String>()
            var failed = false
            for (line in lines) {
                if (failed || !postJson(ctx, line)) { failed = true; remaining += line }
            }
            synchronized(lock) {
                if (remaining.isEmpty()) q.writeText("")
                else q.writeText(remaining.joinToString("\n") + "\n")
            }
        } catch (_: Exception) {
            // Baglanti yok: kuyrukta bekler, sonraki denemede gider.
        } finally {
            flushing = false
        }
    }

    private fun postJson(ctx: Context, line: String): Boolean {
        return try {
            val conn = (URL(serverUrl(ctx)).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3000
                readTimeout = 3000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                // Motorda BRIDGE_TOKEN set ise /ingest de ayni token'i ister (opsiyonel, geri uyumlu).
                val tok = bridgeToken(ctx)
                if (tok.isNotBlank()) setRequestProperty("X-Bridge-Token", tok)
            }
            conn.outputStream.use { it.write(line.toByteArray(Charsets.UTF_8)) }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        } catch (_: Exception) { false }
    }
}
