package io.github.leekin2.xnotify

import android.content.ContextWrapper
import android.content.SharedPreferences
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.libxposed.api.XposedInterface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.util.regex.Pattern

class XNotifyTabletCapabilitiesTest {

    @After
    fun tearDown() {
        DeviceCapabilities.setTestOverride(null)
    }

    @Test
    fun settingsEntrySkipsAodRowOnLcdTabletWhenAodPartOffAndKeepsOnAmoledPhone() {
        val emptyXposed = fakeXposedWithPrefs(emptyMap())
        val aodOffXposed = fakeXposedWithPrefs(mapOf("aod" to false))
        val aodOnXposed = fakeXposedWithPrefs(mapOf("aod" to true))

        // LCD tablet (Pad 8 Pro): default Parts.AOD is false -> no OLED XAod row added,
        // while Lock screen kits (KEY_KITS) remain accessible because they work on LCD devices.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        assertFalse(SettingsEntry.shouldInstallAodSettingsRows(emptyXposed))
        assertFalse(SettingsEntry.shouldInstallAodSettingsRows(aodOffXposed))
        assertTrue(SettingsEntry.shouldInstallKitsSettingsRow(emptyXposed))
        assertTrue(SettingsEntry.shouldInstallKitsSettingsRow(aodOffXposed))
        // When user explicitly enables Parts.AOD on LCD tablet, OLED AOD row remains available too.
        assertTrue(SettingsEntry.shouldInstallAodSettingsRows(aodOnXposed))
        assertTrue(SettingsEntry.shouldInstallKitsSettingsRow(aodOnXposed))

        // AMOLED phone: default Parts.AOD is true -> XAod and Kits rows kept (zero regression).
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        assertTrue(SettingsEntry.shouldInstallAodSettingsRows(emptyXposed))
        assertTrue(SettingsEntry.shouldInstallKitsSettingsRow(emptyXposed))
        assertTrue(SettingsEntry.shouldInstallAodSettingsRows(aodOnXposed))
        // Explicit user disable still respected on phones.
        assertFalse(SettingsEntry.shouldInstallAodSettingsRows(aodOffXposed))
        assertFalse(SettingsEntry.shouldInstallKitsSettingsRow(aodOffXposed))

        // LCD / no-NFC / no-telephony phone (isTablet=false): NEVER hide XAod row by default!
        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.phoneDefault().toBuilder()
                .isTablet(false)
                .hasAodHardware(false)
                .hasTelephony(false)
                .hasNfcHce(false)
                .hasVibrator(false)
                .build(),
        )
        assertTrue(SettingsEntry.shouldInstallAodSettingsRows(emptyXposed))
        assertTrue(SettingsEntry.shouldInstallAodSettingsRows(aodOnXposed))
        assertFalse(SettingsEntry.shouldInstallAodSettingsRows(aodOffXposed))
    }

    @Test
    fun xNotifyModuleWakeChecksDirectBootUserUnlocked() {
        val dummyContext = object : ContextWrapper(null) {}
        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.pad8ProPreset().toBuilder().userUnlocked(false).build(),
        )
        assertFalse(XNotifyModule.canWakeModuleNow(dummyContext))
        assertFalse(XNotifyModule.canWakeModuleNow(null))

        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.pad8ProPreset().toBuilder().userUnlocked(true).build(),
        )
        assertTrue(XNotifyModule.canWakeModuleNow(dummyContext))
    }

    @Test
    fun tabletRemoteControlWhitelistHookActivatesOnlyOnTabletsAndTargetProcesses() {
        // Phones must NEVER hook MiuiPlusClient.isSupportRemoteControl().
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        assertFalse(XNotifyModule.shouldHookTabletRemoteControl("com.milink.service:ui"))
        assertFalse(XNotifyModule.shouldHookTabletRemoteControl("com.milink.service:core"))
        assertFalse(XNotifyModule.shouldHookTabletRemoteControl("com.milink.service"))
        assertFalse(XNotifyModule.shouldHookTabletRemoteControl(null))

        // Tablets (e.g. older Xiaomi Pad 6 / Pad 8 Pro) unlock PC/Mac remote-control whitelist
        // only in MiLink circulate/UI processes, never unrelated subprocesses.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        assertTrue(XNotifyModule.shouldHookTabletRemoteControl("com.milink.service:ui"))
        assertTrue(XNotifyModule.shouldHookTabletRemoteControl("com.milink.service:core"))
        assertTrue(XNotifyModule.shouldHookTabletRemoteControl("com.milink.service"))
        assertTrue(XNotifyModule.shouldHookTabletRemoteControl(null))
        assertFalse(XNotifyModule.shouldHookTabletRemoteControl("com.xiaomi.vtcamera"))
        assertFalse(XNotifyModule.shouldHookTabletRemoteControl("com.milink.service:provider"))
        assertFalse(XNotifyModule.shouldHookTabletRemoteControl("com.milink.crossdeviceservice.file"))
    }

    @Test
    fun settingsActivityResolvesSharedXAppsThemeAndLanguagePrefs() {
        // Priority: xapps_ui > xsecurity_ui > xgoogle_ui > defaults.
        val xapps = MapPrefs(mapOf("language" to "tr", "hyper" to false, "theme" to 2, "monet" to true))
        val xsec = MapPrefs(mapOf("language" to "ru", "hyper" to true, "theme" to 1, "monet" to false))
        val xgoo = MapPrefs(mapOf("language" to "es", "hyper_style" to false, "look_theme" to 2, "look_monet" to true))

        val fromXapps = SettingsActivity.resolveSharedUiPrefs(xapps, xsec, xgoo, "en")
        assertEquals("tr", fromXapps.language)
        assertEquals(UiLook(hyper = false, theme = 2, monet = true), fromXapps.look)

        val fromXsec = SettingsActivity.resolveSharedUiPrefs(null, xsec, xgoo, "en")
        assertEquals("ru", fromXsec.language)
        assertEquals(UiLook(hyper = true, theme = 1, monet = false), fromXsec.look)

        val fromXgoo = SettingsActivity.resolveSharedUiPrefs(null, null, xgoo, "en")
        assertEquals("es", fromXgoo.language)
        assertEquals(UiLook(hyper = false, theme = 2, monet = true), fromXgoo.look)

        // Fallback to system language and defaults (unsupported locale falls back to "en").
        val fallbackZh = SettingsActivity.resolveSharedUiPrefs(null, null, null, "zh")
        assertEquals("zh", fallbackZh.language)
        assertEquals(UiLook(hyper = true, theme = 0, monet = false), fallbackZh.look)

        val fallbackUnknown = SettingsActivity.resolveSharedUiPrefs(null, null, null, "fr")
        assertEquals("en", fallbackUnknown.language)
    }

    @Test
    fun settingsActivityUsesSafePidofRestartAndTabletCarrierLabels() {
        val cmd = SettingsActivity.RESTART_SYSTEMUI_CMD
        assertTrue(cmd.startsWith("id -u;"))
        assertTrue(cmd.contains("pidof com.android.systemui"))
        assertTrue(cmd.contains("kill \$pid"))
        assertFalse(cmd.contains("id -u; killall"))

        // Phones ALWAYS keep standard carrier labels (even if telephony flag is false).
        assertFalse(SettingsActivity.shouldUseTabletCarrierLabels(isTablet = false, hasTelephony = true))
        assertFalse(SettingsActivity.shouldUseTabletCarrierLabels(isTablet = false, hasTelephony = false))
        // 5G tablet keeps standard carrier labels; Wi-Fi-only tablet switches to status bar label text.
        assertFalse(SettingsActivity.shouldUseTabletCarrierLabels(isTablet = true, hasTelephony = true))
        assertTrue(SettingsActivity.shouldUseTabletCarrierLabels(isTablet = true, hasTelephony = false))

        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.phoneDefault().toBuilder().isTablet(false).hasTelephony(false).build(),
        )
        assertFalse(SettingsActivity.shouldUseTabletCarrierLabels(null))
        val phoneIds = SettingsActivity.carrierStringResIds(useTabletLabels = false)
        assertEquals(R.string.settings_custom_carrier, phoneIds.first)
        assertEquals(R.string.settings_custom_carrier_summary, phoneIds.second)
        assertEquals(R.string.settings_carrier_text, phoneIds.third)

        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        assertTrue(SettingsActivity.shouldUseTabletCarrierLabels(null))
        val tabletIds = SettingsActivity.carrierStringResIds(useTabletLabels = true)
        assertEquals(R.string.settings_custom_carrier_tablet, tabletIds.first)
        assertEquals(R.string.settings_custom_carrier_summary_tablet, tabletIds.second)
        assertEquals(R.string.settings_carrier_text_tablet, tabletIds.third)
    }

    @Test
    fun zeroEmojisAndFiveLanguageResourceParityAcrossXNotify() {
        val mainRoot = Paths.get("src/main")
        assertTrue(Files.isDirectory(mainRoot))
        val emoji = Pattern.compile("[\\x{1F300}-\\x{1FAFF}\\u2600-\\u27BF]")
        val hits = mutableListOf<String>()
        Files.walk(mainRoot).use { stream ->
            stream.filter { path ->
                Files.isRegularFile(path) && (path.toString().endsWith(".java") ||
                    path.toString().endsWith(".kt") || path.toString().endsWith(".xml"))
            }.forEach { file ->
                val text = Files.readString(file, StandardCharsets.UTF_8)
                if (emoji.matcher(text).find()) hits.add(file.toString())
            }
        }
        assertTrue("Found emojis in xnotify: $hits", hits.isEmpty())

        val requiredKeys = listOf(
            "settings_custom_carrier_tablet",
            "settings_custom_carrier_summary_tablet",
            "settings_carrier_text_tablet",
        )
        for (dir in listOf("values", "values-tr", "values-ru", "values-es", "values-zh")) {
            val xml = Files.readString(mainRoot.resolve("res/$dir/strings.xml"), StandardCharsets.UTF_8)
            for (key in requiredKeys) {
                assertTrue("Missing $key in $dir/strings.xml", xml.contains("name=\"$key\""))
            }
        }
    }

    private fun fakeXposedWithPrefs(xappsValues: Map<String, Any>): XposedInterface {
        val prefs = MapPrefs(xappsValues)
        return Proxy.newProxyInstance(
            XposedInterface::class.java.classLoader,
            arrayOf(XposedInterface::class.java),
        ) { _, method, args ->
            if (method.name == "getRemotePreferences" && args?.firstOrNull() == "xapps") {
                prefs
            } else {
                when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as XposedInterface
    }

    private class MapPrefs(private val data: Map<String, Any>) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
