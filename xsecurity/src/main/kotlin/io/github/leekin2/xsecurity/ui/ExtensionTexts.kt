package io.github.leekin2.xsecurity.ui

import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xsecurity.Features as F

/** Descriptions distinguish master settings from active sessions and granted permissions. */
/** Key of the "choose apps" row under the background clipboard switch. */
const val PICK_CLIPBOARD = "clipboard_pick_apps"
const val OPEN_EXTEND_UNLOCK = "open_extend_unlock"
const val OPEN_KITS = "open_kits"
const val PICK_CHARGE_LIMIT = "pick_charge_limit"
const val PICK_VIDEO_HEADSUP = "pick_video_headsup"
const val PICK_AOD_TIMEOUT = "pick_aod_timeout"
const val PICK_AOD_CUTOFF = "pick_aod_cutoff"
const val PICK_AOD_BURNIN = "pick_aod_burnin"
const val PICK_AOD_GLOW = "pick_aod_glow"
const val PICK_AOD_POSITION = "pick_aod_position"
const val PICK_AOD_KITS_Y = "pick_aod_kits_y"
const val PICK_AOD_PERF = "pick_aod_perf"
const val PICK_AOD_STATE = "pick_aod_state"
const val PICK_AOD_SONG = "pick_aod_song"
const val EXTEND_UNLOCK_FAILED = "extend_unlock_failed"
const val OPEN_POWERKEEPER_MENU = "open_powerkeeper_menu"
const val POWERKEEPER_MENU_FAILED = "powerkeeper_menu_failed"

