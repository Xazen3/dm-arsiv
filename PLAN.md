# Instagram Mesaj Arşivi — Goal / Mimar / Araştırma / Plan

## 1. Goal (hedef)

Instagram DM'lerini **geldiği anda** kendi cihazında/sunucunda saklamak.

- Kimden geldiği + sohbet adı + kesin zaman (Europe/Istanbul)
- Kronolojik, düz metin (okunabilir .txt) + veritabanı (SQLite)
- Sohbet adına göre otomatik klasör
- Karşı taraf mesajı sonradan silerse (unsend) **yereldeki kopya silinmez**,
  sadece `remote_missing / deleted_remote` olarak işaretlenir
- Fotoğraf/video eki, URL hâlâ geçerliyken anında indirilirse saklanır

Gerçekçi sınır: **İlk yakalamadan önce silinen mesaj hiçbir yöntemle geri gelmez.**
Sistem “silme engelleme” değil, “o andan sonra silinse bile elimizde kalsın” arşividir.

## 2. Araştırma sonuçları (doğrulanmış)

### A) Resmi Meta Instagram Messaging Webhook'u — en temiz yol, ama herkes için değil
- Sadece **Instagram Professional (Business/Creator)** hesabına gelen mesajlar için.
- Meta uygulaması + izinler (`instagram_business_manage_messages` vb.) + yayınlanmış uygulama gerekir.
- Webhook `messages` alanı: metin, ek (`attachments[].payload.url`), hikâye yanıtı,
  **mesaj silinince `is_deleted: true`**, kendi gönderdiğimizde `is_echo` gönderir.
- Meta açıkça diyor: geçmiş webhook verisi sorgulanamaz, **payload'ı geldiği anda sakla**.
- **Kaybolan medya (tek bakış / replay) resmi webhook'ta desteklenmez.**

Kaynak: developers.facebook.com/docs/business-messaging/instagram-messaging/webhooks

### B) Android NotificationListenerService — kişisel hesap için en pratik anında yakalama
- Telefona gelen Instagram bildirimi, `MessagingStyle` içinde gönderen + metin + zaman taşır.
- Bildirim her yeni mesajda güncellenir; “kaç mesaj loglandı” sayacı ile sadece yenileri ayıklanır.
- Yazı o anda yerelde SQLite'a düşer; kişi sonra unsend yapsa bile kopya kalır.
- Sınırlar:
  - Soğbet ekranda açıkken / sessize alınmışken / önizleme gizliyken bildirim gelmeyebilir.
  - Fotoğraf bildirimi genelde sadece “fotoğraf gönderdi” yazar; dosyanın kendisi gelmez.
  - İzin verilmeden önceki mesajlar asla geri gelmez.
- Şifre gerekmez, Instagram hesabına giriş yapmaz, ban riski yok. Dezavantajı: sadece kendi telefonunda çalışır.

### C) Resmi olmayan kütüphane (instagrapi vb.) — polling, riskli
- Webhook yok (deneysel MQTT var), genelde 30-120 sn'de bir yoklama.
- Oturum/şifre isteyen akışlar challenge, rate-limit, hesap kısıtlama riski taşır.
- Avantajı: normal kişisel hesaptaki eski/sıradan medya URL'lerine erişebilir.
- Bu yüzden varsayılan planda **kullanmıyoruz**; istersen sonradan “senkron kapatıcı” olarak eklenir.

## 3. Mimar (önerilen hibrit)

```
[Yakalama katmanı]                 [Arşiv çekirdeği - BU PROJE]
 1) Android bildirim dinleyici  ->   \
 2) Resmi webhook (varsa)       ->    >  Ortak olay formatı (JSON)
 3) Periyodik senkron (opsiyonel) ->  /
                                        |
              SQLite (append-only) -----+
              - conversations           |
              - messages (hash zinciri) |
              - media                   |
              - sync_runs               |
                                        |
              Düz metin çıktısı         |
              <SohbetAdi-gap/AA-GG-T.txt+
                                        |
              Medya klasörü             |
              <SohbetAdi/…/medya/… ------+
```

### Ortak olay formatı (her kaynak bunu üretir)
```json
{
  "source": "notification|webhook|poll",
  "platform_message_id": "opsiyonel-123",
  "chat_id": "opsiyonel",
  "chat_name": "Elif Y.",
  "sender_name": "Elif Y.",
  "sender_id": "opsiyonel",
  "text": "uyuyor musun",
  "timestamp": "2026-12-13T23:41:05+03:00",
  "media": [{"kind":"image","url":"https://…"}]
}
```

### Veri modeli
- `conversations`: chat_id/isim, klasör adı, ilk/son mesaj zamanı
- `messages`: platform_id, gönderen, metin, zaman, kaynak, ham JSON,
  `remote_missing` (uzaktan kayboldu mu), `deleted_remote_at`, `row_hash`, `prev_hash`
- `media`: tür, uzak URL, yerel yol, SHA-256, indirme durumu
- Çift kayıt engelleme: önce `platform_message_id`, yoksa
  `SHA256(sohbet|gönderen|zaman|metin)` dedup hash'i
- Hash zinciri: her satır bir öncekine bağlı; sonradan kurcalanırsa fark edilir

