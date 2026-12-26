package io.github.leekin2.xgoogle

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.migration.AutomotiveRoleHooks
import io.github.leekin2.xgoogle.migration.KeyguardShortcutHooks
import io.github.leekin2.xgoogle.migration.MigrationEntry
import io.github.leekin2.xgoogle.migration.NativeQuickEntryHooks
import io.github.leekin2.xgoogle.migration.PowerKeyWalletOption
import io.github.leekin2.xgoogle.migration.WalletPowerHooks
import io.github.leekin2.xgoogle.migration.XiaoAiNavRedirectHooks
import io.github.leekin2.xgoogle.ui.XGoogleState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.util.regex.Pattern

class XGoogleTabletCapabilitiesTest {

    @After
    fun tearDown() {
        DeviceCapabilities.setTestOverride(null)
        FeatureConfig.attach(null)
    }

    @Test
    fun featurePolicyAndConfigEnforceCapabilitiesOnPad8ProAndKeepPhoneDefaults() {
        // Xiaomi Pad 8 Pro (piano): no NFC, no vibrator, no GPS, but ADSP hotword IS supported.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())

        assertFalse(FeaturePolicy.isSupported(null, FeaturePolicy.WALLET))
        assertEquals(DeviceCapabilities.REASON_NO_NFC, FeaturePolicy.unsupportedReasonCode(null, FeaturePolicy.WALLET))
        assertFalse(FeaturePolicy.defaultValue(null, FeaturePolicy.WALLET))
        assertFalse(FeaturePolicy.effective(null, FeaturePolicy.WALLET, true, true))

        assertFalse(FeaturePolicy.isSupported(null, FeaturePolicy.CIRCLE_VIBRATE))
        assertEquals(DeviceCapabilities.REASON_NO_VIBRATOR, FeaturePolicy.unsupportedReasonCode(null, FeaturePolicy.CIRCLE_VIBRATE))
        assertFalse(FeaturePolicy.defaultValue(null, FeaturePolicy.CIRCLE_VIBRATE))
        assertFalse(FeaturePolicy.effective(null, FeaturePolicy.CIRCLE_VIBRATE, true, true))

        // piano has ADSP -> HEY_GOOGLE_DSP remains supported and defaults to true.
        assertTrue(FeaturePolicy.isSupported(null, FeaturePolicy.HEY_GOOGLE_DSP))
        assertNull(FeaturePolicy.unsupportedReasonCode(null, FeaturePolicy.HEY_GOOGLE_DSP))
        assertTrue(FeaturePolicy.defaultValue(null, FeaturePolicy.HEY_GOOGLE_DSP))

        // Even if a restored phone backup saved wallet=true and circle_vibrate=true, FeatureConfig returns false.
        FeatureConfig.attach(
            MapPrefs(
                mapOf(
                    FeaturePolicy.WALLET to true,
                    FeaturePolicy.CIRCLE_VIBRATE to true,
                    FeaturePolicy.QUICK_ENTRIES to true,
                ),
            ),
        )
        assertFalse(FeatureConfig.enabled(FeaturePolicy.WALLET))
        assertFalse(FeatureConfig.enabled(FeaturePolicy.CIRCLE_VIBRATE))
        assertTrue(FeatureConfig.enabled(FeaturePolicy.QUICK_ENTRIES))

        // Tablet without ADSP -> HEY_GOOGLE_DSP becomes unsupported and defaults to false.
        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.pad8ProPreset().toBuilder().hasAdspHotword(false).build(),
        )
        assertFalse(FeaturePolicy.isSupported(null, FeaturePolicy.HEY_GOOGLE_DSP))
        assertEquals(DeviceCapabilities.REASON_NO_ADSP, FeaturePolicy.unsupportedReasonCode(null, FeaturePolicy.HEY_GOOGLE_DSP))
        assertFalse(FeaturePolicy.defaultValue(null, FeaturePolicy.HEY_GOOGLE_DSP))
        assertFalse(FeatureConfig.enabled(FeaturePolicy.HEY_GOOGLE_DSP))

