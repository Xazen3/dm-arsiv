# DM Arşiv — Android yakalayıcı kurulumu

Bu uygulama Instagram şifreni **istemez**. Android'in "Bildirim erişimi" izniyle,
telefonuna düşen Instagram DM bildirimlerindeki gönderen/metin/zamanı
yerel arşiv motoruna (`arsiv.mjs`) iletir.

## 1) Motoru çalıştır
Bilgisayarda / Termux'ta:

```bash
node arsiv.mjs serve 8787
```

Varsayılan adres: `http://127.0.0.1:8787/ingest`
(telefon ile aynı cihazda Termux çalışıyorsa bu yeterli; ayrı bilgisayardaysa
uygulamada `http://<bilgisayar-ip>:8787/ingest` yaz.)

## 2) Uygulamayı derle — en hafifi: bulut (SDK indirme derdin yok)

**Seçenek A — GitHub Actions (önerilen, yerelde ~0 GB):**
1. `instagram-arsiv/` klasörünü bir GitHub reposuna pushla (kökte `.github/workflows/build-apk.yml` var).
2. Actions sekmesinde "APK derle" çalışır; bitince `dm-arsiv-debug-apk` artifact'ından APK'yı indir.
3. Telefona kur → uygulamayı aç → **"Kendini test et"** düğmesine bas
   (dinleyici durumunu + sunucuya sahte mesajın ulaşıp ulaşmadığını gösterir).

**Seçenek B — Kendi bilgisayarında Android Studio:**
`android-app/` klasörünü Android Studio ile aç → Run.
(Studio kurulumu ~1.5 GB, SDK ile ~8 GB disk ister; emulator gerekmez.)

**Seçenek C — Docker (bilgisayarda):**
Minimal bir SDK imajı sıkıştırılmış ~0.5-1.8 GB; şişkin "her şey dahil" imajlar 5.5 GB'a kadar çıkar.
Emulator sistem imajı (~2 GB) bu iş için gereksiz — gerçek telefon var.

> Not: Geliştirme kum havuzu aarch64 (Java/Docker yok) olduğu için derleme
> GitHub Actions'ta yapıldı ve başarılı APK artifact'ı üretildi.
> **Gerçek cihaz testi yapılmadı** — cihaz testi, APK kurulunca uygulamadaki
> "Kendini test et" ve "GERÇEK TEST: aktif Instagram bildirimlerini tara" ile yapılacak.

## 3) Telefonda izinler
1. Uygulamayı aç → **"Bildirim erişimi ayarlarını aç"** → "DM Arşiv"i aç.
2. Instagram ayarlarında bildirim önizlemesinin mesaj metnini gösterdiğinden emin ol
   ("sessiz modda gizle" gibi seçenekler metni kaldırırsa yakalama da olmaz).
3. Pil optimizasyonu → bu uygulamayı **kısıtlamasız** yap (yoksa Android uygulamayı durdurur).

## 4) Test
- Bir arkadaşın sana yazsın, sen Instagram'ı **açma**, bildirimi bekle.
- Motorda: `node arsiv.mjs stats` ve `node arsiv.mjs search <kelime>`
- Sunucu kapalıysa mesajlar uygulamanın özel alanında kuyruğa girer,
  motor açılınca otomatik gönderilir (çift kayıt çekirdekte engellenir).

## Köprü (uzaktan kontrol) — uygulama ↔ motor
Uygulama, motor adresine 15 sn'de bir durum gönderir (`POST /bridge/status`)
ve bekleyen komutları alır. Motor tarafında komut bırakmak:
```bash
node arsiv.mjs serve 8787                      # motoru çalıştır
node arsiv.mjs bridge-send ping                # komut: ping | get_status | scan_notifications | self_test
node arsiv.mjs bridge-status                   # cihaz durumu + son komut sonuçları
```
- `scan_notifications`: telefon şu an asılı Instagram bildirimlerini tarar (GERÇEK TEST ile aynı).
- `get_status`: dinleyici açık/bağlı mı, Instagram kurulu mu, kaç mesaj yakalandı, son mesajlar.
- Telefonun motor adresi uygulamadaki "Motor sunucusu" kartındandır; aynı Wi-Fi şart
  (veya Termux ile aynı cihazda `127.0.0.1`). Bulut üzerinden uzaktan kontrol bu haliyle yok.
- İsteğe bağlı güvenlik: motorda `BRIDGE_TOKEN=...` env'i set et, aynı token'ı
  uygulamada "Köprü token'ı"na yaz. Set etmezsen köprü LAN'da açık kalır — güvenmediğin ağda kullanma.

## Medya yakalama (v0.2)
- Uygulamada **"📷 Bildirim medyası yakalamayı aç/kapat"** düğmesi var (varsayılan açık).
- Bildirim küçük resim/ek taşırsa bayt telefona (`filesDir/medya/`) ve motora
  (`sohbetler/<kişi>/medya/`) kaydedilir; `.txt`'e `📷image:<sha8>` düşer,
  `stats` çıktısında medya sayısı görünür.
- Bayt bildirimde yoksa (tek bakışlıkta tipik) dosya gelmez ama olay
  `[tek bakışlık medya olabilir]` + `missing-bytes` iziyle arşivlenir.
- Köprüden `node arsiv.mjs bridge-send scan_media` ile aktif bildirimleri aynı
  medya hattıyla taratabilirsin.

## Bilinen sınırlar (dürüst liste)
- Sohbet **ekranda açıkken** gelen mesaj için bildirim düşmeyebilir → yakalanmaz.
- Sessize alınmış sohbet / gizli önizleme → yakalanmaz.
- Fotoğraf bildirimi genelde dosyanın kendisini içermez; sistem dosyayı verirse işlenir,
  vermezse sadece metin kayda geçer. Gelen küçük resim orijinal kalitede değildir.
- **Tek bakışlık (view-once) medya bypass edilmez.** Yakalanamayan yakalanamaz.
  (İzlerken kaydetme = Kademe 1 tasarımı PLAN.md'de, kodlanmadı.)
- Vanish mode (kaybolan mesaj) bildirim davranışı Instagram sürümüne göre değişir.
- İzin açılmadan **önceki** mesajlar geriye dönük gelmez.