internal fun extensionLines(language: AppLanguage): Map<String, Line> = when (language) {
    AppLanguage.TR -> mapOf(
        OPEN_KITS to Line("Kitleri düzenle", "Kit ekleyin, kaldırın, sıralayın; AOD'de ve bildirim varken nasıl görüneceğini seçin"),
        OPEN_POWERKEEPER_MENU to Line("PowerKeeper gizli menüsünü aç", "Çevirici kodu olmadan bulut ayarları sayfasını doğrudan açar (root gerekir)"),
        POWERKEEPER_MENU_FAILED to Line("PowerKeeper gizli menüsü açılamadı. Root izni gerekir.", ""),
        F.SIM_MENUS to Line("SIM ayarları: VoLTE, VoWiFi, 5G SA ve VoNR menüleri", "SIM kartı ayarlarındaki gizli Xiaomi/operatör menülerini açar: VoLTE, Wi-Fi araması ağ tercihi, 5G SA (Bağımsız 5G / çift SIM SA), VoNR (5G araması), 5G anahtarı, tercih edilen ağ türü, 5G taşıyıcı birleştirme (NR-CA), 2G anahtarı ve tercih edilen ağlar (UPLMN). Yeniden başlatınca kaybolmaz. LSPosed’de Telefon (com.android.phone) kapsamını seçip cihazı yeniden başlatın"),
        F.BACKUP_CALLING to Line("Yedek Arama (Cross-SIM VoWiFi)", "Wi-Fi yokken bir SIM’in Wi-Fi Araması/IMS bağlantısını diğer SIM’in mobil verisi üzerinden yönlendirmek için operatör yapılandırmasını açar. LSPosed’de Telefon (com.android.phone) kapsamını seçip yeniden başlatın"),
        F.IMS_ICONS to Line("Global VoLTE / VoNR simgeleri", "Çin ROM’da durum çubuğunda global ROM’daki gibi orijinal Vo LTE / Vo NR simgesini gösterir. Simge yalnızca gerçek IMS kaydı varken görünür. LSPosed’de Sistem Arayüzü kapsamını seçip Sistem Arayüzünü yeniden başlatın"),
        F.CLIPBOARD_WHITELIST to Line("Arka planda pano okuma (beyaz liste)", "Yalnızca seçtiğiniz uygulamalar arka planda panoyu okuyabilir; diğerleri normal kuralda kalır. System Framework kapsamı ve yeniden başlatma gerekir"),
        PICK_CLIPBOARD to Line("Uygulamaları seç", "Panoyu arka planda okuyabilecek uygulamalar"),
        PICK_CHARGE_LIMIT to Line("Şarjı durdur", "Pil koruması ve akıllı şarj bu seviyede durur"),
        PICK_VIDEO_HEADSUP to Line("Engelleme modu", "Video araç kutusunda tek dokunuşla da değiştirilebilir"),
        PICK_AOD_TIMEOUT to Line("Gizleme süresi", ""),
        PICK_AOD_CUTOFF to Line("Bu seviyenin altında", ""),
        PICK_AOD_BURNIN to Line("Kaydırma aralığı", ""),
        PICK_AOD_GLOW to Line("Işık rengi", ""),
        PICK_AOD_POSITION to Line("Alttan uzaklık", "AOD şarj ve çalan şarkı satırının alttan yüksekliği"),
        PICK_AOD_KITS_Y to Line("Widget dikey konumu", "AOD ve kilit ekranı kitlerinin ekrandaki dikey yüksekliği"),
        PICK_AOD_PERF to Line("Performans", ""),
        PICK_AOD_STATE to Line("Ekran durumu", ""),
        PICK_AOD_SONG to Line("Stil", ""),
        F.APPLIST_UPLOAD_OFF to Line("Yüklü uygulama listesi yüklenmesini engelle", "Güvenlik bileşeni (Guard Provider) yüklü uygulama listenizi Xiaomi sunucusuna otomatik göndermez"),
        F.POWER_SAVE_REFRESH to Line("Pil tasarrufunda yenileme hızını koru", "Pil tasarrufunun 60 Hz sınırını kaldırır; seçtiğiniz hız ve termal sınırlar korunur. System Framework kapsamı ve yeniden başlatma gerekir; pil tüketimi artabilir"),
        F.POWER_SAVE_BRIGHTNESS to Line("Pil tasarrufunda parlaklığı koru", "Pil tasarrufunun parlaklık azaltmasını engeller. System Framework kapsamı ve yeniden başlatma gerekir; sıcaklık koruması değişmez"),
        F.GAME_KEEP_ENABLED to Line("Oyun Turbo anahtarını açık tut", "Oyun Turbo'nun ana aç/kapat ayarı açık kalır. Oyun oturumunu sürekli açık tutmaz ve oyun içi özel ayarları kilitlemez"),
        F.NET_APP_CONTROLS to Line("Uygulama ağ kontrollerini genişlet", "Güvenlik → Veri kullanımı ekranında uygun sistem uygulamalarına Wi-Fi ve arka plan ağ kontrolleri ekler. Kurallarınızı buradan siz seçersiniz"),
        F.NET_ACCEL_ALL_APPS to Line("Ağ hızlandırma uygulama kısıtını kaldır", "Ayarlar → WLAN → Ağ hızlandırma ekranındaki beyaz liste kısıtını kaldırır; internet erişimi olan tüm yüklü uygulamaları seçebilirsiniz. LSPosed'da Ayarlar (com.android.settings) kapsamını işaretleyin"),
        F.ENHANCED_KEYBOARD to Line("Gelişmiş klavye araç çubuğu", "Xiaomi'nin klavye alt çubuğunu (pano, sık kullanılanlar, klavye değiştirici) Gboard dahil tüm klavyelere açar; alt boşluk hatasını düzeltir. LSPosed'da klavye uygulamanızı (ör. Gboard) işaretleyip klavyeyi yeniden başlatın"),
        F.PANEL_GLASS_BLUR to Line("Oyun ve video araç kutusu cam bulanıklığı", "Oyun Turbo ve Video araç kutusu panellerinde düz arka plan yerine buzlu cam bulanıklığı uygular"),
        F.DAILY_DATA_LIMIT to Line("Uygulama başına günlük mobil veri kotası", "Uygulama bilgisi ekranına günlük mobil veri sınırı (MB, bildir veya gece yarısına kadar engelle) ve gelişmiş 2 saatlik veri istatistiği ekler"),
        F.SIDEBAR_GRID to Line("İki sütunlu kenar çubuğu ve 2×2 araçlar", "Kenar çubuğunu iki sütunlu ızgaraya genişletir, üst kısma 2×2 cam araç satırı (ekran görüntüsü, kayıt, pano, Circle to Search) ekler ve düzenleyicide 20 yuva açar"),
        F.NET_LIVE_SPEED to Line("Veri kullanımında canlı ağ hızı", "Güvenlik → Veri kullanımı üst kartında her saniye güncellenen anlık indirme/yükleme (↓ / ↑) hızı gösterir"),
        F.BUBBLES_ALL_APPS to Line("Sohbet balonları tüm uygulamalar", "Küçük penceresi ekran kenarına yaslanan her uygulamanın yeni mesajı balon olarak çıkar; normalde yalnızca Xiaomi’nin listesindeki birkaç uygulamada olur. Çin ROM’u ve yeniden başlatma gerekir"),
        F.SEC_HOME_CUBE to Line("Güvenlik ana ekranı 3B küp ve cam kartlar", "Güvenlik ana sayfasındaki arka plan videosunu puana göre renklenen dönen 3B küp ile değiştirir ve kartlara ince cam kenarlık ekler"),
        F.ANTI_PEEP to Line("Ön kamera ile gözetleme koruması", "Donanım AON sensörü olmayan cihazlarda Güvenlik uygulamasının gözetleme korumasını ön kamera ve yerel yüz kaydıyla çalıştırır (ekran açıkken ön kamerayı aralıklı kullanır; pil tüketimini artırır)"),
        F.SCREENSHOT_MAX_QUALITY to Line("Ekran görüntüsü maksimum kalite (%100)", "Ham ve düzenlenmiş ekran görüntülerini bulanık JPEG sıkıştırması olmadan %100 kalitede kaydeder. LSPosed'da Ekran Görüntüsü (com.miui.screenshot) kapsamını işaretleyin"),
        F.SCREENSHOT_NO_CROP_LIMIT to Line("Ekran görüntüsü kırpma sınırını kaldır", "Ekran görüntüsü kırpma kutusundaki minimum boyut sınırını kaldırır. LSPosed'da Ekran Görüntüsü (com.miui.screenshot) kapsamını işaretleyin"),
        F.GALLERY_EDITOR_UNLOCK to Line("Xiaomi amiral gemisi modu (Kamera hariç)", "Cihazın tamamını taklit etmeden Galeri, Galeri Düzenleyici, Notlar, HyperAI (AICR), Ses Kaydedici, Temalar ve diğer Xiaomi uygulamalarına HyperOS sürümüne uygun amiral gemisi kimliği ve HyperAI özellikleri kazandırır (tablet/katlanabilir form faktörünü korur); Kamera, Güvenlik/GPU profilleri, OTA ve Sistem Çerçevesi dokunulmaz. İlgili uygulamaları LSPosed'da işaretleyin"),
        F.HOME_SEARCH_GOOGLE to Line("Başlatıcı arama çubuğunda Google Arama", "HyperOS başlatıcısındaki dock üstü arama hapına dokununca Mi Arama yerine Google Arama açılır; Mi Arama dondurulmuş olsa da çalışır. System Framework ve Başlatıcı kapsamı ile yeniden başlatma gerekir"),
        F.BACKUP_SEARCH to Line("Yedekleme uygulamasında arama çubuğu", "Xiaomi Yedekleme ve Geri Yükleme seçim ekranlarının üstüne arama çubuğu ekler; uygulamaları ad veya paket adına göre seçiminizi kaybetmeden filtreleyebilirsiniz. LSPosed'da Yedekleme (com.miui.backup) kapsamını işaretleyin"),
        F.NIGHT_EYE_PROTECTION to Line("Gece göz koruması (ekran uyanma yumuşatma)", "HyperOS 4.1'deki gece ekran uyanma yumuşatma (Night Eye Protection) ayarını ve çerçeve desteğini açar. LSPosed'de System Framework ve Ayarlar kapsamını seçip yeniden başlatın"),
        F.REC_PAUSE to Line("Duraklat ve devam et", "Süper Ada'ya ve kayıt penceresine duraklat düğmesi ekler; duraklatılan bölüm videoya girmez. LSPosed'da Ekran Kaydedici'yi (com.miui.screenrecorder) işaretleyin"),
        F.REC_FPS_120 to Line("120 fps kayıt", "120 Hz ekranlarda kaydedicinin kare hızı listesine 120 fps ekler; seçimi kaydedici ayarlarından yapın. Dosya büyür, cihaz ısınabilir. LSPosed'da Ekran Kaydedici'yi (com.miui.screenrecorder) işaretleyin"),
        F.REC_DRAW to Line("Kayıtta ekrana çizim", "Kayıt sırasında küçük bir panel açar; çizim videoda görünür, panel görünmez. LSPosed'da Ekran Kaydedici'yi (com.miui.screenrecorder) işaretleyin"),
        F.REC_HIDE_STATUS_BAR to Line("Durum çubuğunu videoda gizle", "Kayıt sürerken durum çubuğu ve Süper Ada ekranda kalır, videoda ve o sırada alınan ekran görüntüsünde çıkmaz. Değişiklik için System UI'yi veya telefonu yeniden başlatın. LSPosed'da Ekran Kaydedici'yi (com.miui.screenrecorder) ve Sistem Arayüzü'nü işaretleyin"),
        F.REC_HIDE_NOTIFICATIONS to Line("Bildirimleri videoda gizle", "Açılan bildirimler, Süper Ada, bildirim paneli, kontrol merkezi ve kilit ekranı videoda ve o sırada alınan ekran görüntüsünde çıkmaz. Değişiklik için System UI'yi veya telefonu yeniden başlatın. LSPosed'da Ekran Kaydedici'yi (com.miui.screenrecorder) ve Sistem Arayüzü'nü işaretleyin"),
    )
    AppLanguage.EN -> mapOf(
        OPEN_KITS to Line("Edit kits", "Add, remove and order the kits; choose how they show on the AOD and with notifications"),
        OPEN_POWERKEEPER_MENU to Line("Open PowerKeeper hidden menu", "Opens the cloud settings page directly without dialing a code (root required)"),
        POWERKEEPER_MENU_FAILED to Line("Could not open the PowerKeeper hidden menu. Root access is required.", ""),
        F.SIM_MENUS to Line("SIM settings: VoLTE, VoWiFi, 5G SA & VoNR menus", "Unlocks Xiaomi’s hidden SIM and 5G carrier menus: VoLTE, Wi-Fi calling preference, 5G SA (Standalone & dual-SIM SA), VoNR, 5G toggle, preferred network type, 5G carrier aggregation (NR-CA), 2G toggle, and preferred networks (UPLMN). Persists across reboots. Select Phone (com.android.phone) scope in LSPosed and reboot"),
        F.BACKUP_CALLING to Line("Backup Calling (Cross-SIM VoWiFi)", "Unlocks carrier config and platform support so one SIM’s Wi-Fi Calling / IMS can route over the other SIM’s mobile data when Wi-Fi is unavailable. Select Phone (com.android.phone) scope in LSPosed and reboot"),
        F.IMS_ICONS to Line("Global VoLTE / VoNR icons", "Shows the global ROM’s original Vo LTE / Vo NR status bar icon on a China ROM. It appears only while IMS is really registered. Select System UI scope in LSPosed and restart System UI"),
        F.CLIPBOARD_WHITELIST to Line("Background clipboard read (allow list)", "Only the apps you pick can read the clipboard in the background; all others keep the normal rule. Requires System Framework scope and reboot"),
        PICK_CLIPBOARD to Line("Choose apps", "Apps that may read the clipboard in the background"),
        PICK_CHARGE_LIMIT to Line("Stop charging at", "Battery protection and smart charging stop at this level"),
        PICK_VIDEO_HEADSUP to Line("Blocking mode", "Can also be cycled directly from the Video Toolbox"),
        PICK_AOD_TIMEOUT to Line("Hide after", ""),
        PICK_AOD_CUTOFF to Line("Below", ""),
        PICK_AOD_BURNIN to Line("Move every", ""),
        PICK_AOD_GLOW to Line("Glow colour", ""),
        PICK_AOD_POSITION to Line("Distance from the bottom", "Height of AOD charging and now playing from the bottom"),
        PICK_AOD_KITS_Y to Line("Widget vertical position", "Vertical height of AOD and lock screen kits"),
        PICK_AOD_PERF to Line("Performance", ""),
        PICK_AOD_STATE to Line("Screen state", ""),
        PICK_AOD_SONG to Line("Style", ""),
        F.APPLIST_UPLOAD_OFF to Line("Block installed app list upload", "The security component (Guard Provider) no longer sends your installed app list to Xiaomi automatically"),
        F.POWER_SAVE_REFRESH to Line("Keep refresh rate in Battery Saver", "Removes Battery Saver's 60 Hz cap; respects your selected rate and thermal limits. Requires System Framework scope and reboot; may use more battery"),
        F.POWER_SAVE_BRIGHTNESS to Line("Keep brightness in Battery Saver", "Prevents Battery Saver dimming. Requires System Framework scope and reboot; thermal protection is unchanged"),
        F.GAME_KEEP_ENABLED to Line("Keep Game Turbo enabled", "Keeps the master switch on. Does not force an active game session or lock individual game settings"),
        F.NET_APP_CONTROLS to Line("Extend per-app network controls", "Adds Wi-Fi and background network controls for eligible system apps in Security → Data usage. You choose the rules there"),
        F.NET_ACCEL_ALL_APPS to Line("Remove restrictions of network acceleration apps", "Removes Xiaomi's whitelist in Settings → WLAN → Network acceleration so every installed app with internet access can be accelerated. Select Settings (com.android.settings) scope in LSPosed"),
        F.ENHANCED_KEYBOARD to Line("Enhanced keyboard toolbar", "Unlocks Xiaomi's bottom keyboard bar (clipboard, phrases, keyboard switcher) for Gboard and other keyboards, with bottom-inset fix. Tick your keyboard app (e.g. Gboard) in LSPosed and restart the keyboard"),
        F.PANEL_GLASS_BLUR to Line("Game & video toolbox glass blur", "Applies frosted glass blur to Game Turbo and Video Toolbox panels instead of an opaque background"),
        F.DAILY_DATA_LIMIT to Line("Per-app daily mobile data limit", "Adds a daily mobile data limit (MB, notify or restrict until midnight) to App info plus enhanced 2-hour data bucketing"),
        F.SIDEBAR_GRID to Line("Two-column sidebar & 2×2 quick tools", "Widens the sidebar into a 2-column grid with a 2×2 glass header (screenshot, screen record, clipboard, Circle to Search) and 20 editor slots"),
        F.NET_LIVE_SPEED to Line("Live network speed in Data usage", "Shows a live download/upload (↓ / ↑) speed pill updating every second inside Security → Data usage"),
        F.BUBBLES_ALL_APPS to Line("Chat bubbles for all apps", "New messages pop out as a bubble for any app whose small window is pinned to the screen edge, not only the few on Xiaomi’s list. Requires a China ROM and a restart"),
        F.SEC_HOME_CUBE to Line("Security home 3D cube & glass cards", "Replaces Security Center's home video with a spinning score-colored 3D cube and subtle glass card borders"),
        F.ANTI_PEEP to Line("Front-camera anti-peep protection", "Enables Security Center's anti-peep feature on devices without hardware AON using local front-camera face detection (polls the front camera periodically while active; increases battery usage)"),
        F.SCREENSHOT_MAX_QUALITY to Line("Maximum screenshot quality (100%)", "Saves raw and edited screenshots at 100% quality without muddy JPEG compression. Tick Screenshot (com.miui.screenshot) in LSPosed"),
        F.SCREENSHOT_NO_CROP_LIMIT to Line("Remove screenshot crop limit", "Removes the minimum size limit when cropping screenshots. Tick Screenshot (com.miui.screenshot) in LSPosed"),
        F.GALLERY_EDITOR_UNLOCK to Line("Xiaomi flagship mode (excluding Camera)", "Presents Gallery, Gallery Editor, Notes, HyperAI (AICR), Recorder, Themes and other Xiaomi apps with an Android/HyperOS-matched flagship identity and HyperAI support without spoofing your whole device (preserves tablet/foldable form factor); Camera, Security/GPU profiles, Updater and System Framework stay untouched. Tick target apps in LSPosed"),
        F.HOME_SEARCH_GOOGLE to Line("Google Search on launcher search pill", "Opens Google Search instead of Mi Search when tapping the search pill above the dock on HyperOS Launcher; works even when Mi Search is frozen. Requires System Framework and Launcher scope and reboot"),
        F.BACKUP_SEARCH to Line("Search bar in Xiaomi Backup", "Adds a search bar to Xiaomi Backup and Restore selection screens so you can filter apps by name or package name without losing your selection. Tick Backup (com.miui.backup) in LSPosed"),
        F.NIGHT_EYE_PROTECTION to Line("Night eye protection (soft wake brightness)", "Unlocks HyperOS 4.1's Night Eye Protection screen-wake dimming setting and framework support. Select System Framework and Settings scope in LSPosed, then reboot"),
        F.REC_PAUSE to Line("Pause and resume", "Adds a pause button to the Super Island and recording controls; paused segments are omitted from the video. Tick Screen Recorder (com.miui.screenrecorder) in LSPosed"),
        F.REC_FPS_120 to Line("120 fps recording", "Adds 120 fps to the recorder's frame rate list on 120 Hz displays; select it in recorder settings. Increases file size and heat. Tick Screen Recorder (com.miui.screenrecorder) in LSPosed"),
        F.REC_DRAW to Line("Draw on screen while recording", "Shows a small floating panel during recording; drawings appear in the video, the panel does not. Tick Screen Recorder (com.miui.screenrecorder) in LSPosed"),
        F.REC_HIDE_STATUS_BAR to Line("Hide status bar in video", "The status bar and Super Island stay on screen while recording, but do not appear in the video or screenshots taken during recording. Restart System UI or reboot to apply. Tick Screen Recorder (com.miui.screenrecorder) and System UI in LSPosed"),
        F.REC_HIDE_NOTIFICATIONS to Line("Hide notifications in video", "Pop-up notifications, Super Island, notification shade, Control Center and lock screen do not appear in the video or screenshots taken during recording. Restart System UI or reboot to apply. Tick Screen Recorder (com.miui.screenrecorder) and System UI in LSPosed"),
    )
    AppLanguage.RU -> mapOf(
        OPEN_KITS to Line("Изменить виджеты", "Добавляйте, удаляйте и упорядочивайте виджеты; настройте показ на AOD и при уведомлениях"),
        OPEN_POWERKEEPER_MENU to Line("Открыть скрытое меню PowerKeeper", "Открывает страницу облачных настроек напрямую без набора кода (нужен root)"),
        POWERKEEPER_MENU_FAILED to Line("Не удалось открыть скрытое меню PowerKeeper. Требуется root-доступ.", ""),
        F.SIM_MENUS to Line("Настройки SIM: VoLTE, VoWiFi, 5G SA и VoNR", "Открывает скрытые меню SIM и 5G в HyperOS: VoLTE, предпочтение Wi-Fi звонков, 5G SA (автономный 5G и 2-я SIM), VoNR, переключатель 5G, предпочтительный тип сети, агрегацию 5G (NR-CA), 2G и список UPLMN. Сохраняется после перезагрузки. Выберите Телефон (com.android.phone) в LSPosed и перезагрузите"),
        F.BACKUP_CALLING to Line("Резервные звонки (Cross-SIM VoWiFi)", "Открывает поддержку в конфигурации оператора, позволяя звонкам по Wi-Fi / IMS одной SIM работать через мобильные данные другой SIM при отсутствии Wi-Fi. Выберите Телефон (com.android.phone) в LSPosed и перезагрузите"),
        F.IMS_ICONS to Line("Значки VoLTE / VoNR как в Global", "Показывает в строке состояния оригинальный значок Vo LTE / Vo NR глобальной прошивки на китайской. Значок виден только при реальной регистрации IMS. Выберите System UI в LSPosed и перезапустите System UI"),
        F.CLIPBOARD_WHITELIST to Line("Чтение буфера обмена в фоне (список)", "Только выбранные вами приложения могут читать буфер обмена в фоне; остальные работают по обычному правилу. Нужны System Framework и перезагрузка"),
        PICK_CLIPBOARD to Line("Выбрать приложения", "Приложения, которым разрешено читать буфер обмена в фоне"),
        PICK_CHARGE_LIMIT to Line("Остановить зарядку на", "Защита батареи и умная зарядка останавливаются на этом уровне"),
        PICK_VIDEO_HEADSUP to Line("Режим блокировки", "Также можно переключать прямо в видеоинструментах"),
        PICK_AOD_TIMEOUT to Line("Скрыть через", ""),
        PICK_AOD_CUTOFF to Line("Ниже", ""),
        PICK_AOD_BURNIN to Line("Сдвиг каждые", ""),
        PICK_AOD_GLOW to Line("Цвет подсветки", ""),
        PICK_AOD_POSITION to Line("Отступ снизу", "Высота строки зарядки и музыки от нижнего края AOD"),
        PICK_AOD_KITS_Y to Line("Вертикальное положение виджетов", "Высота виджетов AOD и экрана блокировки"),
        PICK_AOD_PERF to Line("Производительность", ""),
        PICK_AOD_STATE to Line("Режим экрана", ""),
        PICK_AOD_SONG to Line("Стиль", ""),
        F.APPLIST_UPLOAD_OFF to Line("Не отправлять список установленных приложений", "Компонент безопасности (Guard Provider) больше не отправляет список ваших приложений на сервер Xiaomi"),
        F.POWER_SAVE_REFRESH to Line("Сохранять частоту при экономии заряда", "Убирает предел 60 Гц режима экономии, сохраняя выбранную частоту и тепловые ограничения. Нужны System Framework и перезагрузка; расход может вырасти"),
        F.POWER_SAVE_BRIGHTNESS to Line("Сохранять яркость при экономии заряда", "Убирает затемнение режима экономии. Нужны System Framework и перезагрузка; тепловая защита сохраняется"),
        F.GAME_KEEP_ENABLED to Line("Не отключать Game Turbo", "Главный переключатель остаётся включённым. Игровой сеанс не удерживается постоянно; настройки отдельных игр не блокируются"),
        F.NET_APP_CONTROLS to Line("Расширить сетевые настройки приложений", "Добавляет Wi-Fi и фоновую сеть для подходящих системных приложений в Безопасность → Трафик. Правила выбираете вы"),
        F.NET_ACCEL_ALL_APPS to Line("Снять ограничения приложений ускорения сети", "Убирает белый список в Настройки → WLAN → Ускорение сети, открывая выбор для всех установленных приложений с доступом в интернет. Выберите Настройки (com.android.settings) в LSPosed"),
        F.ENHANCED_KEYBOARD to Line("Расширенная панель клавиатуры", "Открывает нижнюю панель Xiaomi (буфер, фразы, переключение клавиатур) для Gboard и других клавиатур, исправляет отступ снизу. Выберите клавиатуру (напр. Gboard) в LSPosed и перезапустите её"),
        F.PANEL_GLASS_BLUR to Line("Стеклянное размытие панелей игр и видео", "Применяет матовое размытие стекла к панелям Game Turbo и видеоинструментов"),
        F.DAILY_DATA_LIMIT to Line("Дневной лимит мобильных данных на приложение", "Добавляет дневной лимит (МБ, уведомление или блокировка до полуночи) в сведения о приложении и 2-часовой подсчёт трафика"),
        F.SIDEBAR_GRID to Line("Боковая панель в 2 столбца и инструменты 2×2", "Расширяет боковую панель до 2 столбцов с шапкой 2×2 (скриншот, запись экрана, буфер, Circle to Search) и 20 слотами"),
        F.NET_LIVE_SPEED to Line("Живая скорость сети в Трафике", "Показывает текущую скорость загрузки/отдачи (↓ / ↑) каждую секунду на экране Безопасность → Трафик"),
        F.BUBBLES_ALL_APPS to Line("Пузыри чатов для всех приложений", "Новые сообщения появляются пузырём у любого приложения, чьё малое окно закреплено у края экрана, а не только у нескольких из списка Xiaomi. Нужны китайская прошивка и перезагрузка"),
        F.SEC_HOME_CUBE to Line("3D-куб и стеклянные карточки в Безопасности", "Заменяет видео на главном экране Безопасности вращающимся 3D-кубом цвета оценки и добавляет стеклянные рамки карточкам"),
        F.ANTI_PEEP to Line("Защита от подглядывания через фронтальную камеру", "Включает защиту от подглядывания на устройствах без датчика AON с локальным распознаванием лица (периодически использует фронтальную камеру; увеличивает расход батареи)"),
        F.SCREENSHOT_MAX_QUALITY to Line("Максимальное качество скриншотов (100%)", "Сохраняет обычные и отредактированные скриншоты в качестве 100% без размытия JPEG. Отметьте Скриншот (com.miui.screenshot) в LSPosed"),
        F.SCREENSHOT_NO_CROP_LIMIT to Line("Снять лимит обрезки скриншотов", "Убирает минимальный размер области при обрезке скриншотов. Отметьте Скриншот (com.miui.screenshot) в LSPosed"),
        F.GALLERY_EDITOR_UNLOCK to Line("Режим флагмана Xiaomi (кроме Камеры)", "Задаёт Галерее, Редактору, Заметкам, HyperAI (AICR), Диктофону, Темам и другим приложениям Xiaomi профиль флагмана под вашу версию HyperOS и поддержку HyperAI без подмены всей системы (сохраняя форм-фактор планшетов и складных устройств); Камера, профили Безопасности/GPU, Обновление и System Framework не затрагиваются. Отметьте нужные приложения в LSPosed"),
        F.HOME_SEARCH_GOOGLE to Line("Google Поиск на кнопке поиска лаунчера", "Открывает Google Поиск вместо Mi Поиска при нажатии на панель поиска над доком в лаунчере HyperOS; работает даже при замороженном Mi Поиске. Нужны System Framework, область лаунчера и перезагрузка"),
        F.BACKUP_SEARCH to Line("Строка поиска в Резервном копировании", "Добавляет строку поиска на экраны выбора в Резервном копировании и восстановлении Xiaomi для фильтрации приложений по названию или имени пакета без потери выбора. Отметьте Резервное копирование (com.miui.backup) в LSPosed"),
        F.NIGHT_EYE_PROTECTION to Line("Ночная защита глаз (мягкое пробуждение)", "Открывает настройку и системную поддержку ночной защиты глаз HyperOS 4.1 при пробуждении экрана. Выберите System Framework и Настройки в LSPosed и перезагрузите устройство"),
        F.REC_PAUSE to Line("Пауза и продолжение", "Добавляет кнопку паузы на Суперостров и в панель записи; приостановленные фрагменты не попадают в видео. Отметьте Запись экрана (com.miui.screenrecorder) в LSPosed"),
        F.REC_FPS_120 to Line("Запись в 120 fps", "Добавляет 120 fps в список частоты кадров на экранах 120 Гц; выберите в настройках записи. Файл станет больше, устройство может нагреваться. Отметьте Запись экрана (com.miui.screenrecorder) в LSPosed"),
        F.REC_DRAW to Line("Рисование на экране при записи", "Открывает компактную панель во время записи; рисунки видны на видео, сама панель скрыта. Отметьте Запись экрана (com.miui.screenrecorder) в LSPosed"),
        F.REC_HIDE_STATUS_BAR to Line("Скрыть строку состояния на видео", "Во время записи строка состояния и Суперостров остаются на экране, но не попадают в видео и снимки экрана в это время. Для применения перезапустите System UI или устройство. Отметьте Запись экрана (com.miui.screenrecorder) и System UI в LSPosed"),
        F.REC_HIDE_NOTIFICATIONS to Line("Скрыть уведомления на видео", "Всплывающие уведомления, Суперостров, шторка, Центр управления и экран блокировки не попадают в видео и снимки экрана во время записи. Для применения перезапустите System UI или устройство. Отметьте Запись экрана (com.miui.screenrecorder) и System UI в LSPosed"),
    )
    AppLanguage.ES -> mapOf(
        OPEN_KITS to Line("Editar kits", "Añade, quita y ordena los kits; elige cómo se ven en AOD y con notificaciones"),
        OPEN_POWERKEEPER_MENU to Line("Abrir menú oculto de PowerKeeper", "Abre directamente los ajustes en la nube sin marcar ningún código (requiere root)"),
        POWERKEEPER_MENU_FAILED to Line("No se pudo abrir el menú oculto de PowerKeeper. Se requiere acceso root.", ""),
        F.SIM_MENUS to Line("Ajustes SIM: VoLTE, VoWiFi, 5G SA y VoNR", "Desbloquea los menús ocultos de SIM y 5G de Xiaomi: VoLTE, preferencia de llamadas Wi-Fi, 5G SA (autónomo y doble SIM), VoNR, interruptor 5G, tipo de red preferido, agregación 5G (NR-CA), interruptor 2G y redes preferidas (UPLMN). Se mantiene tras reiniciar. Selecciona Teléfono (com.android.phone) en LSPosed y reinicia"),
        F.BACKUP_CALLING to Line("Llamadas de respaldo (Cross-SIM VoWiFi)", "Desbloquea la configuración de operador para que las llamadas Wi-Fi / IMS de una SIM usen los datos móviles de la otra SIM cuando no haya Wi-Fi. Selecciona Teléfono (com.android.phone) en LSPosed y reinicia"),
        F.IMS_ICONS to Line("Iconos VoLTE / VoNR globales", "Muestra en una ROM china el icono original Vo LTE / Vo NR de la ROM global. Solo aparece con un registro IMS real. Selecciona System UI en LSPosed y reinicia System UI"),
        F.CLIPBOARD_WHITELIST to Line("Leer portapapeles en segundo plano (lista)", "Solo las apps que elijas pueden leer el portapapeles en segundo plano; las demás siguen la regla normal. Requiere System Framework y reinicio"),
        PICK_CLIPBOARD to Line("Elegir apps", "Apps que pueden leer el portapapeles en segundo plano"),
        PICK_CHARGE_LIMIT to Line("Detener la carga en", "La protección de batería y la carga inteligente se detienen en este nivel"),
        PICK_VIDEO_HEADSUP to Line("Modo de bloqueo", "También se puede alternar desde la caja de herramientas de vídeo"),
        PICK_AOD_TIMEOUT to Line("Ocultar tras", ""),
        PICK_AOD_CUTOFF to Line("Por debajo de", ""),
        PICK_AOD_BURNIN to Line("Mover cada", ""),
        PICK_AOD_GLOW to Line("Color del brillo", ""),
        PICK_AOD_POSITION to Line("Distancia desde abajo", "Altura de la carga y música desde el borde inferior del AOD"),
        PICK_AOD_KITS_Y to Line("Posición vertical de widgets", "Altura vertical de los kits en AOD y pantalla de bloqueo"),
        PICK_AOD_PERF to Line("Rendimiento", ""),
        PICK_AOD_STATE to Line("Estado de pantalla", ""),
        PICK_AOD_SONG to Line("Estilo", ""),
        F.APPLIST_UPLOAD_OFF to Line("Impedir la subida de la lista de apps", "El componente de seguridad (Guard Provider) ya no envía automáticamente tu lista de apps a Xiaomi"),
        F.POWER_SAVE_REFRESH to Line("Mantener frecuencia con ahorro de batería", "Quita el límite de 60 Hz del ahorro; respeta la frecuencia elegida y los límites térmicos. Requiere System Framework y reinicio; puede gastar más batería"),
        F.POWER_SAVE_BRIGHTNESS to Line("Mantener brillo con ahorro de batería", "Evita la reducción de brillo del ahorro. Requiere System Framework y reinicio; conserva la protección térmica"),
        F.GAME_KEEP_ENABLED to Line("Mantener Game Turbo activado", "Mantiene encendido el interruptor principal. No fuerza una sesión de juego activa ni bloquea ajustes de cada juego"),
        F.NET_APP_CONTROLS to Line("Ampliar controles de red por aplicación", "Añade Wi-Fi y red en segundo plano para apps del sistema compatibles en Seguridad → Uso de datos. Tú eliges las reglas"),
        F.NET_ACCEL_ALL_APPS to Line("Quitar restricciones de apps de aceleración de red", "Elimina la lista blanca en Ajustes → WLAN → Aceleración de red para permitir todas las apps instaladas con acceso a internet. Selecciona Ajustes (com.android.settings) en LSPosed"),
        F.ENHANCED_KEYBOARD to Line("Barra de teclado mejorada", "Desbloquea la barra inferior de teclado de Xiaomi (portapapeles, frases, selector) para Gboard y otros teclados y corrige el margen inferior. Marca tu teclado (p. ej. Gboard) en LSPosed y reinicia el teclado"),
        F.PANEL_GLASS_BLUR to Line("Desenfoque de cristal en cajas de juego y vídeo", "Aplica desenfoque de cristal esmerilado a los paneles de Game Turbo y vídeo"),
        F.DAILY_DATA_LIMIT to Line("Límite diario de datos móviles por app", "Añade límite diario (MB, notificar o bloquear hasta medianoche) en Info de la app y cálculo mejorado por bloques de 2 h"),
        F.SIDEBAR_GRID to Line("Barra lateral de 2 columnas y herramientas 2×2", "Amplía la barra lateral a 2 columnas con cabecera de cristal 2×2 (captura, grabación, portapapeles, Circle to Search) y 20 huecos"),
        F.NET_LIVE_SPEED to Line("Velocidad de red en vivo en Uso de datos", "Muestra una píldora de velocidad de bajada/subida (↓ / ↑) cada segundo en Seguridad → Uso de datos"),
        F.BUBBLES_ALL_APPS to Line("Burbujas de chat para todas las apps", "Los mensajes nuevos salen como burbuja en cualquier app con su ventana pequeña fijada al borde de la pantalla, no solo en las pocas de la lista de Xiaomi. Requiere ROM china y reinicio"),
        F.SEC_HOME_CUBE to Line("Cubo 3D y tarjetas de cristal en Seguridad", "Sustituye el vídeo principal de Seguridad por un cubo 3D giratorio según la puntuación y bordes de cristal"),
        F.ANTI_PEEP to Line("Protección anti-espía con cámara frontal", "Activa la protección anti-espía en dispositivos sin sensor AON usando detección facial local con la cámara frontal (usa periódicamente la cámara frontal; aumenta el consumo de batería)"),
        F.SCREENSHOT_MAX_QUALITY to Line("Calidad máxima de capturas (100%)", "Guarda capturas originales y editadas al 100% sin compresión JPEG borrosa. Marca Captura de pantalla (com.miui.screenshot) en LSPosed"),
        F.SCREENSHOT_NO_CROP_LIMIT to Line("Quitar límite de recorte en capturas", "Elimina el tamaño mínimo al recortar capturas de pantalla. Marca Captura de pantalla (com.miui.screenshot) en LSPosed"),
        F.GALLERY_EDITOR_UNLOCK to Line("Modo insignia Xiaomi (sin Cámara)", "Presenta Galería, Editor, Notas, HyperAI (AICR), Grabadora, Temas y otras apps de Xiaomi con una identidad de gama alta acorde a tu versión de HyperOS y soporte HyperAI sin suplantar todo el dispositivo (conserva el formato de tabletas y plegables); Cámara, perfiles de Seguridad/GPU, Actualizador y System Framework no se tocan. Marca las apps en LSPosed"),
        F.HOME_SEARCH_GOOGLE to Line("Búsqueda de Google en la píldora del lanzador", "Abre Búsqueda de Google en lugar de Mi Search al tocar la barra de búsqueda sobre el dock en HyperOS Launcher; funciona incluso con Mi Search congelado. Requiere System Framework, ámbito del lanzador y reinicio"),
        F.BACKUP_SEARCH to Line("Barra de búsqueda en Copia de seguridad", "Añade una barra de búsqueda en las pantallas de selección de Copia de seguridad y restauración de Xiaomi para filtrar apps por nombre o paquete sin perder tu selección. Marca Copia de seguridad (com.miui.backup) en LSPosed"),
        F.NIGHT_EYE_PROTECTION to Line("Protección ocular nocturna (despertar suave)", "Desbloquea el ajuste y el soporte del sistema de Protección ocular nocturna de HyperOS 4.1 al encender la pantalla. Selecciona System Framework y Ajustes en LSPosed y reinicia"),
        F.REC_PAUSE to Line("Pausar y reanudar", "Añade un botón de pausa en la Super Isla y los controles de grabación; los tramos en pausa no se incluyen en el vídeo. Marca Grabadora de pantalla (com.miui.screenrecorder) en LSPosed"),
        F.REC_FPS_120 to Line("Grabación a 120 fps", "Añade 120 fps a la lista de fotogramas en pantallas de 120 Hz; elígelo en los ajustes de la grabadora. Aumenta el tamaño del archivo y el calor. Marca Grabadora de pantalla (com.miui.screenrecorder) en LSPosed"),
        F.REC_DRAW to Line("Dibujar en pantalla al grabar", "Muestra un pequeño panel flotante durante la grabación; los trazos salen en el vídeo y el panel no. Marca Grabadora de pantalla (com.miui.screenrecorder) en LSPosed"),
        F.REC_HIDE_STATUS_BAR to Line("Ocultar barra de estado en el vídeo", "La barra de estado y la Super Isla siguen visibles en pantalla, pero no aparecen en el vídeo ni en las capturas tomadas mientras grabas. Reinicia System UI o el dispositivo para aplicar. Marca Grabadora de pantalla (com.miui.screenrecorder) y System UI en LSPosed"),
        F.REC_HIDE_NOTIFICATIONS to Line("Ocultar notificaciones en el vídeo", "Las notificaciones emergentes, la Super Isla, el panel de notificaciones, el Centro de control y la pantalla de bloqueo no aparecen en el vídeo ni en las capturas durante la grabación. Reinicia System UI o el dispositivo para aplicar. Marca Grabadora de pantalla (com.miui.screenrecorder) y System UI en LSPosed"),
    )
    AppLanguage.ZH -> mapOf(
        OPEN_KITS to Line("编辑小组件", "添加、移除和排序小组件；选择息屏和有通知时的显示方式"),
        OPEN_POWERKEEPER_MENU to Line("打开 PowerKeeper 隐藏菜单", "无需拨号代码，直接打开云控设置页（需要 root）"),
        POWERKEEPER_MENU_FAILED to Line("无法打开 PowerKeeper 隐藏菜单。需要 root 权限。", ""),
        F.SIM_MENUS to Line("SIM 卡设置：VoLTE、VoWiFi、5G SA 与 VoNR 菜单", "解锁小米隐藏的 SIM 与 5G 运营商菜单：VoLTE、WLAN 通话偏好、5G 独立组网（SA 与副卡 SA）、VoNR、5G 开关、首选网络类型、5G 载波聚合（NR-CA）、2G 开关与首选网络（UPLMN），重启后保留。需在 LSPosed 勾选电话（com.android.phone）并重启"),
        F.BACKUP_CALLING to Line("备用通话（跨卡 VoWiFi）", "解锁运营商配置与平台支持，使无 Wi-Fi 时一张 SIM 卡的 WLAN 通话 / IMS 可通过另一张卡的移动数据路由。需在 LSPosed 勾选电话（com.android.phone）并重启"),
        F.IMS_ICONS to Line("国际版 VoLTE / VoNR 图标", "在国行系统的状态栏显示国际版原生 Vo LTE / Vo NR 图标，仅在 IMS 实际注册时显示。需在 LSPosed 勾选系统界面并重启系统界面"),
        F.CLIPBOARD_WHITELIST to Line("后台读取剪贴板（白名单）", "仅你选择的应用可在后台读取剪贴板，其他应用保持默认规则。需勾选 System Framework 并重启"),
        PICK_CLIPBOARD to Line("选择应用", "允许在后台读取剪贴板的应用"),
        PICK_CHARGE_LIMIT to Line("停止充电于", "电池保护和智能充电在此电量停止"),
        PICK_VIDEO_HEADSUP to Line("屏蔽模式", "也可在视频工具箱内一键切换"),
        PICK_AOD_TIMEOUT to Line("隐藏时间", ""),
        PICK_AOD_CUTOFF to Line("低于", ""),
        PICK_AOD_BURNIN to Line("移动间隔", ""),
        PICK_AOD_GLOW to Line("光效颜色", ""),
        PICK_AOD_POSITION to Line("距底部距离", "息屏充电与正在播放区域距屏幕底部的高度"),
        PICK_AOD_KITS_Y to Line("小组件垂直位置", "息屏与锁屏小组件在屏幕上的垂直高度"),
        PICK_AOD_PERF to Line("性能", ""),
        PICK_AOD_STATE to Line("屏幕状态", ""),
        PICK_AOD_SONG to Line("样式", ""),
        F.APPLIST_UPLOAD_OFF to Line("阻止上传已安装应用列表", "安全组件（Guard Provider）不再自动把你的已安装应用列表发送给小米服务器"),
        F.POWER_SAVE_REFRESH to Line("省电模式保持刷新率", "移除省电模式的 60 Hz 限制，保留所选刷新率及温控限制。需勾选 System Framework 并重启；可能增加耗电"),
        F.POWER_SAVE_BRIGHTNESS to Line("省电模式保持亮度", "阻止省电模式调暗屏幕。需勾选 System Framework 并重启；不改变温控保护"),
        F.GAME_KEEP_ENABLED to Line("保持游戏加速总开关开启", "保持总开关开启，不强制持续游戏会话，不锁定各游戏的设置"),
        F.NET_APP_CONTROLS to Line("扩展应用联网控制", "在手机管家→流量使用中为符合条件的系统应用提供 Wi-Fi 和后台联网控制，由你选择规则"),
        F.NET_ACCEL_ALL_APPS to Line("移除网络加速应用限制", "移除设置 → WLAN → 网络加速中的应用白名单限制，允许为所有具备联网权限的已安装应用开启加速。需在 LSPosed 中勾选设置（com.android.settings）"),
        F.ENHANCED_KEYBOARD to Line("增强键盘底部工具栏", "为 Gboard 及其他第三方输入法解锁小米全面屏键盘底部栏（剪贴板、常用语、切换输入法）并修复底部间距。需在 LSPosed 勾选输入法（如 Gboard）并重启输入法"),
        F.PANEL_GLASS_BLUR to Line("游戏与视频工具箱玻璃模糊", "为游戏加速与视频工具箱面板启用磨砂玻璃模糊背景"),
        F.DAILY_DATA_LIMIT to Line("应用每日移动流量限额", "在应用信息中添加每日移动流量上限（MB，提醒或限制至午夜）及 2 小时分段统计"),
        F.SIDEBAR_GRID to Line("双列侧边栏与 2×2 快捷工具", "将侧边栏扩展为双列网格，顶部加入 2×2 玻璃工具栏（截屏、录屏、剪贴板、画圈搜索）并开放 20 个编辑槽位"),
        F.NET_LIVE_SPEED to Line("流量页面实时网速", "在手机管家→流量使用顶部卡片中每秒刷新当前下载/上传（↓ / ↑）速率"),
        F.BUBBLES_ALL_APPS to Line("所有应用支持气泡通知", "任何应用的小窗贴边后，新消息都会以气泡弹出，不再仅限小米名单中的少数应用。需国行系统并重启"),
        F.SEC_HOME_CUBE to Line("手机管家首页 3D 立方体与玻璃卡片", "用随安全评分变色旋转的 3D 立方体替代首页背景视频，并为卡片添加玻璃边框"),
        F.ANTI_PEEP to Line("前置摄像头防窥保护", "在无硬件 AON 传感器的设备上通过前置摄像头与本地人脸比对启用手机管家防窥保护（启用时间歇调用前置摄像头，会增加耗电）"),
        F.SCREENSHOT_MAX_QUALITY to Line("截屏最高画质（100%）", "以 100% 画质保存原始与编辑后的截屏，避免模糊 JPEG 压缩。请在 LSPosed 中勾选截屏（com.miui.screenshot）"),
        F.SCREENSHOT_NO_CROP_LIMIT to Line("移除截屏裁剪最小限制", "取消截屏裁剪时的最小尺寸限制。请在 LSPosed 中勾选截屏（com.miui.screenshot）"),
        F.GALLERY_EDITOR_UNLOCK to Line("小米旗舰模式（不含相机）", "无需全局伪装机型，仅为相册、相册编辑、笔记、HyperAI（AICR）、录音机、主题等小米应用匹配对应 HyperOS 版本的旗舰机型身份并开启 HyperAI 特性（保留平板与折叠屏形态）；相机、手机管家/GPU 配置、系统更新与系统框架不受影响。请在 LSPosed 中勾选对应应用"),
        F.HOME_SEARCH_GOOGLE to Line("桌面搜索栏改用 Google 搜索", "点击 HyperOS 桌面底栏上方的搜索胶囊时打开 Google 搜索而非小米搜索；即使已冻结小米搜索也可使用。需勾选 System Framework 和桌面作用域并重启"),
        F.BACKUP_SEARCH to Line("小米备份与恢复应用搜索栏", "在小米备份和恢复的选择列表顶部添加搜索栏，可按应用名称或包名筛选应用且不丢失已勾选项目。请在 LSPosed 中勾选备份（com.miui.backup）"),
        F.NIGHT_EYE_PROTECTION to Line("夜间护眼（柔光亮屏）", "解锁 HyperOS 4.1 的夜间亮屏柔光护眼设置及系统框架支持。请在 LSPosed 中勾选系统框架和设置，然后重启设备"),
        F.REC_PAUSE to Line("暂停与继续", "在超级岛和录屏控制栏中添加暂停按钮；暂停期间不会写入视频。请在 LSPosed 中勾选屏幕录制（com.miui.screenrecorder）"),
        F.REC_FPS_120 to Line("120 fps 录屏", "在 120 Hz 屏幕上为录屏帧率列表添加 120 fps，请在录屏设置中选择。文件会变大，设备可能发热。请在 LSPosed 中勾选屏幕录制（com.miui.screenrecorder）"),
        F.REC_DRAW to Line("录屏时屏幕涂鸦", "录屏期间显示小浮窗面板；涂鸦会录进视频，面板本身不会出现。请在 LSPosed 中勾选屏幕录制（com.miui.screenrecorder）"),
        F.REC_HIDE_STATUS_BAR to Line("录屏时在视频中隐藏状态栏", "录屏期间状态栏和超级岛仍在屏幕上可见，但不会出现在视频和同时拍摄的截屏中。修改后请重启系统界面或重启手机。请在 LSPosed 中勾选屏幕录制（com.miui.screenrecorder）和系统界面"),
        F.REC_HIDE_NOTIFICATIONS to Line("录屏时在视频中隐藏通知", "弹出通知、超级岛、通知栏、控制中心和锁屏不会出现在视频和录屏期间的截屏中。修改后请重启系统界面或重启手机。请在 LSPosed 中勾选屏幕录制（com.miui.screenrecorder）和系统界面"),
    )
}