### Klasörleme
```
instagram-arsiv/
  veri/instagram_arsiv.db
  sohbetler/
    elif-y-a1b2c3/
      2026-12-13.txt      <- düz kelime kronolojisi
      medya/2026-…jpg     <- inmişse (hash'li ad)
```

### Silme tespiti
- Yerel satır **asla silinmez**.
- Senkron anında uzakta olmayan `platform_message_id` -> `remote_missing=1`
- Resmi webhook'ta `is_deleted:true` gelirse aynı işaret anında atılır.

### Fotoğraflar
- Normal fotoğraf/video: ek URL'si yakalama anında saklanır/indirlir.
  URL'ler süreli olduğu için “sonra bakayım” olmaz, anında indirmek gerekir.
- Tek bakışlık / kaybolan medya: **bypass yok.** Instagram bunu bilerek desteklemez;
  bildirimde sadece yer tutucu görünürse sistem “medya (tek bakışlık olabilir)” yazar.

### Tek-gönderimlik medya özelliği — kademe tasarımı (2026-12-14)
- **Kademe 0 — Bildirimde ne varsa o (KODLANDI, v0.2):**
  `MediaCapture.kt` her Instagram bildiriminden bayt çıkarır: BigPicture/`EXTRA_PICTURE`
  bitmap'i ve MessagingStyle ekleri (`dataUri`). Bayt telefonda `filesDir/medya/<sha16>`
  olarak saklanır, olayla birlikte base64+sha256 gönderilir; motor `saveInlineMedia`
  ile sihirli-bayt kontrolünden geçirip `sohbetler/<konusma>/medya/` altına yazar,
  `.txt`'e `📷image:<sha8>` notu düşer. Bayt yoksa dosyayı uydurmaz: olay
  `[tek bakışlık medya olabilir]` + `media.status=missing-bytes` + `ephemeral=1` olarak
  arşivlenir, yani **iz kalır, dosya yok** — dürüst kayıt.
  Metinsiz mesajlar eskiden atlanıyordu; artık medya/şüphe varsa yer tutucuyla geçiyor.
  Küçük resim = çoğunlukla düşük çözünürlük önizlemedir, orijinal dosya değildir.
- **Kademe 1 — Kullanıcı izlerken kaydet (TASARIM, kodlanmadı):**
  Kullanıcı tek bakışlık fotoğrafı Instagram'da açtığı anda, önceden verdiği tek-seferlik
  MediaProjection izniyle ekran kaydı → video dosyası → aynı medya hattından arşiv.
  Her oturumda Android izin penceresi çıkar; Instagram kaybolan medya ekran
  görüntüsünü karşıya bildirebilir. İstekte kodlanırsa opt-in + görünür kayıt
  göstergesi şart. Kanıt/taciz kaydı gibi meşru kullanım da bu kademede.
- **Reddedilenler:** Instagram önbellek kazıma, süreli CDN URL'si yakalama,
  hook/Frida ile kilit kırma — kırılgan, hesap riski, "bypass yok" kararına aykırı.

## 4. Plan

### Faz 0 — Karar (30 dk)
- Telefon bildirim dinleyici yeterli mi, yoksa Professional hesaba geçiş var mı?
- Arşiv sadece telefonda mı, yedekli mi? (öneri: yerelde + şifreli yedek)

### Faz 1 — Çekirdek (hazır, bu klasör)
- SQLite + dedup + hash zinciri + kişi klasörü + günlük .txt
- Uzaktan silindi işaretleme, arama komutu
- Örnek olaylarla test

### Faz 2 — Android yakalayıcı (KAYNAK HAZIR)
- `android-app/` altında Kotlin uygulama: NotificationListenerService (sadece `com.instagram.android`)
- MessagingStyle'dan yeni mesajları ayıkla (bildirim başına loglanan-sayacı ile tekrar yok)
  -> `POST /ingest` ile çekirdeğe gönder, sunucu yoksa `arsiv_queue.jsonl` kuyruğuna al
- Bildirim önizlemesi açık olmalı; sohbet açıkken kaçırma riski notu
- Durum: kaynak yazıldı, bu ortamda Android SDK olmadığı için APK derlenemedi.
  İlk derleme Android Studio ile, kurulum adımları: `android-app/KURULUM.md`

### Faz 3 — (İsteğe bağlı) Resmi webhook
- Professional hesap + Meta uygulaması + HTTPS endpoint
- İmza doğrulama (`X-Hub-Signature-256`), aynı çekirdeğe yaz

### Faz 4 — Güvenlik ve yedek
- Veritabanını cihazda şifrele (Android Keystore anahtarı / SQLCipher)
- Buluta düz yükleme YOK; şifreli ZIP yedeği
- Arama ekranı: kişi / tarih / kelime

## 5. Dürüst risk listesi
1. Yakalanmadan silinen mesaj kurtarılamaz.
2. Bildirim yolu: sohbet açıkken/sessizken kaçırma olabilir.
3. Resmi yol: kişisel hesapta çalışmaz, Professional + uygulama onayı ister.
4. Resmi olmayan yol: hesap güvenliği riski.
5. Bu arşiv senin telefonunda kalmalı; arkadaşlarının mesajlarını paylaşma.
