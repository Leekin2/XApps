package io.github.leekin2.xsecurity

import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xsecurity.ui.AppLanguage
import io.github.leekin2.xsecurity.ui.OPEN_POWERKEEPER_MENU
import io.github.leekin2.xsecurity.ui.POWERKEEPER_MENU_FAILED
import io.github.leekin2.xsecurity.ui.SECTIONS
import io.github.leekin2.xsecurity.ui.UiState
import io.github.leekin2.xsecurity.ui.featureAvailable
import io.github.leekin2.xsecurity.ui.featureCanChange
import io.github.leekin2.xsecurity.ui.hardwareAonNotice
import io.github.leekin2.xsecurity.ui.isFeatureSupportedOnDevice
import io.github.leekin2.xsecurity.ui.lsposedOpenHint
import io.github.leekin2.xsecurity.ui.powerKeeperNoDialerSummary
import io.github.leekin2.xsecurity.ui.sectionsFor
import io.github.leekin2.xsecurity.ui.supportedItems
import io.github.leekin2.xsecurity.ui.textsFor
import io.github.leekin2.xsecurity.ui.unsupportedItems
import io.github.leekin2.xsecurity.ui.unsupportedReasonText
import io.github.leekin2.xsecurity.ui.unsupportedSectionSummary
import io.github.leekin2.xsecurity.ui.unsupportedSectionTitle
import io.github.leekin2.xsecurity.ui.visibleSupportedSections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for tablet-aware XSecurity & XAod UI filtering, counts, and 5-language strings. */
class TabletUiCompatibilityTest {