        // Flagship phone: zero regression.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        assertTrue(FeaturePolicy.isSupported(null, FeaturePolicy.WALLET))
        assertTrue(FeaturePolicy.isSupported(null, FeaturePolicy.CIRCLE_VIBRATE))
        assertTrue(FeaturePolicy.isSupported(null, FeaturePolicy.HEY_GOOGLE_DSP))
        assertTrue(FeaturePolicy.defaultValue(null, FeaturePolicy.HEY_GOOGLE_DSP))
        assertTrue(FeatureConfig.enabled(FeaturePolicy.WALLET))
        assertTrue(FeatureConfig.enabled(FeaturePolicy.CIRCLE_VIBRATE))
    }

    @Test
    fun strippedLcdNoNfcNoVibratorNoGpsPhoneKeepsAllXGoogleFeaturesAndHooksActive() {
        val strippedPhone = DeviceCapabilities.Snapshot.phoneDefault().toBuilder()
            .isTablet(false)
            .hasAodHardware(false)
            .hasNfcHce(false)
            .hasNfc(false)
            .hasVibrator(false)
            .hasGps(false)
            .hasAdspHotword(false)
            .hasTelephony(false)
            .build()
        DeviceCapabilities.setTestOverride(strippedPhone)

        // Every feature stays supported with no unsupported reason or hidden UI entry on phones.
        assertTrue(FeaturePolicy.isSupported(null, FeaturePolicy.WALLET))
        assertTrue(FeaturePolicy.isSupported(null, FeaturePolicy.CIRCLE_VIBRATE))
        assertTrue(FeaturePolicy.isSupported(null, FeaturePolicy.HEY_GOOGLE_DSP))
        assertNull(FeaturePolicy.unsupportedReasonCode(null, FeaturePolicy.WALLET))
        assertNull(FeaturePolicy.unsupportedReasonCode(null, FeaturePolicy.CIRCLE_VIBRATE))
        assertNull(FeaturePolicy.unsupportedReasonCode(null, FeaturePolicy.HEY_GOOGLE_DSP))
        assertTrue(FeaturePolicy.defaultValue(null, FeaturePolicy.HEY_GOOGLE_DSP))

        FeatureConfig.attach(
            MapPrefs(
                mapOf(
                    FeaturePolicy.WALLET to true,
                    FeaturePolicy.CIRCLE_VIBRATE to true,
                    FeaturePolicy.HEY_GOOGLE_DSP to true,
                ),
            ),
        )
        assertTrue(FeatureConfig.enabled(FeaturePolicy.WALLET))
        assertTrue(FeatureConfig.enabled(FeaturePolicy.CIRCLE_VIBRATE))
        assertTrue(FeatureConfig.enabled(FeaturePolicy.HEY_GOOGLE_DSP))

        // All hooks stay active on phones (even when wallet switch is off, matching live toggle).
        assertTrue(
            NativeQuickEntryHooks.isWalletTileSupported(
                isTablet = false,
                hasNfcHce = false,
                walletInstalled = false,
                walletRoleAvailable = true,
                isArc = false,
            ),
        )
        assertEquals(4, KeyguardShortcutHooks.allowedFullTags(null).size)
        assertTrue(KeyguardShortcutHooks.allowedFullTags(null).contains(KeyguardShortcutHooks.FULL_WALLET_TAG))
        assertTrue(AutomotiveRoleHooks.shouldInstall(null))
        val dummyContext = object : ContextWrapper(null) {}
        assertTrue(XiaoAiNavRedirectHooks.shouldAttemptHaptic(dummyContext))

        FeatureConfig.attach(MapPrefs(mapOf(FeaturePolicy.WALLET to false)))
        assertTrue(WalletPowerHooks.shouldInstall(null))
        assertTrue(PowerKeyWalletOption.shouldInstall(null))

        // UI hides nothing and shows no tablet GPS warning on phones.
        assertTrue(XGoogleState.detectUnsupportedFeatures(null).isEmpty())
        val phoneUiState = XGoogleState(isTablet = false, hasGps = false)
        assertFalse(phoneUiState.showTimelineNoGpsNote)
    }

    @Test
    fun nativeQuickEntryTileBlocksFallbackWalletRoleWithoutNfcOrWalletAppOnTablets() {
        // Pad 8 Pro trap: android.app.role.WALLET fallback_enabled=true, no NFC HCE, no Wallet app.
        assertFalse(
            NativeQuickEntryHooks.isWalletTileSupported(
                isTablet = true,
                hasNfcHce = false,
                walletInstalled = false,
                walletRoleAvailable = true,
                isArc = false,
            ),
        )
        // Non-NFC tablet with Google Wallet explicitly installed + role available -> allowed.
        assertTrue(
            NativeQuickEntryHooks.isWalletTileSupported(
                isTablet = true,
                hasNfcHce = false,
                walletInstalled = true,
                walletRoleAvailable = true,
                isArc = false,
            ),
        )
        // Non-NFC tablet, secondary user (walletRoleAvailable=false) -> false.
        assertFalse(
            NativeQuickEntryHooks.isWalletTileSupported(
                isTablet = true,
                hasNfcHce = false,
                walletInstalled = true,
                walletRoleAvailable = false,
                isArc = false,
            ),
        )
        // Phone with NFC HCE or wallet role -> available unless ARC (zero regression).
        assertTrue(
            NativeQuickEntryHooks.isWalletTileSupported(
                isTablet = false,
                hasNfcHce = true,
                walletInstalled = false,
                walletRoleAvailable = false,
                isArc = false,
            ),
        )
        assertFalse(
            NativeQuickEntryHooks.isWalletTileSupported(
                isTablet = false,
                hasNfcHce = true,
                walletInstalled = true,
                walletRoleAvailable = true,
                isArc = true,
            ),
        )
    }

    @Test
    fun keyguardShortcutsExcludeWalletOnNoNfcTabletWhileKeepingHomeControls() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        val tabletTags = KeyguardShortcutHooks.allowedFullTags(null)
        assertFalse(tabletTags.contains(KeyguardShortcutHooks.FULL_WALLET_TAG))
        assertTrue(tabletTags.contains("io.github.leekin2.xapps-xgoogle_home"))
        assertTrue(tabletTags.contains("io.github.leekin2.xapps-xgoogle_assistant"))
        assertTrue(tabletTags.contains("io.github.leekin2.xapps-xgoogle_lens"))
        assertEquals(3, tabletTags.size)

        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        val phoneTags = KeyguardShortcutHooks.allowedFullTags(null)
        assertTrue(phoneTags.contains(KeyguardShortcutHooks.FULL_WALLET_TAG))
        assertEquals(4, phoneTags.size)
    }

    @Test
    fun walletHooksPowerKeyOptionAndHapticsFilterTabletsOnly() {
        assertFalse(WalletPowerHooks.shouldInstall(isTablet = true, walletEnabled = false, hasNfcHce = true, walletInstalled = true))
        assertFalse(WalletPowerHooks.shouldInstall(isTablet = true, walletEnabled = true, hasNfcHce = false, walletInstalled = false))
        assertTrue(WalletPowerHooks.shouldInstall(isTablet = true, walletEnabled = true, hasNfcHce = true, walletInstalled = false))
        assertTrue(WalletPowerHooks.shouldInstall(isTablet = true, walletEnabled = true, hasNfcHce = false, walletInstalled = true))
        // Phones always keep original live hooks regardless of switch/hardware state.
        assertTrue(WalletPowerHooks.shouldInstall(isTablet = false, walletEnabled = false, hasNfcHce = false, walletInstalled = false))

        // Pad 8 Pro with wallet=true in prefs still skips because WALLET is unsupported without NFC HCE.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        FeatureConfig.attach(MapPrefs(mapOf(FeaturePolicy.WALLET to true)))
        assertFalse(WalletPowerHooks.shouldInstall(null))
        assertFalse(PowerKeyWalletOption.shouldInstall(null))
        val dummyContext = object : ContextWrapper(null) {}
        assertFalse(XiaoAiNavRedirectHooks.shouldAttemptHaptic(dummyContext))

        // Phone always installs Wallet hooks (checks switch live) and allows haptics.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        FeatureConfig.attach(MapPrefs(mapOf(FeaturePolicy.WALLET to false)))
        assertTrue(WalletPowerHooks.shouldInstall(null))
        assertTrue(PowerKeyWalletOption.shouldInstall(null))
        assertTrue(XiaoAiNavRedirectHooks.shouldAttemptHaptic(dummyContext))
    }

    @Test
    fun automotiveRoleHooksSkipsOnTabletUnlessRealGearheadInstalled() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        assertFalse(AutomotiveRoleHooks.shouldInstall(null))

        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        assertTrue(AutomotiveRoleHooks.shouldInstall(null))

        // Stub detection rejects bundled AndroidAutoStub and accepts real Play Store gearhead.
        assertFalse(
            AutomotiveRoleHooks.isRealAndroidAutoPackage(
                versionName = "1.2.566220-stub",
                sourceDir = "/system/product/priv-app/AndroidAutoStub/AndroidAutoStub.apk",
                appFlags = ApplicationInfo.FLAG_SYSTEM,
            ),
        )
        assertFalse(
            AutomotiveRoleHooks.isRealAndroidAutoPackage(
                versionName = "1.2.566220",
                sourceDir = "/system/product/priv-app/AndroidAutoStub/AndroidAutoStub.apk",
                appFlags = ApplicationInfo.FLAG_SYSTEM,
            ),
        )
        assertTrue(
            AutomotiveRoleHooks.isRealAndroidAutoPackage(
                versionName = "13.4.645014-release",
                sourceDir = "/data/app/~~xyz/com.google.android.projection.gearhead/base.apk",
                appFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP,
            ),
        )
        assertTrue(AutomotiveRoleHooks.shouldInstall(isTablet = true, realAndroidAutoInstalled = true))
        assertFalse(AutomotiveRoleHooks.shouldInstall(isTablet = true, realAndroidAutoInstalled = false))
        assertTrue(AutomotiveRoleHooks.shouldInstall(isTablet = false, realAndroidAutoInstalled = false))
    }

    @Test
    fun migrationWakeChecksUserUnlockedForDirectBootSafety() {
        val dummyContext = object : ContextWrapper(null) {}
        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.pad8ProPreset().toBuilder().userUnlocked(false).build(),
        )
        assertFalse(MigrationEntry.canWakeModuleNow(dummyContext))
        assertFalse(MigrationEntry.canWakeModuleNow(null))

        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.pad8ProPreset().toBuilder().userUnlocked(true).build(),
        )
        assertTrue(MigrationEntry.canWakeModuleNow(dummyContext))
    }

    @Test
    fun cameraLensLayer2FallbackIncludesFlatTabletsWithoutAffectingPhones() {
        // Flat tablet (Pad 8 Pro: sw ~727dp, multiDisplayType=1) triggers Layer 2 fallback.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        assertTrue(CameraLensHooks.isFoldableInnerScreen(1, 0, true, 727))
        assertTrue(CameraLensHooks.isLargeScreenFallback(1, 0, 727))
        assertFalse(CameraLensHooks.isLargeScreenFallback(1, 0, 412))

        // Phone with custom high DPI (sw=650dp, isTablet=false, multiDisplayType=1) does NOT trigger fallback.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        assertFalse(CameraLensHooks.isFoldableInnerScreen(1, 0, false, 650))
        assertFalse(CameraLensHooks.isLargeScreenFallback(1, 0, 650))
        // Foldable inner screen still triggers fallback.
        assertTrue(CameraLensHooks.isLargeScreenFallback(3, 0, 608))
    }

    @Test
    fun xGoogleStateDetectsUnsupportedFeaturesAndExcludesThemFromEnabledCount() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        val unsupported = XGoogleState.detectUnsupportedFeatures(null)
        assertEquals(DeviceCapabilities.REASON_NO_NFC, unsupported[FeaturePolicy.WALLET])
        assertEquals(DeviceCapabilities.REASON_NO_VIBRATOR, unsupported[FeaturePolicy.CIRCLE_VIBRATE])
        assertFalse(unsupported.containsKey(FeaturePolicy.HEY_GOOGLE_DSP))
        assertEquals(2, unsupported.size)

        val state = XGoogleState(
            features = mapOf(
                FeaturePolicy.NAVIGATION to true,
                FeaturePolicy.WALLET to true,
                FeaturePolicy.CIRCLE_VIBRATE to true,
            ),
            unsupportedFeatures = unsupported,
            isTablet = DeviceCapabilities.isTablet(),
            hasGps = DeviceCapabilities.hasGps(null),
        )
        assertFalse(state.hasGps)
        assertTrue(state.showTimelineNoGpsNote)
        assertFalse(state.isSupported(FeaturePolicy.WALLET))
        assertFalse(state.isSupported(FeaturePolicy.CIRCLE_VIBRATE))
        assertTrue(state.isSupported(FeaturePolicy.NAVIGATION))
        assertEquals(1, state.enabledSupportedCount)

        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        assertTrue(XGoogleState.detectUnsupportedFeatures(null).isEmpty())
    }

    @Test
    fun zeroEmojisAndFiveLanguageResourceParityAcrossXGoogle() {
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
        assertTrue("Found emojis in xgoogle: $hits", hits.isEmpty())

        val requiredKeys = listOf(
            "lock_shortcuts_summary_no_wallet",
            "timeline_no_gps_note",
            "unsupported_section_title",
            "unsupported_reason_no_nfc",
            "unsupported_reason_no_vibrator",
            "unsupported_reason_no_adsp",
            "unsupported_reason_no_telephony",
            "unsupported_reason_no_aod",
            "unsupported_reason_generic",
            "live_caption",
            "live_caption_summary",
            "live_caption_settings",
            "live_caption_settings_summary",
            "caption_install_title",
            "caption_install_message",
            "err_live_caption_settings",
            "err_live_caption_disable_reinstall",
            "err_live_caption_store",
        )
        for (dir in listOf("values", "values-en", "values-tr", "values-ru", "values-es", "values-zh")) {
            val xml = Files.readString(mainRoot.resolve("res/$dir/strings.xml"), StandardCharsets.UTF_8)
            for (key in requiredKeys) {
                assertTrue("Missing $key in $dir/strings.xml", xml.contains("name=\"$key\""))
            }
        }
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