internal fun aodRestart(language: AppLanguage): String = when (language) {
    AppLanguage.TR -> "Sistem Arayüzü ve AOD'yi yeniden başlat"
    AppLanguage.EN -> "Restart System UI and AOD"
    AppLanguage.RU -> "Перезапустить System UI и AOD"
    AppLanguage.ES -> "Reiniciar System UI y AOD"
    AppLanguage.ZH -> "重启系统界面和息屏显示"
}

internal fun aodAutoLabel(language: AppLanguage): String = when (language) {
    AppLanguage.TR -> "Otomatik"
    AppLanguage.EN -> "Auto"
    AppLanguage.RU -> "Авто"
    AppLanguage.ES -> "Automático"
    AppLanguage.ZH -> "自动"
}

internal fun aodRestartSummary(language: AppLanguage): String = when (language) {
    AppLanguage.TR -> "Sistem Arayüzü ve Her zaman açık ekranı yeniden başlatır; ekran kilitlenir (root gerekir)"
    AppLanguage.EN -> "Restarts System UI and Always-on display; the screen will lock (root required)"
    AppLanguage.RU -> "Перезапускает System UI и Always-on display; экран заблокируется (нужен root)"
    AppLanguage.ES -> "Reinicia System UI y Pantalla siempre activa; la pantalla se bloqueará (requiere root)"
    AppLanguage.ZH -> "重启系统界面和息屏显示；屏幕会锁定（需要 root）"
}

