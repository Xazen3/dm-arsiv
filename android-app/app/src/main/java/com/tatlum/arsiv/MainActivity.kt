package com.tatlum.arsiv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = "DM Arşiv\n"
            textSize = 22f
        }
        val info = TextView(this).apply {
            text = """
                Kurulum:
                1) "Bildirim erişimini aç" ile bu uygulamayı açin.
                2) Instagram bildirim önizlemesi mesaj metnini göstersin.
                3) Motoru başlatın:  node arsiv.mjs serve 8787
                   Aynı Wi-Fi'deyse URL'ye bilgisayar IP'sini yazın.
                4) Pil optimizasyonundan bu uygulamayı hariç tutun.

                Önce "Kendini test et"e basın: dinleyicinin açık olup
                olmadığını ve sunucuya sahte mesajın ulaşıp ulaşmadığını gösterir.
                Test mesajı "TEST - kendini test" sohbetine düşer.

                GERÇEK TEST: Instagram'dan kendine/asistan hesaptan bir DM at,
                bildirim düşünce "Instagram bildirimlerini tara"ya bas.
                Ekranda gönderen+mesaj görünürse dinleyici gerçekten çalışıyor demektir.
                (Hesap şifresi gerekmez; eski mesajlar çekilemez, sadece o andan
                sonra düşen bildirimler yakalanır. Tek bakışlık fotoğraf gelmez.)
            """.trimIndent()
            textSize = 14f
        }

        statusView = TextView(this).apply {
            textSize = 15f
            text = statusText()
        }

        val urlInput = EditText(this).apply {
            hint = ArchiveStore.DEFAULT_URL
            setText(ArchiveStore.serverUrl(this@MainActivity))
        }
        val saveBtn = Button(this).apply {
            text = "Sunucu adresini kaydet"
            setOnClickListener {
                ArchiveStore.setServerUrl(this@MainActivity, urlInput.text.toString().trim())
                text = "Kaydedildi ✓"
                refreshStatus()
            }
        }
        val openBtn = Button(this).apply {
            text = "Bildirim erişimi ayarlarını aç"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
        val testBtn = Button(this).apply {
            text = "🌙 Kendini test et (sahte mesaj gönder)"
            setOnClickListener { runSelfTest() }
        }
        val realTestBtn = Button(this).apply {
            text = "🔍 GERÇEK TEST: aktif Instagram bildirimlerini tara"
            setOnClickListener { runRealInstagramTest() }
        }
        val openInstaBtn = Button(this).apply {
            text = "Instagram'ı aç"
            setOnClickListener {
                val launch = packageManager.getLaunchIntentForPackage("com.instagram.android")
                if (launch != null) startActivity(launch)
                else refreshStatus("\n❌ Instagram kurulu görünmüyor (com.instagram.android)")
            }
        }

        root.addView(title); root.addView(info); root.addView(statusView)
        root.addView(urlInput); root.addView(saveBtn); root.addView(openBtn); root.addView(testBtn)
        root.addView(realTestBtn); root.addView(openInstaBtn)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun isListenerEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.split(":").any { it.startsWith(packageName) }
    }

    private fun isInstagramInstalled(): Boolean = try {
        packageManager.getPackageInfo("com.instagram.android", 0); true
    } catch (_: Exception) { false }

    private fun statusText(extra: String = ""): String {
        val listener = if (isListenerEnabled()) "✅ Bildirim dinleyici açık" else "❌ Bildirim dinleyici KAPALI"
        val connected = ArchiveNotificationListener.instance != null
        val insta = if (isInstagramInstalled()) "✅ Instagram kurulu" else "❌ Instagram YOK"
        val server = ArchiveStore.serverUrl(this)
        val queued = ArchiveStore.queueSize(this)
        val captured = ArchiveStore.capturedCount(this)
        val recent = ArchiveStore.recentCaptured(this, 5)
        val recentTxt = if (recent.isEmpty()) "(henüz gerçek mesaj yakalanmadı)"
                        else recent.joinToString("\n")
        return "\n$listener | Dinleyici bağlı: ${if (connected) "✅" else "❌"}\n" +
            "$insta\nSunucu: $server\nKuyruktaki mesaj: $queued\n" +
            "Yakalanan gerçek mesaj: $captured\nSon yakalananlar:\n$recentTxt$extra\n"
    }

    /**
     * GERÇEK TEST: Telefonda şu an asılı Instagram bildirimlerini dinleyicinin
     * kendi parser'ıyla çözer. DM bildirimi varsa gönderen+metin ekrana gelir
     * ve olaylar kuyruğa/sunucuya (dedup'lı) gönderilir.
     * Not: Bu, hesaba giriş yapıp eski mesajları çekmez; sadece bildirimden yakalar.
     */
    private fun runRealInstagramTest() {
        if (!isInstagramInstalled()) {
            refreshStatus("\n❌ Instagram kurulu değil — önce Instagram'ı kur/giriş yap.")
            return
        }
        if (!isListenerEnabled()) {
            refreshStatus("\n❌ Bildirim erişimi kapalı — üstteki düğmeden aç.")
            return
        }
        val svc = ArchiveNotificationListener.instance
        if (svc == null) {
            refreshStatus("\n⚠️ Dinleyici ayarlarda açık ama bağlı değil. Ayarlardan kapatıp tekrar aç, sonra dene.")
            return
        }
        try {
            val actives = svc.activeNotifications
                .filter { it.packageName == "com.instagram.android" }
                .filter { (it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) == 0 }
            if (actives.isEmpty()) {
                refreshStatus("\n⚠️ Şu an aktif Instagram bildirimi yok. Başka hesaptan kendine DM at, bildirim düşünce tekrar bas. (Sohbet açıkken bildirim düşmeyebilir.)")
                return
            }
            val found = actives.flatMap { svc.parseAllForTest(it) }
            if (found.isEmpty()) {
                refreshStatus("\n⚠️ Instagram bildirimi var ama mesaj metni çözülemedi (fotoğraf bildirimi olabilir?).")
                return
            }
            ArchiveStore.enqueue(this, found)
            val lines = found.take(10).joinToString("\n") {
                "• ${it.optString("sender_name")}: ${it.optString("text")}"
            }
            refreshStatus("\n✅ GERÇEK TEST OK — ${found.size} mesaj çözüldü:\n$lines\n(Sunucuya gönderildi/kuyruğa alındı; motorda search ile bak.)")
        } catch (e: Exception) {
            refreshStatus("\n❌ Tarama hatası: ${e.message}")
        }
    }

    private fun refreshStatus(extra: String = "") {
        if (::statusView.isInitialized) statusView.text = statusText(extra)
    }

    /** Gömülü test: sahte olayı kuyruğa+sunucuya aynen gerçek mesaj yolundan gönderir. */
    private fun runSelfTest() {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Europe/Istanbul")
        }
        val ev = JSONObject().apply {
            put("source", "self-test")
            put("chat_name", "TEST - kendini test")
            put("sender_name", "Test")
            put("text", "uygulama icinden kendini test mesaji - " + fmt.format(Date()))
            put("timestamp", fmt.format(Date()))
        }
        ArchiveStore.enqueue(this, listOf(ev), recordHistory = false)
        refreshStatus("\n⏳ Test mesajı gönderiliyor…")
        // flush arka planda; sonucu bir süre sonra kuyruk sayısına göre bildir
        main.postDelayed({
            val q = ArchiveStore.queueSize(this)
            val msg = if (q == 0) "\n✅ Test OK: mesaj sunucuya ulaştı (motorda search: TEST)"
                      else "\n⚠️ Test mesajı kuyrukta ($q): sunucu kapalı olabilir, motoru başlatıp tekrar dene."
            refreshStatus(msg)
        }, 2500)
    }
}
