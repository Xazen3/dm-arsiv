package com.tatlum.arsiv

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Telefon <-> arsiv motoru (arsiv.mjs serve) koprusu.
 *
 * Motor uzerinden uzaktan kontrol: motor tarafindan kuyruga atilan
 * komutlar (ping / get_status / scan_notifications / self_test) bu
 * istemci tarafindan 15 sn'de bir kalp atisi (POST /bridge/status)
 * sirasinda alinir, calistirilir ve sonucu POST /bridge/result ile
 * geri gonderilir. Komutlar: node arsiv.mjs bridge-send <cmd>
 *
 * Not: Bu kopru, telefonun motor sunucusuna erisebildigi surece calisir
 * (ayni Wi-Fi). Bulut degildir; sunucu adresi uygulama ayarindadir.
 */
object BridgeClient {

    private val executor = Executors.newSingleThreadExecutor()
    private val started = AtomicBoolean(false)
    private val resultsLock = Any()
    private val pendingResults = mutableListOf<JSONObject>()

    fun bridgeBase(ctx: Context): String {
        var base = ArchiveStore.serverUrl(ctx).trim()
        if (base.endsWith("/ingest")) base = base.removeSuffix("/ingest")
        return base.trimEnd('/')
    }

    fun deviceId(ctx: Context): String {
        val raw = try {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Exception) { null }
        return (raw?.takeIf { it.isNotBlank() } ?: "telefon")
            .replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
    }

    fun isListenerEnabled(ctx: Context): Boolean {
        val enabled = try {
            Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
        } catch (_: Exception) { null } ?: return false
        return enabled.split(":").any { it.startsWith(ctx.packageName) }
    }