fun lsposedOpenHint(language: AppLanguage, hasTelephony: Boolean): String = if (hasTelephony) {
    when (language) {
        AppLanguage.TR -> "LSPosed yöneticisini bildirimden veya *#*#5776733#*#* ile açın"
        AppLanguage.RU -> "Откройте LSPosed через уведомление или *#*#5776733#*#*"
        AppLanguage.ES -> "Abre LSPosed desde la notificación o con *#*#5776733#*#*"
        AppLanguage.ZH -> "请从通知栏或拨号 *#*#5776733#*#* 打开 LSPosed"
        AppLanguage.EN -> "Open LSPosed from its notification or dial *#*#5776733#*#*"
    }
} else {
    when (language) {
        AppLanguage.TR -> "LSPosed Manager uygulamasından veya durum çubuğu bildiriminden açın"
        AppLanguage.RU -> "Откройте LSPosed через приложение LSPosed Manager или уведомление в строке состояния"
        AppLanguage.ES -> "Abre LSPosed desde la app LSPosed Manager o desde su notificación en la barra de estado"
        AppLanguage.ZH -> "请从 LSPosed 管理器应用或状态栏通知打开 LSPosed"
        AppLanguage.EN -> "Open LSPosed from the LSPosed Manager app or its status bar notification"
    }
}

