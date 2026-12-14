package com.tatlum.arsiv

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.service.notification.StatusBarNotification
import android.util.Base64
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Bildirim-medya yakalayici (Kademe 0 — "bildirimde ne varsa o").
 *
 * Instagram DM bildirimi bazen medyanin kucuk resmini / ekini bildirimin icinde
 * tasir. Bu dosya o baytlari CIKARIR, telefonda saklar ve olayin yanina
 * base64 + sha256 olarak ekler; motor (arsiv.mjs) ayni baytlari
 * `sohbetler/<konusma>/medya/` altina yazar.
 *
 * Kaynaklar (oncelik sirasiyla):
 *  1) BigPicture / EXTRA_PICTURE bitmap'i   -> origin "notification_picture"
 *  2) MessagingStyle mesaj eki (dataUri)    -> origin "messaging_style_data_uri"
 *
 * Dürüst sınırlar:
 *  - Bayt bildirimde YOKSA bu katman üretemez. "Fotoğraf gönderdi" yazan bir
 *    bildirimde resim olmayabilir; o durumda olay yine de "[medya]" yer
 *    tutucusu + ephemeral_suspected isaretiyle arsivlenir (iz kalir, dosya yok).
 *  - Video akisi bildirimde tasinmaz; sadece ek URI'si gercekten gelirse
 *    (mime video ile basliyorsa) bayt kopyalanir, yoksa yer tutucu kalir.
 *  - Karsinin tek bakislik medyasini Instagram'in kilidini kirarak acma
 *    (cache kazima / nohook / ekran goruntusu hilesi) bu projede YOK —
 *    PLAN.md'deki "bypass yok" karari gecerli. (Kademe 1 MediaProjection
 *    senaryosu PLAN.md'de tasarim olarak duruyor, kodlanmadi.)
 */
object MediaCapture {

    /** Base64 ile tasinacak en buyuk tek medya (kuyruk dosyasini sisirmemek icin). */
    const val MAX_INLINE_BYTES = 8 * 1024 * 1024

    private val EPHEMERAL_HINTS = listOf(
        "tek bakış", "tek bakis", "tek gönderim", "tek gonderim", "kaybolan",
        "bir kez", "view once", "disappearing", "ephemeral",
        "fotoğraf gönderdi", "fotograf gonderdi", "video gönderdi", "video gonderdi",
        "sent a photo", "sent a video", "sent you a photo", "sent you a video"
    )

    fun isEphemeralHint(text: CharSequence?): Boolean {
        val t = text?.toString()?.lowercase() ?: return false
        return EPHEMERAL_HINTS.any { it in t }
    }

    fun mediaDir(ctx: Context): File = File(ctx.filesDir, "medya").apply { mkdirs() }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun extForMime(mime: String?, kind: String): String = when (mime?.lowercase()) {
        "image/jpeg" -> ".jpg"
        "image/png" -> ".png"
        "image/webp" -> ".webp"
        "image/gif" -> ".gif"
        "video/mp4" -> ".mp4"
        "video/webm" -> ".webm"
        else -> if (kind == "video") ".mp4" else ".jpg"
    }

    /** Baytlari telefonda sakla; ayni sha256 ikinci kez yazilmaz. */
    fun saveLocalCopy(ctx: Context, sha: String, bytes: ByteArray, ext: String): File? = try {
        val f = File(mediaDir(ctx), sha.take(16) + ext)
        if (!f.exists()) f.writeBytes(bytes)
        f
    } catch (_: Exception) {
        null
    }

    /**
     * Baytlari olay-medya tanimlayicisina cevirir:
     * {kind, mime, sha256, size, data_base64, origin}
     * Siniri asarsa ya da bayt yoksa null.
     */
    fun describe(ctx: Context, bytes: ByteArray, kind: String, mime: String?, origin: String): JSONObject? {
        if (bytes.isEmpty() || bytes.size > MAX_INLINE_BYTES) return null
        val sha = sha256Hex(bytes)
        saveLocalCopy(ctx, sha, bytes, extForMime(mime, kind))
        return JSONObject().apply {
            put("kind", kind)
            put("mime", mime ?: "application/octet-stream")
            put("sha256", sha)
            put("size", bytes.size)
            put("data_base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
            put("origin", origin)
        }
    }

    private fun bitmapToJpeg(bmp: Bitmap): ByteArray? = try {
        val out = ByteArrayOutputStream()
        if (bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)) out.toByteArray() else null
    } catch (_: Exception) {
        null
    }

    /** content:// URI'sinden baytlari sinirli oku; asarsa null (dosya tasinmaz). */
    private fun readLimited(ctx: Context, uri: Uri): ByteArray? = try {
        val ins = ctx.contentResolver.openInputStream(uri) ?: return null
        ins.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_INLINE_BYTES) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Bir bildirimden elde edilebilen tum medya baytlarini topla.
     * Ayni sha256'li kopya tek kayit olur. [style] verilirse MessagingStyle
     * yeniden ayiklanmaz (dinleyici zaten cikarmisti).
     */
    fun extractNotificationMedia(
        ctx: Context,
        sbn: StatusBarNotification,
        style: NotificationCompat.MessagingStyle? = null
    ): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val seenSha = mutableSetOf<String>()
        fun add(desc: JSONObject?) {
            if (desc != null && seenSha.add(desc.optString("sha256"))) out.add(desc)
        }

        val extras = sbn.notification.extras
        // 1) BigPicture / EXTRA_PICTURE bitmap ("android.picture")
        for (key in listOf(Notification.EXTRA_PICTURE, "android.bigPicture")) {
            val bmp = try { extras.get(key) as? Bitmap } catch (_: Exception) { null } ?: continue
            val bytes = bitmapToJpeg(bmp) ?: continue
            add(describe(ctx, bytes, "image", "image/jpeg", "notification_picture"))
            break // ilk gecerli resim yeterli
        }

        // 2) MessagingStyle ekleri (dataUri) — Instagram bazi surumlerde ekler
        val messaging = style ?: try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sbn.notification)
        } catch (_: Exception) { null }
        if (messaging != null) {
            for (msg in messaging.messages) {
                val uri = try { msg.dataUri } catch (_: Exception) { null } ?: continue
                val bytes = readLimited(ctx, uri) ?: continue
                var mime = try { msg.dataMimeType } catch (_: Exception) { null }
                if (mime == null) mime = try {
                    ctx.contentResolver.getType(uri)
                } catch (_: Exception) { null }
                val kind = if (mime != null && mime.startsWith("video")) "video" else "image"
                add(describe(ctx, bytes, kind, mime, "messaging_style_data_uri"))
            }
        }
        return out
    }

    /** Bayt yoksa arsivde "iz" birakacak yer-tutucu medya kaydi. */
    fun placeholder(kindHint: String?): JSONObject = JSONObject().apply {
        put("kind", kindHint ?: "image")
        put("mime", JSONObject.NULL)
        put("origin", "missing_bytes")
        put("status", "missing-bytes")
    }
}
