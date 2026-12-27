package io.github.leekin2.xapps

import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xnotify.SettingsActivity
import io.github.leekin2.xsecurity.Features
import io.github.leekin2.xsecurity.ui.AppLanguage
import io.github.leekin2.xsecurity.ui.SECTIONS
import io.github.leekin2.xsecurity.ui.textsFor
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets

/** Unit tests for ConfigBackup (all 4 parts + 1.0.10 keys + corruption/rollback) and app core security. */
class AppCoreAndConfigBackupTest {

    @Before
    fun setUp() {
        DeviceCapabilities.setTestOverride(null)
    }

    @After
    fun tearDown() {
        DeviceCapabilities.setTestOverride(null)
    }

    private class FakeSharedPreferences(
        initial: Map<String, Any?> = emptyMap(),
        var failNextCommit: Boolean = false,
    ) : SharedPreferences {
        private val store = LinkedHashMap<String, Any?>(initial)

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(store)
        override fun getString(key: String?, defValue: String?): String? = store[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (store[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = store[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = store[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = store[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = store.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private var clearAll = false
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()

            override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) updates[key] = values?.let { LinkedHashSet(it) }
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true; updates.clear(); removals.clear() }
            override fun apply() { commit() }
            override fun commit(): Boolean {
                if (failNextCommit) {
                    failNextCommit = false
                    return false
                }
                if (clearAll) store.clear()
                for (r in removals) store.remove(r)
                for ((k, v) in updates) {
                    if (v == null) store.remove(k) else store[k] = v
                }
                return true
            }
        }
    }

    private fun publicStaticStringConstants(clazz: Class<*>, exclude: Set<String> = emptySet()): Set<String> {
        val result = LinkedHashSet<String>()
        for (f in clazz.declaredFields) {
            val mod = f.modifiers
            if (Modifier.isPublic(mod) && Modifier.isStatic(mod) && Modifier.isFinal(mod)
                && f.type == String::class.java && f.name !in exclude
            ) {
                val value = f.get(null) as? String
                if (value != null) result.add(value)
            }
        }
        return result
    }

    @Test
    fun schemaCoversAllFourPartsAndAll1010Keys() {
        val partKeys = publicStaticStringConstants(Parts::class.java, exclude = setOf("GROUP"))
        assertEquals(partKeys, ConfigBackup.schemaKeys(Parts.GROUP))

        val xgoogleKeys = publicStaticStringConstants(FeaturePolicy::class.java)
        // Live Caption depends on app copies staged on this device, so backups leave its switch alone.
        assertEquals(xgoogleKeys - FeaturePolicy.LIVE_CAPTION, ConfigBackup.schemaKeys("xgoogle"))

        val xsecurityConstants = publicStaticStringConstants(Features::class.java, exclude = setOf("GROUP"))
        val xsecuritySchema = ConfigBackup.schemaKeys("xsecurity")
        val missingSecurity = xsecurityConstants - xsecuritySchema
        assertTrue("Missing XSecurity/XAod keys in ConfigBackup: $missingSecurity", missingSecurity.isEmpty())
        assertTrue(Features.BACKUP_CALLING in xsecuritySchema)
        assertTrue(Features.NET_ACCEL_ALL_APPS in xsecuritySchema)
        assertTrue(Features.HOME_SEARCH_GOOGLE in xsecuritySchema)
        assertTrue(Features.AOD_KITS_Y in xsecuritySchema)
        assertTrue(Features.AOD_CHARGING_POS in xsecuritySchema)
        assertTrue(Features.AOD_KITS_GRID in xsecuritySchema)
        assertTrue(Features.AOD_KITS_CELLS in xsecuritySchema)
        assertTrue(Features.AOD_KITS_STYLES in xsecuritySchema)
        assertTrue(Features.AOD_KIT_LIST in xsecuritySchema)
        assertTrue(Features.CLIPBOARD_APPS in xsecuritySchema)
        assertTrue("enhanced_keyboard_compact" in xsecuritySchema)

        val xnotifyKeys = setOf(
            SettingsActivity.FORWARD,
            SettingsActivity.REPLY,
            SettingsActivity.MUSIC_SPECTRUM,
            SettingsActivity.CHARGE_ISLAND,
            SettingsActivity.CLEAR_PARTICLES,
            SettingsActivity.ROUND_CLEAR,
            SettingsActivity.CUSTOM_CARRIER,
            SettingsActivity.CARRIER_TEXT,
        )
        assertEquals(xnotifyKeys, ConfigBackup.schemaKeys("settings"))
    }

    @Test
    fun exportAndImportRoundtripsAllGroupsAndPreservesDeviceLocalKeys() {
        val source = mapOf(
            Parts.GROUP to FakeSharedPreferences(mapOf(
                Parts.GOOGLE to true,
                Parts.SECURITY to true,
                Parts.NOTIFY to false,
                Parts.AOD to true,
            )),
            "xgoogle" to FakeSharedPreferences(mapOf(
                FeaturePolicy.NAVIGATION to true,
                FeaturePolicy.WALLET to true,
                FeaturePolicy.LIVE_CAPTION to true,
                "companion_ready" to true,
            )),
            "xsecurity" to FakeSharedPreferences(mapOf(
                Features.BACKUP_CALLING to true,
                Features.NET_ACCEL_ALL_APPS to true,
                Features.HOME_SEARCH_GOOGLE to true,
                Features.AOD_KITS to true,
                Features.AOD_KITS_ON_AOD to true,
                Features.AOD_KITS_Y to 340,
                Features.AOD_CHARGING_POS to 160,
                Features.AOD_KITS_GRID to "WIDE",
                Features.AOD_KITS_CELLS to "steps@0,battery@2",
                Features.AOD_KITS_STYLES to "classic_1|COMPACT|320|steps@0,battery@3",
                Features.AOD_KIT_LIST to setOf("0:steps", "1:battery"),
                Features.CLIPBOARD_APPS to setOf("com.whatsapp", "org.telegram.messenger"),
                Features.CHARGE_LIMIT_PERCENT to 85,
            )),
            "settings" to FakeSharedPreferences(mapOf(
                SettingsActivity.MUSIC_SPECTRUM to true,
                SettingsActivity.CLEAR_PARTICLES to true,
                SettingsActivity.CUSTOM_CARRIER to true,
                SettingsActivity.CARRIER_TEXT to "HyperOS",
            )),
        )

        val (json, exportResult) = ConfigBackup.exportJson { source[it] }
        assertEquals(4, exportResult.groups)
        assertFalse("companion_ready must never be exported", json.contains("companion_ready"))
        assertFalse("live_caption must never be exported", json.contains(FeaturePolicy.LIVE_CAPTION))

        val target = mapOf(
            Parts.GROUP to FakeSharedPreferences(),
            "xgoogle" to FakeSharedPreferences(mapOf("companion_ready" to false, FeaturePolicy.LIVE_CAPTION to true)),
            "xsecurity" to FakeSharedPreferences(),
            "settings" to FakeSharedPreferences(),
        )

        val importResult = ConfigBackup.importJson({ target[it] }, json)
        assertEquals(4, importResult.groups)
        assertEquals(exportResult.entries, importResult.entries)

        assertEquals(false, target[Parts.GROUP]!!.getBoolean(Parts.NOTIFY, true))
        assertEquals(true, target["xgoogle"]!!.getBoolean(FeaturePolicy.WALLET, false))
        assertEquals(false, target["xgoogle"]!!.getBoolean("companion_ready", true))
        assertEquals("This device's own Live Caption choice must survive a restore",
            true, target["xgoogle"]!!.getBoolean(FeaturePolicy.LIVE_CAPTION, false))
        assertEquals(true, target["xsecurity"]!!.getBoolean(Features.BACKUP_CALLING, false))
        assertEquals(true, target["xsecurity"]!!.getBoolean(Features.NET_ACCEL_ALL_APPS, false))
        assertEquals(true, target["xsecurity"]!!.getBoolean(Features.HOME_SEARCH_GOOGLE, false))
        assertEquals(340, target["xsecurity"]!!.getInt(Features.AOD_KITS_Y, 0))
        assertEquals(160, target["xsecurity"]!!.getInt(Features.AOD_CHARGING_POS, 0))
        assertEquals("WIDE", target["xsecurity"]!!.getString(Features.AOD_KITS_GRID, null))
        assertEquals("steps@0,battery@2", target["xsecurity"]!!.getString(Features.AOD_KITS_CELLS, null))
        assertEquals("classic_1|COMPACT|320|steps@0,battery@3", target["xsecurity"]!!.getString(Features.AOD_KITS_STYLES, null))
        assertEquals(setOf("0:steps", "1:battery"), target["xsecurity"]!!.getStringSet(Features.AOD_KIT_LIST, null))
        assertEquals(85, target["xsecurity"]!!.getInt(Features.CHARGE_LIMIT_PERCENT, 0))
        assertEquals("HyperOS", target["settings"]!!.getString(SettingsActivity.CARRIER_TEXT, null))
    }

    @Test
    fun corruptedAndMalformedBackupsNeverWipeRemotePrefs() {
        val prefs = mapOf(
            "xsecurity" to FakeSharedPreferences(mapOf(
                Features.FIND_DEVICE to true,
                Features.AOD_KITS_Y to 250,
            )),
        )

        // Broken JSON
        for (bad in listOf("", "not json", "{unterminated", "[]", "{\"format\":\"wrong\",\"version\":1,\"groups\":{}}")) {
            try {
                ConfigBackup.importJson({ prefs[it] }, bad)
                fail("Expected exception for input: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(true, prefs["xsecurity"]!!.getBoolean(Features.FIND_DEVICE, false))
        assertEquals(250, prefs["xsecurity"]!!.getInt(Features.AOD_KITS_Y, 0))

        // Group containing ONLY malformed / out-of-range entries must be rejected instead of clearing remote prefs!
        val allBadGroup = JSONObject()
            .put("format", "xapps-backup")
            .put("version", 1)
            .put("groups", JSONObject().put("xsecurity", JSONObject()
                .put(Features.FIND_DEVICE, JSONObject().put("t", "s").put("v", "not_a_bool"))
                .put(Features.AOD_KITS_Y, JSONObject().put("t", "i").put("v", -999))
            ))
            .toString()
        try {
            ConfigBackup.importJson({ prefs[it] }, allBadGroup)
            fail("Expected corrupted group to be rejected")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(true, prefs["xsecurity"]!!.getBoolean(Features.FIND_DEVICE, false))
        assertEquals(250, prefs["xsecurity"]!!.getInt(Features.AOD_KITS_Y, 0))

        // Group containing ONLY unknown keys must also be rejected instead of clearing existing prefs.
        val allUnknownGroup = JSONObject()
            .put("format", "xapps-backup")
            .put("version", 1)
            .put("groups", JSONObject().put("xsecurity", JSONObject()
                .put("completely_unknown_future_key", JSONObject().put("t", "b").put("v", true))
            ))
            .toString()
        try {
            ConfigBackup.importJson({ prefs[it] }, allUnknownGroup)
            fail("Expected unknown-only group to be rejected")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(true, prefs["xsecurity"]!!.getBoolean(Features.FIND_DEVICE, false))
        assertEquals(250, prefs["xsecurity"]!!.getInt(Features.AOD_KITS_Y, 0))
    }

    @Test
    fun partialValidBackupSkipsUnknownAndOutOfRangeEntriesCleanly() {
        val prefs = mapOf("xsecurity" to FakeSharedPreferences())
        val mixed = JSONObject()
            .put("format", "xapps-backup")
            .put("version", 1L)
            .put("groups", JSONObject().put("xsecurity", JSONObject()
                .put(Features.BACKUP_CALLING, JSONObject().put("t", "b").put("v", true))
                .put(Features.CHARGE_LIMIT_PERCENT, JSONObject().put("t", "i").put("v", 999)) // out of range -> skipped
                .put("future_unknown_key", JSONObject().put("t", "b").put("v", true)) // unknown -> skipped
            ))
            .toString()

        val result = ConfigBackup.importJson({ prefs[it] }, mixed)
        assertEquals(1, result.groups)
        assertEquals(1, result.entries)
        assertEquals(true, prefs["xsecurity"]!!.getBoolean(Features.BACKUP_CALLING, false))
        assertFalse(prefs["xsecurity"]!!.contains(Features.CHARGE_LIMIT_PERCENT))
        assertFalse(prefs["xsecurity"]!!.contains("future_unknown_key"))
    }

    @Test
    fun rollbackRestoresAllEarlierGroupsWhenCommitFails() {
        val xapps = FakeSharedPreferences(mapOf(Parts.GOOGLE to true))
        val xgoogle = FakeSharedPreferences(mapOf(FeaturePolicy.WALLET to false, "companion_ready" to true))
        val xsecurity = FakeSharedPreferences(mapOf(Features.FIND_DEVICE to true), failNextCommit = true)
        val map = mapOf(Parts.GROUP to xapps, "xgoogle" to xgoogle, "xsecurity" to xsecurity)

        val backup = JSONObject()
            .put("format", "xapps-backup")
            .put("version", 1)
            .put("groups", JSONObject()
                .put(Parts.GROUP, JSONObject().put(Parts.GOOGLE, JSONObject().put("t", "b").put("v", false)))
                .put("xgoogle", JSONObject().put(FeaturePolicy.WALLET, JSONObject().put("t", "b").put("v", true)))
                .put("xsecurity", JSONObject().put(Features.FIND_DEVICE, JSONObject().put("t", "b").put("v", false)))
            ).toString()

        try {
            ConfigBackup.importJson({ map[it] }, backup)
            fail("Expected IOException on failed commit")
        } catch (_: IOException) {
        }

        // Earlier groups MUST be rolled back cleanly!
        assertEquals(true, xapps.getBoolean(Parts.GOOGLE, false))
        assertEquals(false, xgoogle.getBoolean(FeaturePolicy.WALLET, true))
        assertEquals(true, xgoogle.getBoolean("companion_ready", false))
        assertEquals(true, xsecurity.getBoolean(Features.FIND_DEVICE, false))
    }

    @Test
    fun readBoundedUtf8EnforcesMaximumSizeAndStripsBom() {
        val small = ConfigBackup.readBoundedUtf8(ByteArrayInputStream("hello".toByteArray(StandardCharsets.UTF_8)), 16)
        assertEquals("hello", small)

        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "{\"ok\":true}".toByteArray(StandardCharsets.UTF_8)
        assertEquals("{\"ok\":true}", ConfigBackup.readBoundedUtf8(ByteArrayInputStream(bomBytes), 64))

        val target = mapOf("settings" to FakeSharedPreferences())
        val bomJson = "\uFEFF" + JSONObject()
            .put("format", "xapps-backup")
            .put("version", 1)
            .put("groups", JSONObject().put("settings", JSONObject()
                .put(SettingsActivity.MUSIC_SPECTRUM, JSONObject().put("t", "b").put("v", true))
            ))
            .toString()
        val imported = ConfigBackup.importJson({ target[it] }, bomJson)
        assertEquals(1, imported.entries)
        assertTrue(target["settings"]!!.getBoolean(SettingsActivity.MUSIC_SPECTRUM, false))

        try {
            ConfigBackup.readBoundedUtf8(ByteArrayInputStream(ByteArray(32) { 'a'.code.toByte() }), 16)
            fail("Expected size limit rejection")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun guardedXposedProviderUidAndPackageChecks() {
        val myUid = 10250
        assertTrue(GuardedXposedProvider.isPrivilegedUid(0, myUid))
        assertTrue(GuardedXposedProvider.isPrivilegedUid(Process.SYSTEM_UID, myUid))
        assertTrue(GuardedXposedProvider.isPrivilegedUid(100_000 + Process.SYSTEM_UID, myUid))
        assertTrue(GuardedXposedProvider.isPrivilegedUid(999 * 100_000 + Process.SYSTEM_UID, myUid))
        assertTrue(GuardedXposedProvider.isPrivilegedUid(myUid, myUid))
        assertFalse(GuardedXposedProvider.isPrivilegedUid(-1, myUid))
        assertFalse(GuardedXposedProvider.isPrivilegedUid(10251, myUid))
        assertFalse(GuardedXposedProvider.isPrivilegedUid(100_000 + 10250, myUid))

        assertTrue(GuardedXposedProvider.isTrustedWakePackageName("com.android.systemui"))
        assertTrue(GuardedXposedProvider.isTrustedWakePackageName("com.milink.service"))
        assertTrue(GuardedXposedProvider.isTrustedWakePackageName("com.milink.crossdeviceservice"))
        assertFalse(GuardedXposedProvider.isTrustedWakePackageName("com.evil.app"))
        assertFalse(GuardedXposedProvider.isTrustedWakePackageName(null))
    }

    @Test
    fun gameInstallReceiverPackageValidationRejectsInjection() {
        assertTrue(GameInstallReceiver.isValidPackageName("com.miHoYo.GenshinImpact"))
        assertFalse(GameInstallReceiver.isValidPackageName(null))
        assertFalse(GameInstallReceiver.isValidPackageName(""))
        assertFalse(GameInstallReceiver.isValidPackageName("singleword"))
        assertFalse(GameInstallReceiver.isValidPackageName("com.game; id"))
        assertFalse(GameInstallReceiver.isValidPackageName("com.game\$(id)"))
        assertFalse(GameInstallReceiver.isValidPackageName("a." + "b".repeat(260)))
    }

    @Test
    fun appInfoButtonsInheritsAppInfoOnUpgradeUntilExplicitlySet() {
        // Fresh install: neither key stored -> false
        assertFalse(Features.read(FakeSharedPreferences(), Features.APP_INFO_BUTTONS))
        // Upgrade from 1.0.9 where APP_INFO=true and APP_INFO_BUTTONS was never written -> inherits true
        val upgraded = FakeSharedPreferences(mapOf(Features.APP_INFO to true))
        assertTrue(Features.read(upgraded, Features.APP_INFO_BUTTONS))
        // Explicit APP_INFO_BUTTONS=false must override APP_INFO=true
        val disabled = FakeSharedPreferences(mapOf(Features.APP_INFO to true, Features.APP_INFO_BUTTONS to false))
        assertFalse(Features.read(disabled, Features.APP_INFO_BUTTONS))
        // Explicit APP_INFO_BUTTONS=true must override APP_INFO=false
        val enabled = FakeSharedPreferences(mapOf(Features.APP_INFO to false, Features.APP_INFO_BUTTONS to true))
        assertTrue(Features.read(enabled, Features.APP_INFO_BUTTONS))
        // Null prefs falls back cleanly to default (false)
        assertFalse(Features.read(null, Features.APP_INFO_BUTTONS))
    }

    @Test
    fun xsecurityFiveLocaleTextsCoverEveryUiModelItemWithoutEmojis() {
        val modelKeys = SECTIONS.flatMap { it.items }.map { it.key }
        assertEquals("Duplicate keys in XSecurity Model.SECTIONS", modelKeys.size, modelKeys.toSet().size)
        val recorderKeys = listOf(
            Features.REC_PAUSE,
            Features.REC_FPS_120,
            Features.REC_DRAW,
            Features.REC_HIDE_STATUS_BAR,
            Features.REC_HIDE_NOTIFICATIONS,
        )
        val recorderSection = SECTIONS.first { it.id == "recorder" }
        assertEquals(recorderKeys, recorderSection.items.map { it.key })
        for (key in recorderKeys) {
            assertFalse("Recorder switch $key must default to off", Features.defaultValue(key))
            assertFalse("Recorder switch $key must read false on fresh prefs", Features.read(FakeSharedPreferences(), key))
        }
        for (lang in AppLanguage.entries) {
            val t = textsFor(lang)
            for (sec in SECTIONS) {
                val secTitle = t.sections[sec.id]
                assertNotNull("Missing section title ${sec.id} for $lang", secTitle)
                assertTrue("Blank section title ${sec.id} for $lang", secTitle!!.isNotBlank())
            }
            for (key in modelKeys) {
                val line = t.features[key]
                assertNotNull("Missing feature text $key for $lang", line)
                assertTrue("Blank feature title $key for $lang", line!!.title.isNotBlank())
                (line.title + line.summary).codePoints().forEach { cp ->
                    assertFalse(
                        "Emoji found in $lang/$key",
                        cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27BF || cp == 0xFE0E || cp == 0xFE0F || cp == 0x200D,
                    )
                }
            }
        }
    }

    @Test
    fun partsAodDefaultsFollowAodHardware() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        assertTrue(Parts.defaultEnabled(Parts.AOD))
        assertTrue(Parts.defaultEnabled(Parts.GOOGLE))
        assertTrue(Parts.defaultEnabled(Parts.SECURITY))
        assertTrue(Parts.defaultEnabled(Parts.NOTIFY))
        assertTrue(Parts.isEnabled(FakeSharedPreferences(), Parts.AOD))

        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        assertFalse(Parts.defaultEnabled(Parts.AOD))
        assertTrue(Parts.defaultEnabled(Parts.GOOGLE))
        assertTrue(Parts.defaultEnabled(Parts.SECURITY))
        assertTrue(Parts.defaultEnabled(Parts.NOTIFY))
        assertFalse(Parts.isEnabled(FakeSharedPreferences(), Parts.AOD))
        assertFalse(Parts.isEnabled(null, Parts.AOD))
        // Explicit user opt-in on LCD tablet (for :keyguardeditor / lock kits) is respected.
        assertTrue(Parts.isEnabled(FakeSharedPreferences(mapOf(Parts.AOD to true)), Parts.AOD))
    }

    @Test
    fun scopeWriterFiltersCapabilitiesAndNoDexPackages() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        assertFalse(ScopeWriter.hasCapabilityForPackage(null, "com.android.phone"))
        assertFalse(ScopeWriter.hasCapabilityForPackage(null, "com.android.mms"))
        assertFalse(ScopeWriter.hasCapabilityForPackage(null, "com.miui.aod", false))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.miui.aod", true))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.miui.securitycenter"))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.miui.backup"))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "system"))

        val installed = setOf(
            "com.android.systemui",
            "com.android.phone",
            "com.miui.aod",
            "com.miui.securitycenter",
            "com.miui.backup",
            "com.google.android.apps.photos",
            "com.google.android.gms",
            "com.miui.home",
        )
        val filteredDefault = ScopeWriter.filterDefaultScopes(
            listOf("system", "com.android.systemui", "com.android.phone", "com.android.mms",
                "com.miui.aod", "com.miui.securitycenter", "com.miui.backup", "com.google.android.apps.photos"),
            installed,
            null,
            false,
        )
        assertEquals(
            listOf("system", "com.android.systemui", "com.miui.securitycenter", "com.miui.backup"),
            filteredDefault,
        )

        val filteredCopied = ScopeWriter.filterCopiedScopes(
            listOf("com.android.phone", "com.android.mms", "com.miui.aod", "com.miui.player",
                "com.google.android.gms", "com.miui.home", "com.google.android.apps.photos", "com.miui.backup"),
            installed,
            null,
            false,
        )
        assertEquals(listOf("com.google.android.apps.photos", "com.miui.backup"), filteredCopied)

        // Pure Flutter AOT packages (FLAG_HAS_CODE == 0) must be excluded.
        val appFlags = mapOf(
            "com.miui.gallery" to ApplicationInfo.FLAG_SYSTEM,
            "com.miui.home" to ApplicationInfo.FLAG_SYSTEM,
            "com.miui.securitycenter" to (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_HAS_CODE),
        )
        val lookup = ScopeWriter.AppInfoLookup { pkg ->
            val flags = appFlags[pkg] ?: throw PackageManager.NameNotFoundException(pkg)
            ApplicationInfo().apply {
                packageName = pkg
                this.flags = flags
            }
        }
        assertFalse(ScopeWriter.hasCapabilityForPackage(null, "com.miui.gallery", false, lookup))
        assertFalse(ScopeWriter.hasCapabilityForPackage(null, "com.miui.home", false, lookup))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.miui.securitycenter", false, lookup))
        assertFalse(ScopeWriter.hasCapabilityForPackage(null, "com.uninstalled.pkg", false, lookup))
        assertFalse(ScopeWriter.hasDexCode(ApplicationInfo().apply { flags = ApplicationInfo.FLAG_SYSTEM }))
        assertTrue(ScopeWriter.hasDexCode(ApplicationInfo().apply { flags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_HAS_CODE }))

        // Phone preset retains phone/mms/aod scopes with zero regressions.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.android.phone"))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.android.mms"))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.miui.aod"))
    }

    @Test
    fun scopeWriterPruneFlagParsesAndOnlyAppliesOnTablets() {
        val parsed = ScopeWriter.parseOptionalFlags(
            arrayOf(
                "db", "apk", "0", "pkgs.txt",
                "io.github.leekin2.xgoogle",
                "--disable", "io.github.leekin2.xsecurity",
                "--prune", "com.android.phone", "com.miui.gallery", "system", "bad;pkg",
            ),
            4,
        )
        assertEquals(listOf("io.github.leekin2.xgoogle"), parsed.oldModules)
        assertEquals(listOf("io.github.leekin2.xsecurity"), parsed.disableModules)
        assertEquals(listOf("com.android.phone", "com.miui.gallery", "system", "bad;pkg"), parsed.prunePackages)

        // On tablets, valid non-system packages are resolved for pruning.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        assertEquals(
            setOf("com.android.phone", "com.miui.gallery"),
            ScopeWriter.resolvePruneTargets(parsed.prunePackages),
        )

        // On phones, pruning is ALWAYS empty even if --prune was passed.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        assertTrue(ScopeWriter.resolvePruneTargets(parsed.prunePackages).isEmpty())
    }

    @Test
    fun configBackupFiltersUnsupportedKeysOnPad8ProAndCountsSkipped() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        val phoneSource = mapOf(
            Parts.GROUP to FakeSharedPreferences(mapOf(
                Parts.GOOGLE to true,
                Parts.SECURITY to true,
                Parts.NOTIFY to true,
                Parts.AOD to true,
            )),
            "xgoogle" to FakeSharedPreferences(mapOf(
                FeaturePolicy.NAVIGATION to true,
                FeaturePolicy.HEY_GOOGLE_DSP to true,
                FeaturePolicy.WALLET to true,
                FeaturePolicy.CIRCLE_VIBRATE to true,
            )),
            "xsecurity" to FakeSharedPreferences(mapOf(
                Features.IMS_ICONS to true,
                Features.SIM_MENUS to false,
                Features.BACKUP_CALLING to true,
                Features.DAILY_DATA_LIMIT to true,
                Features.NET_QUOTA_KEEP to true,
                Features.MMS_ADS to true,
                Features.NOTIFY_SHORT_VIBRATION to true,
                Features.SUPER_WIRELESS to true,
                Features.AOD_ALL to true,
                Features.AOD_KITS_ON_AOD to true,
                Features.AOD_EDITOR_UNLOCK to true,
                Features.AOD_KITS to true,
                Features.HOME_SEARCH_GOOGLE to true,
            )),
            "settings" to FakeSharedPreferences(mapOf(
                SettingsActivity.FORWARD to true,
                SettingsActivity.MUSIC_SPECTRUM to true,
            )),
        )
        val (json, exportResult) = ConfigBackup.exportJson { phoneSource[it] }

        // Restore that phone backup onto a Xiaomi Pad 8 Pro.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        val tabletTarget = mapOf(
            Parts.GROUP to FakeSharedPreferences(),
            "xgoogle" to FakeSharedPreferences(),
            "xsecurity" to FakeSharedPreferences(),
            "settings" to FakeSharedPreferences(),
        )
        val importResult = ConfigBackup.importJson({ tabletTarget[it] }, json)

        // 11 unsupported true keys must be forced to false and counted in skippedUnsupportedCount:
        // WALLET, CIRCLE_VIBRATE, IMS_ICONS, BACKUP_CALLING, DAILY_DATA_LIMIT,
        // NET_QUOTA_KEEP, MMS_ADS, NOTIFY_SHORT_VIBRATION, SUPER_WIRELESS, AOD_ALL, AOD_KITS_ON_AOD.
        // Parts.AOD stays true on LCD tablets so restored lock screen editor & kits remain active.
        assertEquals(11, importResult.skippedUnsupportedCount)
        assertEquals(exportResult.entries - 11, importResult.entries)

        assertTrue(tabletTarget[Parts.GROUP]!!.getBoolean(Parts.AOD, false))
        assertTrue(tabletTarget[Parts.GROUP]!!.getBoolean(Parts.GOOGLE, false))
        assertFalse(tabletTarget["xgoogle"]!!.getBoolean(FeaturePolicy.WALLET, true))
        assertFalse(tabletTarget["xgoogle"]!!.getBoolean(FeaturePolicy.CIRCLE_VIBRATE, true))
        assertTrue(tabletTarget["xgoogle"]!!.getBoolean(FeaturePolicy.HEY_GOOGLE_DSP, false))
        assertTrue(tabletTarget["xgoogle"]!!.getBoolean(FeaturePolicy.NAVIGATION, false))

        val xs = tabletTarget["xsecurity"]!!
        assertFalse(xs.getBoolean(Features.IMS_ICONS, true))
        assertFalse(xs.getBoolean(Features.SIM_MENUS, true))
        assertFalse(xs.getBoolean(Features.BACKUP_CALLING, true))
        assertFalse(xs.getBoolean(Features.DAILY_DATA_LIMIT, true))
        assertFalse(xs.getBoolean(Features.NET_QUOTA_KEEP, true))
        assertFalse(xs.getBoolean(Features.MMS_ADS, true))
        assertFalse(xs.getBoolean(Features.NOTIFY_SHORT_VIBRATION, true))
        assertFalse(xs.getBoolean(Features.SUPER_WIRELESS, true))
        assertFalse(xs.getBoolean(Features.AOD_ALL, true))
        assertFalse(xs.getBoolean(Features.AOD_KITS_ON_AOD, true))
        assertTrue(xs.getBoolean(Features.AOD_EDITOR_UNLOCK, false))
        assertTrue(xs.getBoolean(Features.AOD_KITS, false))
        assertTrue(xs.getBoolean(Features.HOME_SEARCH_GOOGLE, false))

        val xn = tabletTarget["settings"]!!
        assertTrue(xn.getBoolean(SettingsActivity.FORWARD, false))
        assertTrue(xn.getBoolean(SettingsActivity.MUSIC_SPECTRUM, false))
    }

    @Test
    fun deviceCapabilitiesExactKeyCrossCheckAgainstFeaturesAndFeaturePolicy() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())

        val expectedTelephony = listOf(
            Features.IMS_ICONS, Features.SIM_MENUS, Features.BACKUP_CALLING,
            Features.SIM_SUCCESS_DIALOG_OFF, Features.DAILY_DATA_LIMIT,
            Features.NET_QUOTA_KEEP, Features.NET_HOTSPOT_KEEP,
            Features.PRIVACY_OPERATOR, Features.PRIVACY_TELECOM,
            Features.KASHI_CALL_ALL, Features.CALL_TOOLBOX, Features.CALL_NOISE_REDUCTION,
        )
        for (key in expectedTelephony) {
            assertEquals(
                "Expected NO_TELEPHONY for $key",
                DeviceCapabilities.REASON_NO_TELEPHONY,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, key),
            )
        }

        val expectedMms = listOf(
            Features.MMS_ADS, Features.MMS_FRAUD, Features.MMS_OVERSEAS,
            Features.MMS_OLD_DEVICE, Features.MMS_COPY_CODE,
        )
        for (key in expectedMms) {
            assertEquals(
                "Expected NO_MMS for $key",
                DeviceCapabilities.REASON_NO_MMS,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, key),
            )
        }