fun powerKeeperNoDialerSummary(language: AppLanguage): String = when (language) {
    AppLanguage.TR -> "Bu cihazda telefon çeviricisi olmadığı için *#*#76937#*#* kodu kullanılamaz; aşağıdaki kısayol ile PowerKeeper bulut ayarları sayfasını doğrudan açabilirsiniz"
    AppLanguage.EN -> "This device has no phone dialer for *#*#76937#*#*; use the shortcut below to open PowerKeeper cloud settings directly"
    AppLanguage.RU -> "На этом устройстве нет номеронабирателя для *#*#76937#*#*; используйте ярлык ниже, чтобы открыть облачные настройки PowerKeeper напрямую"
    AppLanguage.ES -> "Este dispositivo no tiene marcador telefónico para *#*#76937#*#*; usa el acceso directo de abajo para abrir los ajustes en la nube de PowerKeeper"
    AppLanguage.ZH -> "此设备没有拨号应用，无法输入 *#*#76937#*#*；可使用下方快捷入口直接打开 PowerKeeper 云控设置页"
}

fun hardwareAonNotice(language: AppLanguage): String = when (language) {
    AppLanguage.TR -> "Cihazınızda donanım AON zaten mevcut."
    AppLanguage.EN -> "Your device already has hardware AON."
    AppLanguage.RU -> "На вашем устройстве уже есть аппаратный датчик AON."
    AppLanguage.ES -> "Tu dispositivo ya cuenta con AON por hardware."
    AppLanguage.ZH -> "您的设备已具备硬件 AON。"
}

