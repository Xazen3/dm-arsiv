package com.tatlum.arsiv

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Instagram bildirimlerini arsiv motoruna (arsiv.mjs /ingest) iletir.
 * Kuyruk/gonderim mantigi ArchiveStore'dadir (arayuzdeki kendini-test de onu kullanir).
 *
 * Sinirlar (bilerek):
 *  - Sohbet ekranda acikken / sessizdeyken / onizleme kapaliyken bildirim gelmezse yakalayamaz.
 *  - Tek bakislik medya bypass edilmez; bildirimde dosya yoksa sadece metin gider.
 */
class ArchiveNotificationListener : NotificationListenerService() {

    companion object {
        private val INSTAGRAM_PACKAGES = setOf("com.instagram.android")

        /** MainActivity'deki "gercek test" ekrani aktif bildirimleri bununla tarar. */
        @Volatile
        var instance: ArchiveNotificationListener? = null
            private set
    }

    private val counts = HashMap<String, Int>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        synchronized(counts) { counts.clear() }
        ArchiveStore.flushAsync(this)
        BridgeClient.start(this)
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    /** Gercek test: aktif bildirimdeki TUM mesajlari (takefresh sayacina bakmadan) doner. */
    fun parseAllForTest(sbn: StatusBarNotification): List<JSONObject> =
        buildEvents(sbn, onlyFresh = false)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in INSTAGRAM_PACKAGES) return
        if (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val events = buildEvents(sbn)
        if (events.isNotEmpty()) ArchiveStore.enqueue(this, events)
    }

    /** MessagingStyle varsa sadece YENI mesajlari al; yoksa title/text yedegine dus. */
    private fun buildEvents(sbn: StatusBarNotification, onlyFresh: Boolean = true): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val style = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sbn.notification)
        } catch (_: Exception) { null }

        if (style != null && style.messages.isNotEmpty()) {
            val key = sbn.key
            synchronized(counts) {
                val already = counts[key] ?: loadCount(key)
                val fresh = if (onlyFresh) style.messages.drop(already.coerceAtMost(style.messages.size))
                            else style.messages
                counts[key] = style.messages.size
                saveCount(key, style.messages.size)

                for (msg in fresh) {
                    val sender = msg.sender?.toString()?.takeIf { it.isNotBlank() }
                        ?: sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                        ?: "Bilinmeyen"
                    val text = msg.text?.toString().orEmpty()
                    if (text.isBlank()) continue
                    val conversationTitle = style.conversationTitle?.toString()?.takeIf { it.isNotBlank() }
                    val chatName = if (style.isGroupConversation) conversationTitle ?: sender else sender
                    val tsMillis = if (msg.timestamp > 0) msg.timestamp else sbn.postTime
                    out += eventJson(chatName, sender, text, tsMillis, "notification")
                }
            }
            return out
        }

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        if (title.isBlank() || text.isBlank()) return out
        out += eventJson(title, title, text, sbn.postTime, "notification-fallback")
        return out
    }

    private fun eventJson(chatName: String, senderName: String, text: String,
                          tsMillis: Long, source: String): JSONObject {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Europe/Istanbul")
        }
        return JSONObject().apply {
            put("source", source)
            put("chat_name", chatName)
            put("sender_name", senderName)
            put("text", text)
            put("timestamp", fmt.format(Date(tsMillis)))
        }
    }

    // Bildirim guncellenince kac mesaj loglandi sayaci (tekrar yazmamak icin)
    private fun countKey(key: String) = "count_" + key.hashCode().toString()
    private fun loadCount(key: String): Int =
        getSharedPreferences(ArchiveStore.PREFS, Context.MODE_PRIVATE).getInt(countKey(key), 0)
    private fun saveCount(key: String, value: Int) {
        getSharedPreferences(ArchiveStore.PREFS, Context.MODE_PRIVATE).edit().putInt(countKey(key), value).apply()
    }
}