    /** #9: on a phone that full screen AOD would send into a boot loop, the switch is off and says why. */
    @Test
    fun unsafeFullscreenAodIsOffAndExplained() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.builder().fullscreenAodSafe(false).build())
        assertFalse(Features.isSupported(null, Features.AOD_FULLSCREEN))
        assertFalse(Features.legacyDefault(Features.AOD_FULLSCREEN))
        assertTrue(Features.isSupported(null, Features.AOD_KITS))
        val reason = Features.unsupportedReasonCode(null, Features.AOD_FULLSCREEN)
        assertEquals(DeviceCapabilities.REASON_FULLSCREEN_AOD_UNSAFE, reason)
        for (language in AppLanguage.entries) {
            val text = unsupportedReasonText(reason, language)
            assertTrue("$language: $text", "HyperOS 4" in text)
        }
        val state = UiState(unsupportedReasons = mapOf(Features.AOD_FULLSCREEN to reason!!),
            values = mapOf(Features.AOD_FULLSCREEN to true))
        assertFalse(featureCanChange(state, Features.AOD_FULLSCREEN))
        assertEquals(listOf(Features.AOD_FULLSCREEN), unsupportedItems(SECTIONS, state).map { it.key })
    }

    @After
    fun tearDown() {
        DeviceCapabilities.setTestOverride(null)
    }

    private fun buildUnsupportedReasonsForCurrentDevice(): Map<String, String> = buildMap {
        for (key in Features.ALL) {
            val reason = Features.unsupportedReasonCode(null, key)
            if (reason != null) put(key, reason)
        }
    }

    @Test
    fun pad8ProUiHidesUnsupportedFeaturesAndUpdatesSectionCounts() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        val reasons = buildUnsupportedReasonsForCurrentDevice()

        // 1) Main XSecurity panel (aodOnly = false).
        val xsecState = UiState(
            connected = true,
            aodOnly = false,
            unsupportedReasons = reasons,
            hasHardwareAon = DeviceCapabilities.hasHardwareAon(),
            hasTelephony = DeviceCapabilities.hasTelephony(),
        )
        assertTrue(xsecState.hasHardwareAon)
        assertFalse(xsecState.hasTelephony)

        val supportedSections = visibleSupportedSections(xsecState)
        val sectionIds = supportedSections.map { it.id }.toSet()
        // All 5 MMS items are unsupported -> Messages section disappears from the main list.
        assertFalse("Messages section must be hidden when com.android.mms is absent", "messages" in sectionIds)
        assertTrue("Network section must remain for Wi-Fi items", "network" in sectionIds)
        assertTrue("Charge section must remain for wired charging items", "charge" in sectionIds)

        val networkSection = supportedSections.first { it.id == "network" }
        val networkKeys = supportedItems(networkSection, xsecState).map { it.key }
        assertEquals(
            listOf(
                Features.NET_ACCEL_ALL_APPS,
                Features.NET_APP_CONTROLS,
                Features.NET_LIVE_SPEED,
                Features.DATA_USAGE,
            ),
            networkKeys
        )

        val chargeSection = supportedSections.first { it.id == "charge" }
        val chargeKeys = supportedItems(chargeSection, xsecState).map { it.key }
        assertFalse(Features.SUPER_WIRELESS in chargeKeys)
        assertEquals(3, chargeKeys.size)

        val privacySection = supportedSections.first { it.id == "privacy" }
        val privacyKeys = supportedItems(privacySection, xsecState).map { it.key }
        assertEquals(listOf(Features.PRIVACY_MISIGHT, Features.PRIVACY_AD_USAGE), privacyKeys)

        val xsecUnsupported = unsupportedItems(sectionsFor(xsecState), xsecState)
        val xsecUnsupportedKeys = xsecUnsupported.map { it.key }.toSet()
        for (expectedUnsupported in listOf(
            Features.IMS_ICONS, Features.SIM_MENUS, Features.BACKUP_CALLING,
            Features.NET_QUOTA_KEEP, Features.NET_HOTSPOT_KEEP, Features.DAILY_DATA_LIMIT,
            Features.SIM_SUCCESS_DIALOG_OFF, Features.KASHI_CALL_ALL,
            Features.PRIVACY_OPERATOR, Features.PRIVACY_TELECOM,
            Features.MMS_ADS, Features.MMS_FRAUD, Features.MMS_OVERSEAS,
            Features.MMS_OLD_DEVICE, Features.MMS_COPY_CODE,
            Features.NOTIFY_SHORT_VIBRATION, Features.SUPER_WIRELESS
        )) {
            assertTrue("Expected $expectedUnsupported in unsupported section", expectedUnsupported in xsecUnsupportedKeys)
            assertFalse(isFeatureSupportedOnDevice(xsecState, expectedUnsupported))
            assertFalse(featureAvailable(xsecState, expectedUnsupported))
            assertFalse(featureCanChange(xsecState, expectedUnsupported))
        }

        // 2) XAod panel (aodOnly = true) on LCD Pad 8 Pro.
        val aodState = UiState(
            connected = true,
            aodOnly = true,
            unsupportedReasons = reasons,
            hasHardwareAon = DeviceCapabilities.hasHardwareAon(),
            hasTelephony = DeviceCapabilities.hasTelephony(),
        )
        val aodSupported = visibleSupportedSections(aodState)
        val aodSectionIds = aodSupported.map { it.id }.toSet()
        assertFalse("aod_show (pure Doze timers/sensors) must be hidden on LCD", "aod_show" in aodSectionIds)
        assertTrue("aod_look must remain for lock-screen editor templates & lunar", "aod_look" in aodSectionIds)
        assertTrue("aod_extras must remain for lock-screen kits", "aod_extras" in aodSectionIds)

        val lookKeys = supportedItems(aodSupported.first { it.id == "aod_look" }, aodState).map { it.key }
        assertEquals(listOf(Features.AOD_EDITOR_UNLOCK, Features.AOD_LUNAR), lookKeys)

        val extrasKeys = supportedItems(aodSupported.first { it.id == "aod_extras" }, aodState).map { it.key }
        assertEquals(listOf(Features.AOD_KITS), extrasKeys)

        val aodUnsupported = unsupportedItems(sectionsFor(aodState), aodState)
        assertEquals(14, aodUnsupported.size)
        assertTrue(aodUnsupported.all { !featureCanChange(aodState, it.key) })
    }

    @Test
    fun phoneUiKeepsAllSectionsAndZeroUnsupportedItems() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        val reasons = buildUnsupportedReasonsForCurrentDevice()
        assertTrue("Phone must have 0 unsupported reasons", reasons.isEmpty())

        for (aodOnly in listOf(false, true)) {
            val state = UiState(connected = true, aodOnly = aodOnly, unsupportedReasons = reasons)
            assertEquals(sectionsFor(state).map { it.id }, visibleSupportedSections(state).map { it.id })
            assertTrue(unsupportedItems(sectionsFor(state), state).isEmpty())
        }
    }

    @Test
    fun allFiveLanguagesCoverUnsupportedReasonsHardwareAonLsposedAndPowerKeeper() {
        val allReasonCodes = listOf(
            DeviceCapabilities.REASON_NO_TELEPHONY,
            DeviceCapabilities.REASON_NO_MMS,
            DeviceCapabilities.REASON_NO_VIBRATOR,
            DeviceCapabilities.REASON_NO_AOD,
            DeviceCapabilities.REASON_NO_WIRELESS_CHARGING,
            DeviceCapabilities.REASON_NO_STEP_COUNTER,
            DeviceCapabilities.REASON_NO_FLASH,
            DeviceCapabilities.REASON_NO_NFC,
            DeviceCapabilities.REASON_NO_ADSP,
            DeviceCapabilities.REASON_TABLET_UNSUPPORTED,
            null,
        )

        for (lang in AppLanguage.entries) {
            val t = textsFor(lang)
            assertNotNull("Missing OPEN_POWERKEEPER_MENU in $lang", t.features[OPEN_POWERKEEPER_MENU])
            assertTrue(t.features[OPEN_POWERKEEPER_MENU]!!.title.isNotBlank())
            assertNotNull("Missing POWERKEEPER_MENU_FAILED in $lang", t.features[POWERKEEPER_MENU_FAILED])
            assertTrue(t.features[POWERKEEPER_MENU_FAILED]!!.title.isNotBlank())

            assertTrue(powerKeeperNoDialerSummary(lang).isNotBlank())
            assertTrue(hardwareAonNotice(lang).isNotBlank())
            assertTrue(unsupportedSectionTitle(12, lang).contains("12"))
            assertTrue(unsupportedSectionSummary(lang).isNotBlank())

            // Wi-Fi tablet hint must NOT tell user to dial *#*#5776733#*#*.
            val tabletLsposed = lsposedOpenHint(lang, hasTelephony = false)
            assertTrue(tabletLsposed.isNotBlank())
            assertFalse("Wi-Fi tablet LSPosed hint must omit dialer code in $lang: $tabletLsposed",
                tabletLsposed.contains("*#*#5776733#*#*"))

            // Phone hint keeps dialer code (zero regression).
            val phoneLsposed = lsposedOpenHint(lang, hasTelephony = true)
            assertTrue("Phone LSPosed hint must keep dialer code in $lang: $phoneLsposed",
                phoneLsposed.contains("*#*#5776733#*#*"))

            for (code in allReasonCodes) {
                val msg = unsupportedReasonText(code, lang)
                assertTrue("Blank reason text for $code in $lang", msg.isNotBlank())
            }
        }
    }

    @Test
    fun mainActivityRequiredScopesOmitsMiuiAodOnLcdTabletAndKeepsItOnOledPhone() {
        // LCD Wi-Fi tablet (Pad 8 Pro): main XSecurity screen must NOT request com.miui.aod,
        // com.android.phone, or com.android.mms (aligned with ScopeWriter & module/common.sh).
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        val tabletMainScopes = MainActivity.requiredScopes(
            aodOnly = false,
            values = emptyMap(),
            hasTelephony = DeviceCapabilities.hasTelephony(),
            hasMms = DeviceCapabilities.hasMmsApp(null),
            hasAod = DeviceCapabilities.hasAodHardware(),
        )
        assertFalse("LCD tablet XSecurity must not request com.miui.aod", "com.miui.aod" in tabletMainScopes)
        assertFalse("Wi-Fi tablet must not request com.android.phone", "com.android.phone" in tabletMainScopes)
        assertFalse("Wi-Fi tablet must not request com.android.mms", "com.android.mms" in tabletMainScopes)
        assertTrue("com.miui.securitycenter" in tabletMainScopes)
        assertTrue("com.android.systemui" in tabletMainScopes)

        // Explicit XAod panel (aodOnly = true) keeps com.miui.aod for :keyguardeditor,
        // while still skipping OLED-only AOD_FULLSCREEN -> com.android.settings on LCD.
        val tabletAodScopes = MainActivity.requiredScopes(
            aodOnly = true,
            values = mapOf(Features.AOD_FULLSCREEN to true, Features.AOD_KITS to true),
            hasTelephony = DeviceCapabilities.hasTelephony(),
            hasMms = DeviceCapabilities.hasMmsApp(null),
            hasAod = DeviceCapabilities.hasAodHardware(),
        )
        assertTrue("Explicit XAod panel must keep com.miui.aod", "com.miui.aod" in tabletAodScopes)
        assertTrue("com.android.systemui" in tabletAodScopes)
        assertTrue("system" in tabletAodScopes)
        assertFalse("LCD XAod panel must not request com.android.settings for fullscreen AOD",
            "com.android.settings" in tabletAodScopes)

        // OLED phone: zero regression — com.miui.aod, com.android.phone, and com.android.mms stay required.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        val phoneMainScopes = MainActivity.requiredScopes(
            aodOnly = false,
            values = emptyMap(),
            hasTelephony = DeviceCapabilities.hasTelephony(),
            hasMms = DeviceCapabilities.hasMmsApp(null),
            hasAod = DeviceCapabilities.hasAodHardware(),
        )
        assertTrue("OLED phone must require com.miui.aod", "com.miui.aod" in phoneMainScopes)
        assertTrue("Phone must require com.android.phone", "com.android.phone" in phoneMainScopes)
        assertTrue("Phone must require com.android.mms", "com.android.mms" in phoneMainScopes)

        val phoneAodScopes = MainActivity.requiredScopes(
            aodOnly = true,
            values = mapOf(Features.AOD_FULLSCREEN to true),
            hasTelephony = Features.allowTelephony(null),
            hasMms = Features.allowMms(null),
            hasAod = Features.allowAodHardware(),
        )
        assertTrue("com.miui.aod" in phoneAodScopes)
        assertTrue("com.android.settings" in phoneAodScopes)
    }

    @Test
    fun lcdNoMmsNoNfcPhoneUiAndScopesNeverHideAnything() {
        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.phoneDefault().toBuilder()
                .isTablet(false)
                .hasTelephony(false)
                .hasMmsApp(false)
                .hasNfcHce(false)
                .hasNfc(false)
                .hasVibrator(false)
                .hasAodHardware(false)
                .hasWirelessCharging(false)
                .hasStepCounter(false)
                .hasCameraFlash(false)
                .build()
        )
        val reasons = buildUnsupportedReasonsForCurrentDevice()
        assertTrue("LCD/no-NFC/no-MMS phone must have 0 unsupported reasons", reasons.isEmpty())

        for (aodOnly in listOf(false, true)) {
            val state = UiState(
                connected = true,
                aodOnly = aodOnly,
                unsupportedReasons = reasons,
                hasTelephony = Features.allowTelephony(null),
            )
            assertTrue("Phone UI keeps telephony mode", state.hasTelephony)
            assertEquals(sectionsFor(state).map { it.id }, visibleSupportedSections(state).map { it.id })
            assertTrue(unsupportedItems(sectionsFor(state), state).isEmpty())
        }

        val mainScopes = MainActivity.requiredScopes(
            aodOnly = false,
            values = emptyMap(),
            hasTelephony = Features.allowTelephony(null),
            hasMms = Features.allowMms(null),
            hasAod = Features.allowAodHardware(),
        )
        assertTrue("LCD phone must keep com.miui.aod", "com.miui.aod" in mainScopes)
        assertTrue("Phone must keep com.android.phone", "com.android.phone" in mainScopes)
        assertTrue("Phone must keep com.android.mms", "com.android.mms" in mainScopes)

        val aodScopes = MainActivity.requiredScopes(
            aodOnly = true,
            values = mapOf(Features.AOD_FULLSCREEN to true),
            hasTelephony = Features.allowTelephony(null),
            hasMms = Features.allowMms(null),
            hasAod = Features.allowAodHardware(),
        )
        assertTrue("com.miui.aod" in aodScopes)
        assertTrue("com.android.settings" in aodScopes)
    }

    @Test
    fun nightEyeProtectionSupportedOnPhonesAndTabletsWithFiveLanguageParity() {
        val systemItems = SECTIONS.first { it.id == "system" }.items.map { it.key }
        assertTrue("NIGHT_EYE_PROTECTION must be exposed in system section",
            Features.NIGHT_EYE_PROTECTION in systemItems)
        assertTrue("NIGHT_EYE_PROTECTION must be in Features.ALL",
            Features.NIGHT_EYE_PROTECTION in Features.ALL)

        for (preset in listOf(
            DeviceCapabilities.Snapshot.phoneDefault(),
            DeviceCapabilities.Snapshot.pad8ProPreset(),
            DeviceCapabilities.Snapshot.pad9ProMaxPreset(),
        )) {
            DeviceCapabilities.setTestOverride(preset)
            assertTrue("NIGHT_EYE_PROTECTION must stay supported on all form factors",
                Features.isSupported(null, Features.NIGHT_EYE_PROTECTION))
            assertFalse("NIGHT_EYE_PROTECTION must default to off",
                Features.defaultValue(Features.NIGHT_EYE_PROTECTION))
        }

        for (lang in AppLanguage.entries) {
            val line = textsFor(lang).features[Features.NIGHT_EYE_PROTECTION]
            assertNotNull("Missing NIGHT_EYE_PROTECTION text for $lang", line)
            assertTrue("Blank title for $lang", line!!.title.isNotBlank())
            assertTrue("Blank summary for $lang", line.summary.isNotBlank())
        }
    }

    @Test
    fun recorderSectionDefaultsScopesAndFiveLanguageTexts() {
        val recorderKeys = listOf(
            Features.REC_PAUSE,
            Features.REC_FPS_120,
            Features.REC_DRAW,
            Features.REC_HIDE_STATUS_BAR,
            Features.REC_HIDE_NOTIFICATIONS,
        )
        val section = SECTIONS.first { it.id == "recorder" }
        assertEquals(recorderKeys, section.items.map { it.key })

        for (key in recorderKeys) {
            assertTrue("$key must be in Features.ALL", key in Features.ALL)
            assertFalse("$key must default to off", Features.defaultValue(key))
            assertFalse("$key must be off in legacyDefault", Features.legacyDefault(key))
        }

        val offScopes = MainActivity.requiredScopes(
            aodOnly = false,
            values = emptyMap(),
            hasTelephony = true,
            hasMms = true,
            hasAod = true,
        )
        assertFalse("com.miui.screenrecorder must not be required when recorder switches and flagship are off",
            "com.miui.screenrecorder" in offScopes)

        for (key in recorderKeys) {
            val onScopes = MainActivity.requiredScopes(
                aodOnly = false,
                values = mapOf(key to true),
                hasTelephony = true,
                hasMms = true,
                hasAod = true,
            )
            assertTrue("com.miui.screenrecorder must be required when $key is enabled",
                "com.miui.screenrecorder" in onScopes)
        }

        for (lang in AppLanguage.entries) {
            val t = textsFor(lang)
            val secTitle = t.sections["recorder"]
            assertNotNull("Missing recorder section title for $lang", secTitle)
            assertTrue("Blank recorder section title for $lang", secTitle!!.isNotBlank())
            for (key in recorderKeys) {
                val line = t.features[key]
                assertNotNull("Missing $key text for $lang", line)
                assertTrue("Blank title for $key in $lang", line!!.title.isNotBlank())
                assertTrue("Blank summary for $key in $lang", line.summary.isNotBlank())
            }
        }
    }
}