fun unsupportedSectionTitle(count: Int, language: AppLanguage): String = when (language) {
    AppLanguage.TR -> "Bu cihazda desteklenmeyenler ($count)"
    AppLanguage.EN -> "Not supported on this device ($count)"
    AppLanguage.RU -> "Не поддерживается на этом устройстве ($count)"
    AppLanguage.ES -> "No compatible en este dispositivo ($count)"
    AppLanguage.ZH -> "此设备不支持的功能（$count）"
}

fun unsupportedSectionSummary(language: AppLanguage): String = when (language) {
    AppLanguage.TR -> "Bu cihazda gerekli donanım veya sistem bileşeni bulunmadığı için gizlendi"
    AppLanguage.EN -> "Hidden because this device lacks the required hardware or system component"
    AppLanguage.RU -> "Скрыто, так как на устройстве нет нужного оборудования или системного компонента"
    AppLanguage.ES -> "Oculto porque este dispositivo no cuenta con el hardware o componente necesario"
    AppLanguage.ZH -> "由于此设备缺少所需硬件或系统组件，已自动隐藏"
}

fun unsupportedReasonText(reasonCode: String?, language: AppLanguage): String = when (reasonCode) {
    DeviceCapabilities.REASON_NO_TELEPHONY -> when (language) {
        AppLanguage.TR -> "Bu cihazda hücresel hat / SIM donanımı yok"
        AppLanguage.EN -> "No cellular / SIM hardware on this device"
        AppLanguage.RU -> "На этом устройстве нет сотового модуля / SIM"
        AppLanguage.ES -> "Este dispositivo no tiene hardware celular ni SIM"
        AppLanguage.ZH -> "此设备无蜂窝网络 / SIM 硬件"
    }
    DeviceCapabilities.REASON_NO_MMS -> when (language) {
        AppLanguage.TR -> "Bu cihazda Xiaomi Mesajlar (SMS/MMS) uygulaması yüklü değil"
        AppLanguage.EN -> "Xiaomi Messages (SMS/MMS) is not installed on this device"
        AppLanguage.RU -> "На этом устройстве не установлено приложение Сообщения (SMS/MMS)"
        AppLanguage.ES -> "Mensajes Xiaomi (SMS/MMS) no está instalado en este dispositivo"
        AppLanguage.ZH -> "此设备未安装小米短信（SMS/MMS）应用"
    }
    DeviceCapabilities.REASON_NO_VIBRATOR -> when (language) {
        AppLanguage.TR -> "Bu cihazda titreşim motoru yok"
        AppLanguage.EN -> "No vibration motor on this device"
        AppLanguage.RU -> "На этом устройстве нет вибромотора"
        AppLanguage.ES -> "Este dispositivo no tiene motor de vibración"
        AppLanguage.ZH -> "此设备无振动马达"
    }
    DeviceCapabilities.REASON_NO_AOD -> when (language) {
        AppLanguage.TR -> "LCD panelde donanım Always-on Display (Doze) desteklenmiyor"
        AppLanguage.EN -> "Hardware Always-on Display (Doze) is not supported on this LCD panel"
        AppLanguage.RU -> "Аппаратный Always-on Display (Doze) не поддерживается на этом LCD-экране"
        AppLanguage.ES -> "La pantalla siempre activa por hardware (Doze) no es compatible con este panel LCD"
        AppLanguage.ZH -> "此 LCD 屏幕不支持硬件息屏显示（Doze）"
    }
    DeviceCapabilities.REASON_NO_WIRELESS_CHARGING -> when (language) {
        AppLanguage.TR -> "Bu cihazda kablosuz şarj bobini yok"
        AppLanguage.EN -> "No wireless charging hardware on this device"
        AppLanguage.RU -> "На этом устройстве нет беспроводной зарядки"
        AppLanguage.ES -> "Este dispositivo no tiene carga inalámbrica"
        AppLanguage.ZH -> "此设备无无线充电硬件"
    }
    DeviceCapabilities.REASON_NO_STEP_COUNTER -> when (language) {
        AppLanguage.TR -> "Bu cihazda adım sayacı sensörü yok"
        AppLanguage.EN -> "No step counter sensor on this device"
        AppLanguage.RU -> "На этом устройстве нет датчика шагомера"
        AppLanguage.ES -> "Este dispositivo no tiene sensor podómetro"
        AppLanguage.ZH -> "此设备无计步器传感器"
    }
    DeviceCapabilities.REASON_NO_FLASH -> when (language) {
        AppLanguage.TR -> "Bu cihazda kamera flaşı yok"
        AppLanguage.EN -> "No camera flash on this device"
        AppLanguage.RU -> "На этом устройстве нет вспышки камеры"
        AppLanguage.ES -> "Este dispositivo no tiene flash de cámara"
        AppLanguage.ZH -> "此设备无相机闪光灯"
    }
    DeviceCapabilities.REASON_NO_NFC -> when (language) {
        AppLanguage.TR -> "Bu cihazda NFC donanımı yok"
        AppLanguage.EN -> "No NFC hardware on this device"
        AppLanguage.RU -> "На этом устройстве нет модуля NFC"
        AppLanguage.ES -> "Este dispositivo no tiene hardware NFC"
        AppLanguage.ZH -> "此设备无 NFC 硬件"
    }
    DeviceCapabilities.REASON_NO_ADSP -> when (language) {
        AppLanguage.TR -> "Bu cihazda gerekli sensör/ADSP donanımı yok"
        AppLanguage.EN -> "Required sensor/ADSP hardware is not available on this device"
        AppLanguage.RU -> "На этом устройстве нет необходимого оборудования датчиков/ADSP"
        AppLanguage.ES -> "El hardware de sensores/ADSP necesario no está disponible en este dispositivo"
        AppLanguage.ZH -> "此设备缺少所需的传感器/ADSP 硬件"
    }
    DeviceCapabilities.REASON_FULLSCREEN_AOD_UNSAFE -> when (language) {
        AppLanguage.TR -> "HyperOS 4'ten önce bu telefonu açılış döngüsüne sokabildiği için kapalı tutulur"
        AppLanguage.EN -> "Kept off because before HyperOS 4 it can put this phone into a boot loop"
        AppLanguage.RU -> "Отключено: до HyperOS 4 это может вызвать бесконечную перезагрузку телефона"
        AppLanguage.ES -> "Se mantiene desactivado porque antes de HyperOS 4 puede dejar este teléfono en un bucle de arranque"
        AppLanguage.ZH -> "在 HyperOS 4 之前的系统上可能导致此手机无限重启，因此保持关闭"
    }
    else -> when (language) {
        AppLanguage.TR -> "Bu cihazda desteklenmiyor"
        AppLanguage.EN -> "Not supported on this device"
        AppLanguage.RU -> "Не поддерживается на этом устройстве"
        AppLanguage.ES -> "No compatible con este dispositivo"
        AppLanguage.ZH -> "此设备不支持"
    }
}