        assertEquals(
            DeviceCapabilities.REASON_NO_VIBRATOR,
            DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, Features.NOTIFY_SHORT_VIBRATION),
        )
        assertEquals(
            DeviceCapabilities.REASON_NO_WIRELESS_CHARGING,
            DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, Features.SUPER_WIRELESS),
        )

        val expectedAodHw = listOf(
            Features.AOD_ALL, Features.AOD_FULLSCREEN, Features.AOD_FLAGSHIP,
            Features.AOD_BURNIN, Features.AOD_TIMEOUT, Features.AOD_BATTERY_CUTOFF,
            Features.AOD_DARK_OFF, Features.AOD_GRAYSCALE, Features.AOD_GLOW,
            Features.AOD_CHARGING, Features.AOD_NOW_PLAYING, Features.AOD_SCREEN_STATE,
            Features.AOD_PERF_LEVEL, Features.AOD_SMART_SENSOR,
            Features.AOD_STANDARD_SENSORS, Features.AOD_KITS_ON_AOD,
        )
        for (key in expectedAodHw) {
            assertEquals(
                "Expected NO_AOD for $key",
                DeviceCapabilities.REASON_NO_AOD,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, key),
            )
        }

        val expectedLcdKept = listOf(
            Features.AOD_EDITOR_UNLOCK, Features.AOD_LUNAR, Features.AOD_KITS,
            Features.AOD_KIT_LIST, Features.AOD_KITS_HIDE_NOTIF,
            Features.AOD_KITS_Y, Features.AOD_KITS_GRID, Features.AOD_KITS_SQUARE,
        )
        for (key in expectedLcdKept) {
            assertTrue(
                "Expected LCD tablet to keep $key",
                DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, key),
            )
        }

        assertEquals(
            DeviceCapabilities.REASON_NO_NFC,
            DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XGOOGLE, FeaturePolicy.WALLET),
        )
        assertEquals(
            DeviceCapabilities.REASON_NO_VIBRATOR,
            DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XGOOGLE, FeaturePolicy.CIRCLE_VIBRATE),
        )
    }

    @Test
    fun configBackupClearsHyperOsSettingsWhenGooglePartRestoredDisabled() {
        val disabledActions = ConfigBackup.resolvePostRestoreActions(
            googleEnabled = false,
            xgooglePrefs = null,
            isHyperOs = true,
        )
        assertTrue(disabledActions.removeWalletScope)
        assertTrue(disabledActions.applyHyperOs)
        assertFalse(disabledActions.powerOn)
        assertFalse(disabledActions.navOn)
        assertFalse(disabledActions.walletOn)
        assertFalse(disabledActions.dspOn)

        val nonHyperOsDisabled = ConfigBackup.resolvePostRestoreActions(
            googleEnabled = false,
            xgooglePrefs = null,
            isHyperOs = false,
        )
        assertTrue(nonHyperOsDisabled.removeWalletScope)
        assertFalse(nonHyperOsDisabled.applyHyperOs)

        val enabledNoXgoogleGroup = ConfigBackup.resolvePostRestoreActions(
            googleEnabled = true,
            xgooglePrefs = null,
            isHyperOs = true,
        )
        assertFalse(enabledNoXgoogleGroup.removeWalletScope)
        assertFalse(enabledNoXgoogleGroup.applyHyperOs)
    }

    @Test
    fun scopeWriterKeepsComMiuiAodOnLcdTabletWhenAodOrQuickEntriesEnabled() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset())
        val tmpDir = java.nio.file.Files.createTempDirectory("xapps-scope-test").toFile()
        try {
            val hubFile = File(tmpDir, "xapps_hub_switches.xml")
            val xgFile = File(tmpDir, "xgoogle_ui.xml")

            assertFalse(ScopeWriter.isAodScopeRequested(hubFile, xgFile))

            hubFile.writeText("<map><boolean name=\"aod\" value=\"true\" /></map>", StandardCharsets.UTF_8)
            assertTrue(ScopeWriter.isAodScopeRequested(hubFile, xgFile))

            hubFile.writeText("<map><boolean name=\"aod\" value=\"false\" /></map>", StandardCharsets.UTF_8)
            assertFalse(ScopeWriter.isAodScopeRequested(hubFile, xgFile))

            xgFile.writeText("<map><boolean name=\"feature_quick_entries\" value=\"true\" /></map>", StandardCharsets.UTF_8)
            assertTrue(ScopeWriter.isAodScopeRequested(hubFile, xgFile))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun gameInstallReceiverEnforcesActionGppGateAndPackageValidation() {
        val receiver = GameInstallReceiver()
        val stubContext = object : ContextWrapper(null) {}

        class TrackingIntent(
            private val fakeAction: String?,
            private val pkgExtra: String? = null,
            private val throwOnExtra: Boolean = false,
        ) : Intent() {
            var actionReads = 0
            var extraReads = 0

            override fun getAction(): String? {
                actionReads++
                return fakeAction
            }

            override fun getStringExtra(name: String?): String? {
                extraReads++
                if (throwOnExtra) throw RuntimeException("malformed parcel")
                return if (name == GameInstallReceiver.EXTRA_PACKAGE) pkgExtra else null
            }
        }

        // 1. Unrelated action returns immediately without reaching GPP gate or reading extras.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        val wrongAction = TrackingIntent("io.github.leekin2.xapps.OTHER", "bad;pkg")
        receiver.onReceive(stubContext, wrongAction)
        assertEquals(1, wrongAction.actionReads)
        assertEquals(0, wrongAction.extraReads)

        // 2. Real ACTION_SYNC_GPP passes the action check, then returns early when hasGpp() is false.
        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.pad8ProPreset().toBuilder().hasGpp(false).build()
        )
        val noGppIntent = TrackingIntent(GameInstallReceiver.ACTION_SYNC_GPP, "bad;pkg")
        receiver.onReceive(stubContext, noGppIntent)
        assertEquals(1, noGppIntent.actionReads)
        assertEquals(0, noGppIntent.extraReads)

        // 3. With hasGpp() == true, receiver passes both action and GPP gates, reads EXTRA_PACKAGE,
        //    and safely rejects an invalid package name without spawning su.
        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.pad8ProPreset().toBuilder().hasGpp(true).build()
        )
        val invalidPkgIntent = TrackingIntent(GameInstallReceiver.ACTION_SYNC_GPP, "bad;pkg")
        receiver.onReceive(stubContext, invalidPkgIntent)
        assertEquals(1, invalidPkgIntent.actionReads)
        assertEquals(1, invalidPkgIntent.extraReads)

        // 4. Malformed extras throwing RuntimeException are caught cleanly.
        val malformedIntent = TrackingIntent(GameInstallReceiver.ACTION_SYNC_GPP, throwOnExtra = true)
        receiver.onReceive(stubContext, malformedIntent)
        assertEquals(1, malformedIntent.actionReads)
        assertEquals(1, malformedIntent.extraReads)
    }

    @Test
    fun lcdNfcLessMmsLessPhoneKeepsFullPartsScopesBackupAndStockSummaries() {
        DeviceCapabilities.setTestOverride(
            DeviceCapabilities.Snapshot.builder()
                .isTablet(false)
                .hasTelephony(false)
                .hasMmsApp(false)
                .hasNfcHce(false)
                .hasNfc(false)
                .hasVibrator(false)
                .hasAodHardware(false)
                .hasAodEditorApp(false)
                .hasWirelessCharging(false)
                .hasAdspHotword(false)
                .build()
        )

        // Parts.AOD defaults to true on any phone (including LCD Redmi/POCO phones).
        assertTrue(Parts.defaultEnabled(Parts.AOD))
        assertTrue(Parts.isEnabled(FakeSharedPreferences(), Parts.AOD))
        assertTrue(Parts.isEnabled(null, Parts.AOD))

        // ScopeWriter never filters any phone packages by tablet hardware/hasCode rules.
        val noCodeLookup = ScopeWriter.AppInfoLookup { pkg ->
            ApplicationInfo().apply {
                packageName = pkg
                flags = ApplicationInfo.FLAG_SYSTEM
            }
        }
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.android.phone", false, noCodeLookup))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.android.mms", false, noCodeLookup))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.miui.aod", false, noCodeLookup))
        assertTrue(ScopeWriter.hasCapabilityForPackage(null, "com.miui.gallery", false, noCodeLookup))

        val installed = setOf("com.android.systemui", "com.android.phone", "com.android.mms", "com.miui.aod")
        assertEquals(
            listOf("system", "com.android.systemui", "com.android.phone", "com.android.mms", "com.miui.aod"),
            ScopeWriter.filterDefaultScopes(
                listOf("system", "com.android.systemui", "com.android.phone", "com.android.mms", "com.miui.aod"),
                installed,
                null,
                false,
            ),
        )

        // ConfigBackup imports every feature without skipping on phones.
        val source = mapOf(
            Parts.GROUP to FakeSharedPreferences(mapOf(Parts.AOD to true, Parts.GOOGLE to true)),
            "xgoogle" to FakeSharedPreferences(mapOf(
                FeaturePolicy.WALLET to true,
                FeaturePolicy.CIRCLE_VIBRATE to true,
                FeaturePolicy.HEY_GOOGLE_DSP to true,
            )),
            "xsecurity" to FakeSharedPreferences(mapOf(
                Features.IMS_ICONS to true,
                Features.MMS_ADS to true,
                Features.NOTIFY_SHORT_VIBRATION to true,
                Features.SUPER_WIRELESS to true,
                Features.AOD_ALL to true,
            )),
            "settings" to FakeSharedPreferences(mapOf(SettingsActivity.FORWARD to true)),
        )
        val (json, exportResult) = ConfigBackup.exportJson { source[it] }
        val target = mapOf(
            Parts.GROUP to FakeSharedPreferences(),
            "xgoogle" to FakeSharedPreferences(),
            "xsecurity" to FakeSharedPreferences(),
            "settings" to FakeSharedPreferences(),
        )
        val importResult = ConfigBackup.importJson({ target[it] }, json)
        assertEquals(0, importResult.skippedUnsupportedCount)
        assertEquals(exportResult.entries, importResult.entries)
        assertTrue(target[Parts.GROUP]!!.getBoolean(Parts.AOD, false))
        assertTrue(target["xgoogle"]!!.getBoolean(FeaturePolicy.WALLET, false))
        assertTrue(target["xgoogle"]!!.getBoolean(FeaturePolicy.CIRCLE_VIBRATE, false))
        assertTrue(target["xgoogle"]!!.getBoolean(FeaturePolicy.HEY_GOOGLE_DSP, false))
        assertTrue(target["xsecurity"]!!.getBoolean(Features.IMS_ICONS, false))
        assertTrue(target["xsecurity"]!!.getBoolean(Features.MMS_ADS, false))
        assertTrue(target["xsecurity"]!!.getBoolean(Features.NOTIFY_SHORT_VIBRATION, false))
        assertTrue(target["xsecurity"]!!.getBoolean(Features.SUPER_WIRELESS, false))
        assertTrue(target["xsecurity"]!!.getBoolean(Features.AOD_ALL, false))

        // MainActivity summaries: phones keep stock texts even on LCD/NFC-less phones; tablets adapt.
        assertEquals(
            R.string.aod_summary,
            MainActivity.summaryResForPart(Parts.AOD, R.string.aod_summary, false, false, false, false),
        )
        assertEquals(
            R.string.google_summary,
            MainActivity.summaryResForPart(Parts.GOOGLE, R.string.google_summary, false, false, false, false),
        )
        assertEquals(
            R.string.security_summary,
            MainActivity.summaryResForPart(Parts.SECURITY, R.string.security_summary, false, false, false, false),
        )
        assertEquals(
            R.string.aod_summary_no_hw,
            MainActivity.summaryResForPart(Parts.AOD, R.string.aod_summary, true, false, false, false),
        )
        assertEquals(
            R.string.google_summary_tablet_no_nfc,
            MainActivity.summaryResForPart(Parts.GOOGLE, R.string.google_summary, true, false, false, false),
        )
        assertEquals(
            R.string.security_summary_tablet_no_telephony,
            MainActivity.summaryResForPart(Parts.SECURITY, R.string.security_summary, true, false, false, false),
        )
        // Capable OLED + NFC + cellular tablet keeps full summaries.
        assertEquals(
            R.string.aod_summary,
            MainActivity.summaryResForPart(Parts.AOD, R.string.aod_summary, true, true, true, true),
        )
        assertEquals(
            R.string.google_summary,
            MainActivity.summaryResForPart(Parts.GOOGLE, R.string.google_summary, true, true, true, true),
        )
        assertEquals(
            R.string.security_summary,
            MainActivity.summaryResForPart(Parts.SECURITY, R.string.security_summary, true, true, true, true),
        )
    }

    @Test
    fun appFiveLocaleStringsIncludeNewKeysAndZeroEmojis() {
        val localeDirs = listOf("values", "values-tr", "values-ru", "values-es", "values-zh")
        val resRoot = listOf(File("src/main/res"), File("app/src/main/res")).firstOrNull { it.isDirectory }
        assertNotNull("Could not locate app res directory", resRoot)
        val noNfcRegex = Regex("<string name=\"google_summary_tablet_no_nfc\">(.*?)</string>")
        val noTelRegex = Regex("<string name=\"security_summary_tablet_no_telephony\">(.*?)</string>")
        for (dir in localeDirs) {
            val file = File(resRoot, "$dir/strings.xml")
            assertTrue("Missing ${file.path}", file.isFile)
            val content = file.readText(StandardCharsets.UTF_8)
            assertTrue("Missing aod_summary_no_hw in $dir", content.contains("name=\"aod_summary_no_hw\""))
            assertTrue("Missing backup_restored_with_skipped in $dir", content.contains("name=\"backup_restored_with_skipped\""))
            val noNfcText = noNfcRegex.find(content)?.groupValues?.get(1)
            assertNotNull("Missing google_summary_tablet_no_nfc in $dir", noNfcText)
            assertFalse("Tablet no-NFC summary must not mention Wallet in $dir", noNfcText!!.contains("Wallet", ignoreCase = true))
            val noTelText = noTelRegex.find(content)?.groupValues?.get(1)
            assertNotNull("Missing security_summary_tablet_no_telephony in $dir", noTelText)
            assertFalse("Tablet no-telephony summary must not mention VoLTE in $dir", noTelText!!.contains("VoLTE", ignoreCase = true))
            content.codePoints().forEach { cp ->
                assertFalse(
                    "Emoji found in $dir/strings.xml",
                    cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27BF || cp == 0xFE0E || cp == 0xFE0F || cp == 0x200D,
                )
            }
        }
    }

    @Test
    fun uiSourcesAvoidIntrinsicSizeAndCardFillMaxHeightBug() {
        val repoRoot = listOf(File("."), File("..")).firstOrNull {
            File(it, "app/src/main/kotlin/io/github/leekin2/xapps/MainActivity.kt").isFile
        }
        assertNotNull("Could not locate XApps repository root", repoRoot)

        val criticalUiFiles = listOf(
            "app/src/main/kotlin/io/github/leekin2/xapps/MainActivity.kt",
            "app/src/main/kotlin/io/github/leekin2/xapps/DonationsActivity.kt",
            "xgoogle/src/main/kotlin/io/github/leekin2/xgoogle/ui/MiuixScreen.kt",
            "xgoogle/src/main/kotlin/io/github/leekin2/xgoogle/ui/MaterialScreen.kt",
            "xsecurity/src/main/kotlin/io/github/leekin2/xsecurity/ui/MiuixScreen.kt",
            "xsecurity/src/main/kotlin/io/github/leekin2/xsecurity/ui/MaterialScreen.kt",
            "xnotify/src/main/kotlin/io/github/leekin2/xnotify/SettingsActivity.kt",
        )
        for (rel in criticalUiFiles) {
            assertTrue("Missing expected UI source $rel", File(repoRoot, rel).isFile)
        }

        val allKotlinSources = listOf("app", "xgoogle", "xsecurity", "xnotify").flatMap { module ->
            val srcDir = File(repoRoot, "$module/src/main/kotlin")
            if (srcDir.isDirectory) {
                srcDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            } else {
                emptyList()
            }
        }
        assertTrue("Expected Kotlin UI sources across modules", allKotlinSources.size >= criticalUiFiles.size)

        val intrinsicPattern = Regex("""\bIntrinsicSize\b""")
        val cardFillHeightPattern = Regex(
            """\b(?:PartCard|ElevatedCard|Card)\s*\([^){]*\bfillMaxHeight\b""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        for (file in allKotlinSources) {
            val content = file.readText(StandardCharsets.UTF_8)
            val relPath = file.relativeTo(repoRoot!!).path.replace('\\', '/')
            assertFalse(
                "IntrinsicSize must not be used in $relPath (breaks Miuix Card measurement on tablets)",
                intrinsicPattern.containsMatchIn(content),
            )
            assertFalse(
                "Card/PartCard must not combine with fillMaxHeight in $relPath",
                cardFillHeightPattern.containsMatchIn(content),
            )
        }

        val mainActivity = File(repoRoot, "app/src/main/kotlin/io/github/leekin2/xapps/MainActivity.kt")
            .readText(StandardCharsets.UTF_8)
        assertFalse(
            "MainActivity.kt must not use fillMaxHeight (avoid stretching hub cards on wide screens)",
            Regex("""\bfillMaxHeight\b""").containsMatchIn(mainActivity),
        )
        assertTrue(
            "MainActivity.kt two-column tablet layout must align cards to Alignment.Top",
            mainActivity.contains("isTwoColumn") && mainActivity.contains("verticalAlignment = Alignment.Top"),
        )

        val kitsActivity = File(repoRoot, "xsecurity/src/main/java/io/github/leekin2/xsecurity/KitsActivity.java")
            .readText(StandardCharsets.UTF_8)
        assertTrue(
            "KitsActivity must apply top inset to non-scrolling viewport so scrolled content never slides under status bar",
            kitsActivity.contains("v.setPadding(bars.left, bars.top, bars.right, 0)")
                && kitsActivity.contains("container.setPadding(0, 0, 0, bars.bottom)"),
        )
        assertTrue(
            "KitsActivity must inspect viewport width for split-screen/freeform sizing",
            kitsActivity.contains("v.getWidth() > 0"),
        )

        val xsecMaterial = File(repoRoot, "xsecurity/src/main/kotlin/io/github/leekin2/xsecurity/ui/MaterialScreen.kt")
            .readText(StandardCharsets.UTF_8)
        assertTrue(
            "XSecurity MaterialScreen must respect WindowInsets.safeDrawing",
            xsecMaterial.contains("WindowInsets.safeDrawing"),
        )
        assertFalse(
            "XSecurity MaterialScreen DropdownMenu must not pad menu interior by 56.dp",
            Regex("""DropdownMenu\s*\([^)]*padding\s*\(\s*start\s*=\s*56\.dp""").containsMatchIn(xsecMaterial),
        )
    }
}
