# XApps for HyperOS

**XGoogle, XSecurity, XAod and XNotify in one app and one root module, for Xiaomi HyperOS.**

[![GitHub Sponsors](https://img.shields.io/badge/GitHub_Sponsors-EA4AAA?logo=githubsponsors&logoColor=white)](https://github.com/sponsors/Leekin2)
[![Buy Me a Coffee](https://img.shields.io/badge/Buy_Me_a_Coffee-FFDD00?logo=buymeacoffee&logoColor=black)](https://buymeacoffee.com/leekin)

[Türkçe aşağıda](#türkçe)

<p align="center"><img src="assets/xapps-overview-en.jpg" alt="XApps 1.0.10 Overview" width="680"></p>

## What is inside

| Part | What it does |
|---|---|
| **XGoogle** | Google Assistant / Gemini on the power key, Circle to Search, screen-off hardware DSP Hey Google with call/Bluetooth protection, Google Text-to-Speech routing, Google Photos unlimited backup & device spoofing, Gemini file uploads on China ROMs, Lens, live translate, Wallet, Passkey, Android Auto, GMS China restriction removal and more |
| **XSecurity** | Backup Calling (Cross-SIM Wi-Fi Calling), Anti-Peep privacy protection, Live Network Speed indicator, Network Acceleration for all apps with search, Xiaomi Backup search, Home screen Google search, Night Eye Protection, Bubbles for all apps, 2-column plain sidebar with quick tools, 3D home screen cube, Security app unlocks, Game Turbo & Qualcomm GPP Super Resolution / Frame Interpolation, Video toolbox extras, Core Patch, battery health, VoLTE / VoNR icons, Find Device fix and system tweaks |
| **XAod** | Lock screen glass kits (date, weather, alarm, battery, UV, air quality, steps with Global Mi Fitness hardware sensor bridge, earbuds/device battery) and Always-on Display controls (grayscale AOD, lunar date, full-screen AOD, flagship effects, burn-in shift, edge glow, smart AOD and darkness timeout) |
| **XNotify** | Super Island live charging power and rebuilt real-time music spectrum sync, phone notifications on Xiaomi tablets, Xiaomi's inline reply box for every app, pop-up action spacing & reply padding, and particle clear animation |

Each part can be turned on or off on the XApps home screen, alongside a built-in **FreePPS** fast-charging toggle right next to the title. A part that is off is not loaded at all, so it costs nothing. Each part keeps its own settings screen, and Xiaomi / Redmi / POCO tablets automatically hide hardware-unsupported options while phones keep the full feature set.

## What's new in 1.0.10

- **Build 157:** Donation options moved to their own page, now with card and GitHub Sponsors. Updating from build 152 or older no longer leaves old audio files in the meta-overlayfs mount module, which could keep Chrome and Edge crashing (#6). Uninstalling takes the Android Auto role back only if XApps gave it (idea by xrh0905, #10).
- **Build 156:** Fixed "Hey Google" going silent with the screen off on Android 17 phones such as the Xiaomi 17 Pro Max. Builds 154 and 155 took away an audio file that the phone needs again whenever its audio service restarts.
- **Build 155:** Full screen AOD stays off on phones it could put into a boot loop before HyperOS 4 (#9). The store chooser opens the store you pick and leaves Xiaomi's own parts alone. Chat bubbles for all apps work again on Android 14 and later, for apps whose small window is pinned to the screen edge.
- **Build 154, new:** Screen recorder: 120 FPS, pause/resume, drawing, hidden status bar and notifications. Lock screen and AOD kits can be resized and moved, with a separate layout per clock style. Google Live Caption. A window that explains FreePPS before turning it on.
- **Build 154, fixed:** Battery use and heat, the mounts behind Chrome/Edge crashes with some mount modules, the audio file mount that Duck Detector reported as a mount leak on Android 17, the daily mobile data limit, Circle to Search vibration, notification buttons, Google Photos crashes, and several compatibility issues from HyperOS 2 to 4.1.
- **XApps & Module:** Added built-in **FreePPS** fast-charging unlock with a live on/off toggle next to the XApps title; added automatic Xiaomi / Redmi / POCO tablet detection and 2-column tablet layouts while keeping phones completely unfiltered; expanded HyperOS 4.1 (Android 17), EEA Global, Xiaomi 18 Pro Max, and Xiaomi Pad 9 Pro Max compatibility (with XRING and MediaTek hardware protection); added GitHub/Telegram links and bundled license notices in the ZIP.
- **XGoogle:** Added **Google Text-to-Speech (TTS)** routing; added call/Bluetooth audio protection for hardware "Hey Google"; fixed lock-screen power-key Google Wallet launching, Lock Screen Lens Talk, Quick Share chooser handling, Passkey multi-user/EEA support, and critical Google Photos Video Boost / cache / Storage Reclaim / Safe Mode issues.
- **XSecurity & XAod:** Added **Network Acceleration for all apps + search**, **Xiaomi Backup search**, **Home screen Google search**, and **Night Eye Protection**; improved Game Turbo / Smart Frame Rate stability and XRING/MediaTek safety; fixed 5G SA **VoNR** vs **HD+** icons (including EEA Global and HyperOS 4.1), Enhanced Keyboard on Global/tablets, Android 17 Flagship mode, EEA Theme verification, and **AOD hardware step counter** support for Global Play Store Mi Fitness across reboots and midnight rollovers.
- **XNotify:** Rebuilt **Music Island** live audio sync (true silence/mute idle state, silent intro/buffering and Bluetooth/USB output recovery, live album-art colors); reduced Charging Island UI overhead, fixed HyperOS Settings third-party keyboard crash, expanded HyperOS 4.0/4.1 Distributed Files and tablet remote-control support, and fixed Turkish character search.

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

## Support

XApps is free. If it helps you, you can support me. It is entirely optional.

<a href="https://github.com/sponsors/Leekin2"><img src="https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white" alt="Sponsor on GitHub" height="28"></a> <a href="https://buymeacoffee.com/leekin"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me a Coffee" height="28"></a>

## License

AGPL-3.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Not affiliated with Xiaomi or Google.

---

## Türkçe

**XGoogle, XSecurity, XAod ve XNotify tek uygulama ve tek root modülünde, Xiaomi HyperOS için.**

<p align="center"><img src="assets/xapps-overview-tr.jpg" alt="XApps 1.0.10 Özellikler" width="680"></p>

| Bölüm | Ne yapar |
|---|---|
| **XGoogle** | Güç tuşunda Google Asistan / Gemini, Daire Çizerek Arama, arama/Bluetooth korumalı ekran kapalı donanım DSP Hey Google, Google Metin Okuma (TTS), Google Fotoğraflar sınırsız yedekleme ve cihaz taklidi, Çin ROM'larında Gemini dosya yükleme, Lens, canlı çeviri, Wallet, Passkey, Android Auto, GMS Çin kısıtlamasının kaldırılması ve dahası |
| **XSecurity** | Yedek Arama (Çift SIM VoWiFi), Gözetleme Koruması (Anti-Peep), Canlı Ağ Hızı göstergesi, tüm uygulamalar için Ağ Hızlandırma + arama, Xiaomi Yedekleme içi arama, Ana Ekrandan Google Arama, Gece Göz Koruması, tüm uygulamalar için Baloncuklar, hızlı araçlı 2 sütunlu sade kenar çubuğu, 3B ana ekran küpü, Güvenlik uygulaması kilit açmaları, Oyun Turbo ve Qualcomm GPP Süper Çözünürlük / Kare Ekleme, Video araç kutusu ekstraları, Core Patch, pil sağlığı, VoLTE / VoNR simgeleri, Cihazı Bul düzeltmesi ve sistem ayarları |
| **XAod** | Kilit ekranı cam kitleri (tarih, hava durumu, alarm, pil, UV, hava kalitesi, Global Mi Fitness uyumlu donanım adım sayacı, kulaklık/cihaz pili) ve Her Zaman Açık Ekran (AOD) kontrolleri (gri tonlama, ay takvimi, tam ekran AOD, amiral gemisi efektleri, yanma önleyici kaydırma, kenar parlaması, akıllı AOD ve karanlıkta kapanma) |
| **XNotify** | Süper Ada canlı şarj gücü ve yenilenmiş gerçek zamanlı müzik spektrum çubukları, Xiaomi tablete telefon bildirimleri, her uygulamaya Xiaomi satır içi yanıt kutusu, açılır bildirim aksiyon boşluğu ve yanıt kutusu kenar boşluğu, parçacık temizleme animasyonu |

Her bölüm XApps ana ekranından açılıp kapanır; başlığın hemen sağında yerleşik **FreePPS** hızlı şarj anahtarı bulunur. Kapalı bölüm hiç yüklenmez. Her bölümün kendi ayar ekranı vardır; Xiaomi, Redmi ve POCO tabletler donanımsız seçenekleri otomatik gizlerken telefonlar tüm özellikleri eksiksiz alır.

### 1.0.10'da yeni

- **Derleme 157:** Bağış seçenekleri kendi sayfasına taşındı; kart ve GitHub Sponsors eklendi. 152 ve öncesinden güncellerken meta-overlayfs bağlama modülünde eski ses dosyaları artık kalmıyor; bunlar Chrome ve Edge çökmelerini (#6) sürdürebiliyordu. XApps kaldırılırken Android Auto rolü yalnız XApps verdiyse geri alınıyor (fikir: xrh0905, #10).
- **Derleme 156:** Xiaomi 17 Pro Max gibi Android 17 telefonlarda ekran kapalıyken "Hey Google"ın susması düzeltildi. 154 ve 155, ses servisi her yeniden başladığında gereken bir ses dosyasını kaldırıyordu.
- **Derleme 155:** Tam ekran AOD, HyperOS 4'ten önce açılış döngüsüne sokabildiği telefonlarda kapalı kalıyor (#9). Mağaza seçicide seçtiğin mağaza açılıyor, Xiaomi'nin kendi parçalarına karışmıyor. Tüm uygulamalar için sohbet balonları Android 14 ve sonrasında yeniden çalışıyor (küçük penceresi ekran kenarına yaslı uygulamalarda).
- **Derleme 154, yeni:** Ekran kaydedicide 120 FPS, duraklat/devam, çizim, durum çubuğunu ve bildirimleri gizleme. Kilit ekranı ve AOD kitleri büyütülüp taşınabiliyor, her saat stiline ayrı düzen. Google Canlı Altyazı. FreePPS açılmadan önce ne işe yaradığını anlatan pencere.
- **Derleme 154, düzeltilen:** Pil tüketimi ve ısınma, bazı mount modüllerinde Chrome/Edge çökmesine yol açan bağlamalar, Android 17'de Duck Detector'ın gösterdiği ses dosyası bağlaması (mount leak), günlük mobil veri sınırı, Daire Çizerek Arama titreşimi, bildirim düğmeleri, Google Fotoğraflar çökmeleri ve HyperOS 2–4.1 arasındaki çeşitli uyumluluk hataları.
- **XApps ve Modül:** Başlığın hemen yanında canlı aç/kapa düğmesiyle yerleşik **FreePPS** hızlı şarj eklendi; Xiaomi / Redmi / POCO tabletler için otomatik uyumluluk ve 2 sütunlu düzen eklendi (telefonlarda sıfır filtreleme); HyperOS 4.1 (Android 17), EEA Global, Xiaomi 18 Pro Max ve Xiaomi Pad 9 Pro Max uyumu (XRING/MediaTek korumalarıyla) genişletildi; ana ekrana GitHub/Telegram bağlantıları ve ZIP içine lisans dosyaları eklendi.
- **XGoogle:** **Google Metin Okuma (TTS)** yönlendirmesi ve donanım "Hey Google" için telefon/Bluetooth arama koruması eklendi; kilit ekranında güç tuşuyla Google Cüzdan açma, kilit ekranı Lens Talk, Quick Share, çoklu kullanıcı/Global Passkey ve Google Fotoğraflar Video Boost / önbellek / depolama açma / Güvenli Mod sorunları giderildi.
- **XSecurity ve XAod:** **Tüm uygulamalar için Ağ Hızlandırma + arama**, **Xiaomi Yedekleme içi arama**, **Ana Ekrandan Google Arama** ve **Gece Göz Koruması** eklendi; Oyun Turbo ve Akıllı Çerçeve Oranı kararlılığı artırıldı; 5G SA **VoNR** / **HD+** simgeleri (Global/EEA ve HyperOS 4.1 dahil), Global/tablet Gelişmiş Klavye, Android 17 Amiral Gemisi modu, EEA Tema doğrulaması ve Global Mi Fitness ile çalışan **donanım AOD adım sayacı** düzeltildi.
- **XNotify:** **Müzik Adası** canlı ses senkronizasyonu baştan yenilendi (sessizde sahte dalga yok, sessiz giriş/tamponlama ve Bluetooth/USB geçişinde donmama, canlı kapak renkleri); Şarj Adası takılmaları, 3. parti klavyede Ayarlar çökmesi, HyperOS 4.0/4.1 Dağıtık Dosyalar / tablet uzaktan kontrol ve Türkçe karakter araması düzeltildi.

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

### Destek ol

XApps ücretsizdir. İşinize yaradıysa bana destek olabilirsiniz, tamamen isteğe bağlıdır.

<a href="https://github.com/sponsors/Leekin2"><img src="https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white" alt="Sponsor on GitHub" height="28"></a> <a href="https://buymeacoffee.com/leekin"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me a Coffee" height="28"></a>

### Lisans

AGPL-3.0, bkz. [LICENSE](LICENSE) ve [NOTICE](NOTICE). Xiaomi veya Google ile bağlantısı yoktur.
