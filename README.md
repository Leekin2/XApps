# XApps for HyperOS

**XGoogle, XSecurity, XAod and XNotify in one app and one root module, for Xiaomi HyperOS.**

[Türkçe aşağıda](#türkçe)

<p align="center"><img src="assets/xapps-overview-en.jpg" alt="XApps 1.0.9 Overview" width="680"></p>

## What is inside

| Part | What it does |
|---|---|
| **XGoogle** | Google Assistant / Gemini on the power key, Circle to Search, screen-off hardware DSP Hey Google, Google Photos unlimited backup & device spoofing, Gemini file uploads on China ROMs, Lens, live translate, Wallet, Passkey, Android Auto, GMS China restriction removal and more |
| **XSecurity** | Backup Calling (Cross-SIM Wi-Fi Calling), Anti-Peep privacy protection, Live Network Speed indicator, Bubbles for all apps, 2-column plain sidebar with quick tools, 3D home screen cube, Security app unlocks, Game Turbo & live Qualcomm GPP Super Resolution / Frame Insertion, Video toolbox extras, Core Patch, battery health, VoLTE / VoNR icons, Find Device fix and system tweaks |
| **XAod** | Lock screen glass kits (date, weather, alarm, battery, UV, air quality, steps, earbuds/device battery) and Always-on Display controls (grayscale AOD, lunar date, full-screen AOD, flagship effects, burn-in shift, edge glow, smart AOD and darkness timeout) |
| **XNotify** | Super Island live charging power and music spectrum bars, phone notifications on Xiaomi tablets, Xiaomi's inline reply box for every app, pop-up action spacing & reply padding, and particle clear animation |

Each part can be turned on or off on the XApps home screen. A part that is off is not loaded at all, so it costs nothing. Each part keeps its own settings screen.

## What's new in 1.0.9

- **XGoogle:** Unified Google Photos unlimited backup and device spoofing with per-feature toggles, folder backup support, Android 15–17 compatibility, and 11 languages; added a dedicated "Hey Google" hardware DSP toggle with reliable boot detection and foreground-safe refresh; fixed Gemini non-image file uploads on CN HyperOS; fixed Google Wallet lock-screen unlock flow, Passkey compatibility (#3), power-key Wallet on CN HyperOS 3 (#2), and LSPosed 2.x parasitic manager launching.
- **XSecurity & XAod:** Added Backup Calling (Cross-SIM Wi-Fi Calling, off by default), Anti-Peep privacy protection, Live Network Speed indicator, Bubbles for all apps, 2-column plain sidebar with 2×2 quick tools, 3D home screen cube effect, and live Video toolbox heads-up switching; improved Lock Screen Kits, Core Patch toggles, Daily Data Limit reset handling, and Always-on Display darkness timeout preservation.
- **XNotify:** Applied extra action-button spacing only to floating pop-up notifications, padded the inline reply box, and removed empty collapsed thumbnail strips (#1); secured local-network icon sync with authenticated tokens and package filtering, and improved Super Island charging power, music spectrum, particle clear, inline reply, and HyperOS Settings stability.
- **XApps & Module:** Eliminated all runtime bind-mounts in live game whitelist syncing, tightened internal provider and APK signature checks, improved backup/restore across rotation and per-switch rollback tracking, and added optional custom release signing support.

See the full [changelog](CHANGELOG.md).

## Find Device (Xiaomi Find Device fix)

Find your device with its street address, usually in 5–10 seconds, from **[i.mi.com/find](https://i.mi.com/find)** or your other Xiaomi devices. Works worldwide, including where stock Find Device shows "Unknown location". The switch is at the very top of XSecurity and is on by default.

- **Real address on the server:** the device's report now carries its street address, so the website and your other devices show it even while the app is closed.
- **Right location:** correct on devices without GPS too, such as tablets.
- **Right place on the map:** device icons and the blue dot no longer drift.
- **Alarm works:** remote commands work in every system language.
- **Route:** opens Google Maps directly. Without Google Maps, it asks which map app to open.
- **Google map (experimental, separate switch, off by default):** the map inside Find Device shows Google's map, without Baidu's labels and logo. It uses an unofficial Google address; if Google can't be reached, Baidu's map comes back.

The map inside the app is still Xiaomi's Baidu map. A device needs internet to send a new location, and Find Device must be on with your Xiaomi account. The address comes from the phone's geocoding service and goes to Xiaomi with the location it already reports. A tablet without GPS uses Wi-Fi location, so 10–30 m of drift is normal.

## Requirements

- Xiaomi HyperOS (China & Global ROM, Android 15–17)
- Root: KernelSU / SukiSU / Magisk / APatch
- LSPosed 1.x / 2.x (API 102)
- On newer KernelSU builds, a mount module such as Hybrid Mount for XGoogle's system parts
- For XGoogle: the Google app from the Play Store

## Installation

1. Download **XApps-x.y.z.zip** from the [latest release](https://github.com/Leekin2/XApps/releases/latest).
2. Install it as a module in KernelSU / SukiSU / Magisk / APatch.
3. Reboot.

That is all. The module installs the XApps app, enables it in LSPosed with its whole scope, and moves your settings over from the separate XGoogle, XSecurity, XAod and XNotify modules, which it then retires.

Only the APK installed? Enable XApps in LSPosed, tick the recommended apps, then install the root module from XApps → XGoogle.

The tablet needs XApps too for XNotify.

## Updating

Install the new zip over the old one (KernelSU shows updates itself), then reboot.

## Removing

Remove the **XApps** module in your root manager and reboot. The app goes with it, and the power key, navigation handle, and restored system preferences go back to their previous values.

## License

AGPL-3.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Not affiliated with Xiaomi or Google.

---

## Türkçe

**XGoogle, XSecurity, XAod ve XNotify tek uygulama ve tek root modülünde, Xiaomi HyperOS için.**

<p align="center"><img src="assets/xapps-overview-tr.jpg" alt="XApps 1.0.9 Özellikler" width="680"></p>

| Bölüm | Ne yapar |
|---|---|
| **XGoogle** | Güç tuşunda Google Asistan / Gemini, Daire Çizerek Arama, ekran kapalı donanım DSP Hey Google, Google Fotoğraflar sınırsız yedekleme ve cihaz taklidi, Çin ROM'larında Gemini dosya yükleme, Lens, canlı çeviri, Wallet, Passkey, Android Auto, GMS Çin kısıtlamasının kaldırılması ve dahası |
| **XSecurity** | Yedek Arama (Çift SIM VoWiFi), Gözetleme Koruması (Anti-Peep), Canlı Ağ Hızı göstergesi, tüm uygulamalar için Baloncuklar, hızlı araçlı 2 sütunlu sade kenar çubuğu, 3B ana ekran küpü, Güvenlik uygulaması kilitleri, Oyun Turbo ve canlı Qualcomm GPP Süper Çözünürlük / Kare Ekleme, Video araç kutusu ekstraları, Core Patch, pil sağlığı, VoLTE / VoNR simgeleri, Cihazı Bul düzeltmesi ve sistem ayarları |
| **XAod** | Kilit ekranı cam kitleri (tarih, hava durumu, alarm, pil, UV, hava kalitesi, adım, kulaklık/cihaz pili) ve Her Zaman Açık Ekran (AOD) kontrolleri (gri tonlama, ay takvimi, tam ekran AOD, amiral gemisi efektleri, yanma önleyici kaydırma, kenar parlaması, akıllı AOD ve karanlıkta kapanma) |
| **XNotify** | Süper Ada canlı şarj gücü ve müzik spektrum çubukları, Xiaomi tablete telefon bildirimleri, her uygulamaya Xiaomi satır içi yanıt kutusu, açılır bildirim aksiyon boşluğu ve yanıt kutusu kenar boşluğu, parçacık temizleme animasyonu |

Her bölüm XApps ana ekranından açılıp kapanır. Kapalı bölüm hiç yüklenmez. Her bölümün kendi ayar ekranı vardır.

### 1.0.9'da yeni

- **XGoogle:** Google Fotoğraflar sınırsız yedekleme ve cihaz taklidi özellik bazlı anahtarlar, klasör yedekleme, Android 15–17 uyumluluğu ve 11 dil desteğiyle birleştirildi; kararlı açılış algılamalı ve aktif oturumları kesmeyen "Hey Google" donanım DSP anahtarı eklendi; Çin HyperOS'ta Gemini'ye resim dışı dosya yükleme sorunu çözüldü; kilit ekranı Google Wallet akışı, Passkey uyumluluğu (#3), Çin HyperOS 3'te güç tuşuyla Wallet (#2) ve LSPosed 2.x parazit yöneticisi açılışı düzeltildi.
- **XSecurity ve XAod:** Yedek Arama (Çift SIM VoWiFi, varsayılan kapalı), Gözetleme Koruması (Anti-Peep), Canlı Ağ Hızı göstergesi, tüm uygulamalar için Baloncuklar, 2×2 hızlı araçlı 2 sütunlu sade kenar çubuğu, 3B ana ekran küpü ve canlı Video araç kutusu üst bildirim geçişi eklendi; kilit ekranı kitleri, Core Patch anahtarları, Günlük Veri Limiti sıfırlama ve AOD karanlıkta kapanma süresi iyileştirildi.
- **XNotify:** Ekstra aksiyon düğmesi boşluğu artık yalnızca açılır (yüzen) bildirimlere uygulanıyor, satır içi yanıt kutusuna kenar boşluğu eklendi ve daraltılmış bildirimlerdeki boş küçük resim şeritleri kaldırıldı (#1); yerel ağ simge aktarımı kimlik doğrulamalı belirteç ve paket filtresiyle güvenceye alındı, Süper Ada şarj gücü, müzik spektrumu, parçacık temizleme, satır içi yanıt ve HyperOS Ayarlar kararlılığı iyileştirildi.
- **XApps ve Modül:** Canlı oyun beyaz listesi eşitlemesindeki tüm çalışma zamanı bind-mount işlemleri kaldırıldı, modül içi sağlayıcı ve APK imza doğrulaması sıkılaştırıldı, döndürmede ayar geri yükleme, anahtar bazlı geri alma takibi ve isteğe bağlı özel sürüm imzalama desteği eklendi.

Tüm ayrıntılar için [değişiklik notuna](CHANGELOG.md) bakın.

### Cihazı Bul (Xiaomi Cihazı Bul düzeltmesi)

Cihazınızı **[i.mi.com/find](https://i.mi.com/find)** adresinden veya diğer Xiaomi cihazlarınızdan genelde 5–10 saniyede, açık adresiyle bulun. Dünyanın her yerinde çalışır, normal Cihazı Bul'un "Bilinmeyen konum" gösterdiği yerlerde de. Anahtar XSecurity'nin en üstünde ve varsayılan olarak açık.

- **Sunucuda gerçek adres:** cihazın raporu artık açık adresi de taşıyor. Uygulama kapalıyken bile site ve diğer cihazlarınız adresi gösterir.
- **Doğru konum:** tablet gibi GPS'i olmayan cihazlarda da konum doğru çıkar.
- **Haritada doğru yer:** cihaz simgeleri ve mavi nokta artık kaymaz.
- **Alarm çalışır:** uzaktan komutlar her sistem dilinde çalışır.
- **Rota:** doğrudan Google Haritalar'ı açar. Google Haritalar yoksa hangi harita uygulamasının açılacağını sorar.
- **Google haritası (deneysel, ayrı anahtar, varsayılan kapalı):** Cihazı Bul'un içindeki harita, Baidu'nun yazıları ve logosu olmadan Google haritasını gösterir. Resmî olmayan bir Google adresi kullanır; Google'a ulaşılamazsa Baidu haritası geri gelir.

Uygulamanın içindeki harita yine Xiaomi'nin Baidu haritasıdır. Yeni konum göndermek için cihazda internet gerekir, Cihazı Bul da Xiaomi hesabınızla açık olmalıdır. Adres telefonun adres hizmetinden alınır ve zaten bildirilen konumla birlikte Xiaomi'ye gider. GPS'i olmayan tablet Wi-Fi konumu kullanır, 10–30 metre sapma normaldir.

### Gereksinimler

- Xiaomi HyperOS (Çin ve Global ROM, Android 15–17)
- Root: KernelSU / SukiSU / Magisk / APatch
- LSPosed 1.x / 2.x (API 102)
- Yeni KernelSU sürümlerinde XGoogle'ın sistem parçaları için Hybrid Mount gibi bir mount modülü
- XGoogle için Play Store'dan Google uygulaması

### Kurulum

1. [Son sürümden](https://github.com/Leekin2/XApps/releases/latest) **XApps-x.y.z.zip** dosyasını indirin.
2. KernelSU / SukiSU / Magisk / APatch'te modül olarak kurun.
3. Yeniden başlatın.

Bu kadar. Modül XApps uygulamasını kurar, LSPosed'da kapsamıyla birlikte etkinleştirir, ayrı XGoogle, XSecurity, XAod ve XNotify modüllerinizin ayarlarını taşır ve onları devreden çıkarır.

Sadece APK mı kurdunuz? XApps'i LSPosed'da etkinleştirip önerilen uygulamaları işaretleyin, sonra root modülünü XApps → XGoogle'dan kurun.

XNotify için tablete de XApps kurulmalıdır.

### Güncelleme

Yeni zip'i eskisinin üzerine kurun (KernelSU güncellemeyi kendisi gösterir) ve yeniden başlatın.

### Kaldırma

Root yöneticisinde **XApps** modülünü kaldırıp yeniden başlatın. Uygulama da kaldırılır; güç tuşu, gezinme çubuğu ve sistem tercihleri önceki değerlerine döner.

### Lisans

AGPL-3.0, bkz. [LICENSE](LICENSE) ve [NOTICE](NOTICE). Xiaomi veya Google ile bağlantısı yoktur.
