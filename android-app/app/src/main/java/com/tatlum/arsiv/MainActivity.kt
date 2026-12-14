package com.tatlum.arsiv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var bridgeView: TextView
    private val main = Handler(Looper.getMainLooper())

    private val cIndigo = Color.parseColor("#4F46E5")
    private val cPink = Color.parseColor("#DB2777")
    private val cGreen = Color.parseColor("#059669")
    private val cAmber = Color.parseColor("#D97706")
    private val cSlate = Color.parseColor("#334155")
    private val cDark = Color.parseColor("#1E293B")
    private val cMuted = Color.parseColor("#64748B")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        fun pd(v: Float) = (v * dp).toInt()

        // Kök: kaydırılabilir dikey düzen
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pd(16f), pd(16f), pd(16f), pd(24f))
            setBackgroundColor(Color.parseColor("#F1F5F9"))
        }
        val scroll = ScrollView(this).apply { addView(root) }

        // --- Başlık bandı (gradyan) ---
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pd(20f), pd(22f), pd(20f), pd(22f))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(cIndigo, cPink)
            ).apply { cornerRadius = pd(18f).toFloat() }
        }
        header.addView(TextView(this).apply {
            text = "🌙 DM Arşiv"
            textSize = 26f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        header.addView(TextView(this).apply {
            text = "Instagram DM'lerini, silinseler bile, senin telefonunda saklar."
            textSize = 13f
            setTextColor(Color.parseColor("#E0E7FF"))
            setPadding(0, pd(4f), 0, 0)
        })
        root.addView(header)
        root.addView(spacer(pd(14f)))

        // --- Durum kartı ---
        root.addView(cardTitle("📊 Durum"))
        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(cDark)
            setBackgroundColor(Color.WHITE)
            setPadding(pd(16f), pd(14f), pd(16f), pd(14f))
            background = rounded(Color.WHITE, pd(14f))
            text = statusText()
        }
        root.addView(statusView)
        root.addView(spacer(pd(14f)))

        // --- Köprü kartı ---
        root.addView(cardTitle("🌉 Telefon ↔ Motor köprüsü"))
        bridgeView = TextView(this).apply {
            textSize = 13f
            setTextColor(cSlate)
            setPadding(pd(16f), pd(12f), pd(16f), pd(12f))
            background = rounded(Color.WHITE, pd(14f))
            text = bridgeText()
        }
        root.addView(bridgeView)
        root.addView(spacer(pd(8f)))
        root.addView(styledButton("🔄 Köprüyü şimdi sorgula", cIndigo) {
            refreshStatus("\n⏳ Köprü sorgulanıyor…")
            BridgeClient.heartbeatAsync(this@MainActivity) {
                main.post { refreshStatus() }
            }
        })
        root.addView(spacer(pd(14f)))

        // --- Bağlantı kartı ---
        root.addView(cardTitle("🔌 Motor sunucusu"))
        val connCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pd(16f), pd(12f), pd(16f), pd(16f))
            background = rounded(Color.WHITE, pd(14f))
        }
        connCard.addView(TextView(this).apply {
            text = "Motor adresi (aynı Wi-Fi'de bilgisayarının IP'si):\nör. http://192.168.1.20:8787/ingest"
            textSize = 12f
            setTextColor(cMuted)
        })
        val urlInput = EditText(this).apply {
            hint = ArchiveStore.DEFAULT_URL
            setText(ArchiveStore.serverUrl(this@MainActivity))
            setSingleLine(true)
            textSize = 13f
        }
        connCard.addView(urlInput)
        val tokenInput = EditText(this).apply {
            hint = "Köprü token'ı (opsiyonel, motorda BRIDGE_TOKEN ile aynı)"
            setText(ArchiveStore.bridgeToken(this@MainActivity))
            setSingleLine(true)
            textSize = 13f
        }
        connCard.addView(tokenInput)
        connCard.addView(styledButton("💾 Adresi + token'ı kaydet", cSlate) {
            ArchiveStore.setServerUrl(this@MainActivity, urlInput.text.toString().trim())
            ArchiveStore.setBridgeToken(this@MainActivity, tokenInput.text.toString().trim())
            BridgeClient.heartbeatAsync(this@MainActivity) { main.post { refreshStatus() } }
            refreshStatus("\n💾 Kaydedildi. Köprü sorgulanıyor…")
        })
        root.addView(connCard)
        root.addView(spacer(pd(14f)))

        // --- Testler ---
        root.addView(cardTitle("🧪 Testler"))
        root.addView(styledButton("🌙 Kendini test et (sahte mesaj)", cAmber) { runSelfTest() })
        root.addView(spacer(pd(8f)))
        root.addView(styledButton("🔍 GERÇEK TEST: aktif Instagram bildirimlerini tara", cPink) {
            runRealInstagramTest()
        })
        root.addView(spacer(pd(8f)))
        root.addView(styledButton("📷 Bildirim medyası yakalamayı aç/kapat", cGreen) {
            val now = !ArchiveStore.mediaEnabled(this)
            ArchiveStore.setMediaEnabled(this, now)
            refreshStatus("\n📷 Bildirim medyası yakalama: " + (if (now) "AÇIK ✅" else "KAPALI ⛔"))
        })
        root.addView(spacer(pd(14f)))

        // --- Kısayollar ---
        root.addView(cardTitle("⚙️ Ayarlar & kısayollar"))
        root.addView(styledButton("🔔 Bildirim erişimi ayarlarını aç", cIndigo) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        root.addView(spacer(pd(8f)))
        root.addView(styledButton("📸 Instagram'ı aç", cGreen) {
            val launch = packageManager.getLaunchIntentForPackage("com.instagram.android")
            if (launch != null) startActivity(launch)
            else refreshStatus("\n❌ Instagram kurulu görünmüyor (com.instagram.android)")
        })
        root.addView(spacer(pd(18f)))

        // --- Bilgi ---
        root.addView(TextView(this).apply {
            text = """
                Nasıl çalışıyor?
                • Bildirim erişimini açınca Instagram bildirimleri arka planda otomatik yakalanır.
                • Mesajlar kuyruğa girer; motor (node arsiv.mjs serve) açıksa ona, değilse açılınca gönderilir.
                • Köprü: motorda "bridge-send scan_notifications" yazarsan bu telefon uzaktan tarama yapar, sonucu bridge-status ile görürsün.
                • GERÇEK TEST için başka hesaptan kendine DM at, bildirim düşünce düğmeye bas.

                📷 Medya: Instagram bildirimin içinde küçük resim/ek taşırsa aynen saklanır + motora gönderilir (sohbetler/<kişi>/medya/). Bayt bildirimde yoksa dosya gelmez; "tek bakışlık olabilir" diye işaretli yer tutucu kayda geçer — tek bakışlık medyanın kilidi kırılmaz.
                Sınırlar: eski mesajlar çekilemez; sohbet açıkken/sessizdeyken bildirim düşmezse yakalanmaz.
            """.trimIndent()
            textSize = 12f
            setTextColor(cMuted)
            setLineSpacing(0f, 1.25f)
        })

        setContentView(scroll)
        BridgeClient.start(this)
    }

    override fun onResume() {
        super.onResume()
        if (::statusView.isInitialized) refreshStatus()
    }

    // ---------- yardımcı görünüm kurucu ----------
    private fun spacer(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, h) }

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
            setStroke((1 * resources.displayMetrics.density).toInt(), Color.parseColor("#E2E8F0"))
        }

    private fun cardTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(cDark)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 0, 0, (6 * resources.displayMetrics.density).toInt())
    }

    private fun styledButton(text: String, color: Int, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            this.text = text
            this.textSize = 14f
            setTextColor(Color.WHITE)
            setAllCaps(false)
            setPadding(pd(dp, 14f), pd(dp, 12f), pd(dp, 14f), pd(dp, 12f))
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = pd(dp, 12f).toFloat()
            }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun pd(dp: Float, v: Float) = (v * dp).toInt()

    // ---------- durum metinleri ----------
    private fun bridgeText(): String {
        val info = ArchiveStore.lastBridgeInfo(this)
        val base = BridgeClient.bridgeBase(this)
        val tokenVar = if (ArchiveStore.bridgeToken(this).isBlank()) "yok (açık LAN kabul edilir)"
                       else "ayarlı ✅"
        val last = when {
            info.isBlank() -> "henüz denenmedi — \"Köprüyü şimdi sorgula\"ya bas"
            info.startsWith("ok:") -> {
                val ts = info.removePrefix("ok:").substringBefore(":")
                val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
                "✅ Motora ulaşılıyor (son: ${fmt.format(Date(ts.toLongOrNull() ?: 0L))})"
            }
            else -> "❌ Motora ulaşılamıyor — motoru başlat (" + "node arsiv.mjs serve 8787) ve adresi kontrol et"
        }
        return "Köprü adresi: $base\nToken: $tokenVar\nSon kalp atışı: $last\n" +
            "Komutlar motordan: bridge-send <ping|get_status|scan_notifications|self_test>"
    }

    private fun statusText(extra: String = ""): String {
        val listener = if (BridgeClient.isListenerEnabled(this)) "✅ Bildirim dinleyici açık" else "❌ Bildirim dinleyici KAPALI"
        val connected = ArchiveNotificationListener.instance != null
        val insta = if (BridgeClient.isInstagramInstalled(this)) "✅ Instagram kurulu" else "❌ Instagram YOK"
        val server = ArchiveStore.serverUrl(this)
        val queued = ArchiveStore.queueSize(this)
        val captured = ArchiveStore.capturedCount(this)
        val recent = ArchiveStore.recentCaptured(this, 5)
        val recentTxt = if (recent.isEmpty()) "(henüz gerçek mesaj yakalanmadı)"
                        else recent.joinToString("\n")
        val mediaOn = ArchiveStore.mediaEnabled(this)
        val mediaN = ArchiveStore.mediaCount(this)
        return "$listener\n" +
            "Dinleyici bağlı: ${if (connected) "✅ evet" else "❌ hayır"}\n" +
            "$insta\n" +
            "Motor: $server\n" +
            "Kuyruktaki mesaj: $queued\n" +
            "Yakalanan gerçek mesaj: $captured\n" +
            "📷 Medya yakalama: ${if (mediaOn) "✅ açık" else "⛔ kapalı"} | telefonda saklanan medya: $mediaN\n\n" +
            "Son yakalananlar:\n$recentTxt$extra"
    }

    private fun refreshStatus(extra: String = "") {
        if (::statusView.isInitialized) statusView.text = statusText(extra)
        if (::bridgeView.isInitialized) bridgeView.text = bridgeText()
    }

    /** GERÇEK TEST: aktif bildirimleri tara (BridgeClient ile aynı mantık). */
    private fun runRealInstagramTest() {
        val scan = BridgeClient.scanActiveNotifications(this)
        if (!scan.optBoolean("ok")) {
            val err = scan.optString("error")
            val msg = when (err) {
                "instagram_yok" -> "\n❌ Instagram kurulu değil — önce Instagram'ı kur/giriş yap."
                "dinleyici_kapali" -> "\n❌ Bildirim erişimi kapalı — üstteki düğmeden aç."
                "dinleyici_bagli_degil" -> "\n⚠️ Dinleyici açık ama bağlı değil. Ayarlardan kapatıp tekrar aç."
                else -> "\n❌ Tarama hatası: $err"
            }
            refreshStatus(msg)
            return
        }
        val found = scan.optInt("found")
        if (found == 0) {
            refreshStatus("\n⚠️ Şu an aktif Instagram bildirimi yok. Başka hesaptan kendine DM at, bildirim düşünce tekrar bas.")
            return
        }
        val items = scan.optJSONArray("messages") ?: org.json.JSONArray()
        val lines = (0 until items.length()).joinToString("\n") { i ->
            val o: JSONObject = items.optJSONObject(i) ?: JSONObject()
            "• ${o.optString("sender")}: ${o.optString("text")}"
        }
        refreshStatus("\n✅ GERÇEK TEST OK — $found mesaj çözüldü:\n$lines")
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
        main.postDelayed({
            val q = ArchiveStore.queueSize(this)
            val msg = if (q == 0) "\n✅ Test OK: mesaj sunucuya ulaştı (motorda search: TEST)"
                      else "\n⚠️ Test mesajı kuyrukta ($q): sunucu kapalı olabilir, motoru başlatıp tekrar dene."
            refreshStatus(msg)
        }, 2500)
    }
}