    fun isInstagramInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo("com.instagram.android", 0); true
    } catch (_: Exception) { false }

    fun buildStatus(ctx: Context, extraResults: List<JSONObject> = emptyList()): JSONObject {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Europe/Istanbul")
        }
        val appCtx = ctx.applicationContext
        val versionName = try {
            appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName
        } catch (_: PackageManager.NameNotFoundException) { "?" }
        val recent = JSONArray()
        for (line in ArchiveStore.recentCaptured(appCtx, 10)) recent.put(line)
        val results = JSONArray()
        synchronized(resultsLock) { for (r in extraResults + pendingResults) results.put(r) }
        return JSONObject().apply {
            put("device", deviceId(appCtx))
            put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("android_sdk", Build.VERSION.SDK_INT)
            put("app_version", versionName ?: "?")
            put("timestamp", fmt.format(Date()))
            put("instagram_installed", isInstagramInstalled(appCtx))
            put("listener_enabled", isListenerEnabled(appCtx))
            put("listener_connected", ArchiveNotificationListener.instance != null)
            put("queue_size", ArchiveStore.queueSize(appCtx))
            put("captured_count", ArchiveStore.capturedCount(appCtx))
            put("media_capture_enabled", ArchiveStore.mediaEnabled(appCtx))
            put("media_saved_count", ArchiveStore.mediaCount(appCtx))
            put("recent_captured", recent)
            if (results.length() > 0) put("command_results", results)
        }
    }

    /** Aktif Instagram bildirimlerini tara (gercek test ile ayni mantik). */
    fun scanActiveNotifications(ctx: Context): JSONObject {
        val appCtx = ctx.applicationContext
        val out = JSONObject()
        if (!isInstagramInstalled(appCtx)) {
            return out.apply { put("ok", false); put("error", "instagram_yok") }
        }
        if (!isListenerEnabled(appCtx)) {
            return out.apply { put("ok", false); put("error", "dinleyici_kapali") }
        }
        val svc = ArchiveNotificationListener.instance
            ?: return out.apply { put("ok", false); put("error", "dinleyici_bagli_degil") }
        return try {
            val actives = svc.activeNotifications
                .filter { it.packageName == "com.instagram.android" }
                .filter { (it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) == 0 }
            val found = actives.flatMap { svc.parseAllForTest(it) }
            if (found.isNotEmpty()) ArchiveStore.enqueue(appCtx, found)
            val items = JSONArray()
            for (ev in found.take(10)) {
                items.put(JSONObject().apply {
                    put("sender", ev.optString("sender_name"))
                    put("text", ev.optString("text"))
                    put("timestamp", ev.optString("timestamp"))
                })
            }
            out.apply {
                put("ok", true)
                put("active_notifications", actives.size)
                put("found", found.size)
                put("messages", items)
            }
        } catch (e: Exception) {
            out.apply { put("ok", false); put("error", e.message ?: "hata") }
        }
    }

    private fun runSelfTestEvent(ctx: Context) {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Europe/Istanbul")
        }
        val ev = JSONObject().apply {
            put("source", "bridge-self-test")
            put("chat_name", "TEST - kopru testi")
            put("sender_name", "Kopru")
            put("text", "kopru uzerinden kendini test - " + fmt.format(Date()))
            put("timestamp", fmt.format(Date()))
        }
        ArchiveStore.enqueue(ctx, listOf(ev), recordHistory = false)
    }

    @Synchronized
    private fun drainResults(): List<JSONObject> = synchronized(resultsLock) {
        val copy = pendingResults.toList()
        pendingResults.clear()
        copy
    }

    private fun executeCommand(ctx: Context, cmd: JSONObject): JSONObject {
        val id = cmd.optString("id")
        val name = cmd.optString("cmd")
        val result = JSONObject()
        try {
            when (name) {
                "ping" -> result.apply { put("ok", true); put("detail", "pong") }
                "get_status" -> result.apply {
                    put("ok", true)
                    put("status", buildStatus(ctx))
                }
                "scan_notifications", "scan_media" -> result.apply {
                    val scan = scanActiveNotifications(ctx)
                    put("ok", scan.optBoolean("ok"))
                    put("scan", scan)
                }
                "self_test" -> {
                    runSelfTestEvent(ctx)
                    result.apply {
                        put("ok", true)
                        put("queue_size", ArchiveStore.queueSize(ctx))
                    }
                }
                else -> result.apply { put("ok", false); put("error", "bilinmeyen_komut:$name") }
            }
        } catch (e: Exception) {
            result.apply { put("ok", false); put("error", e.message ?: "hata") }
        }
        return result.apply {
            put("command_id", id)
            put("cmd", name)
            put("device", deviceId(ctx))
            put("executed_at", System.currentTimeMillis())
        }
    }

    /**
     * Bir kalp atisi: durumu gonder, bekleyen komutlari al,
     * calistir, sonuclari ayri POST ile geri gonder.
     * @return true ise motor ulasilabilir demektir.
     */
    fun heartbeatOnce(ctx: Context): Boolean {
        val appCtx = ctx.applicationContext
        val base = bridgeBase(appCtx)
        if (base.isBlank()) return false
        // Motor kapaliyken kuyruga giren olaylari motor geri acilinca bosalt
        // (v3'te flush sadece yeni olayda/yeniden baglanmada calisiyordu).
        ArchiveStore.flushNow(appCtx)
        val token = ArchiveStore.bridgeToken(appCtx)
        val drained = drainResults()
        val status = buildStatus(appCtx, drained)
        val commands = postJson("$base/bridge/status", status, token) ?: run {
            ArchiveStore.setLastBridgeInfo(appCtx, "err:${System.currentTimeMillis()}:motora ulasilamadi ($base)")
            // Sonuclar kaybolmasin: geri kuyruga koy
            synchronized(resultsLock) { pendingResults.addAll(0, drained) }
            return false
        }
        ArchiveStore.setLastBridgeInfo(appCtx, "ok:${System.currentTimeMillis()}")
        val list = commands.optJSONArray("commands") ?: JSONArray()
        for (i in 0 until list.length()) {
            val cmd = list.optJSONObject(i) ?: continue
            val result = executeCommand(appCtx, cmd)
            val ack = postJson("$base/bridge/result", result, token)
            if (ack == null) {
                synchronized(resultsLock) { pendingResults.add(result) }
            }
        }
        return true
    }

    /** Periyodik kopru dongusunu (15 sn) baslatir; bir kez baslatilir. */
    fun start(ctx: Context) {
        if (!started.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        executor.execute {
            while (true) {
                try { heartbeatOnce(appCtx) } catch (_: Exception) { }
                try { Thread.sleep(15_000) } catch (_: InterruptedException) { break }
            }
        }
    }

    /** Arayuzdeki "kopruyu simdi sorgula" dugmesi icin tek seferlik. */
    fun heartbeatAsync(ctx: Context, onDone: () -> Unit = {}) {
        val appCtx = ctx.applicationContext
        executor.execute {
            try { heartbeatOnce(appCtx) } catch (_: Exception) { }
            onDone()
        }
    }

    private fun postJson(urlStr: String, body: JSONObject, token: String): JSONObject? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3000
                readTimeout = 5000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (token.isNotBlank()) setRequestProperty("X-Bridge-Token", token)
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            conn.disconnect()
            if (code in 200..299 && text.isNotBlank()) JSONObject(text) else null
        } catch (_: Exception) { null }
    }
}
