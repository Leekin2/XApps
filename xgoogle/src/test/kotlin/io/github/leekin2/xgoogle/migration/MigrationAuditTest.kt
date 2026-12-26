package io.github.leekin2.xgoogle.migration

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.FeatureInfo
import android.os.Bundle
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.FeatureConfig
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MigrationAuditTest {

    @After
    fun tearDown() {
        FeatureConfig.attach(null)
        DeviceCapabilities.setTestOverride(null)
    }

    @Test
    fun gmsRegionFilterPreservesUnchangedArrayAndStripsBlockedFeatures() {
        val keep = FeatureInfo().apply { name = "android.hardware.nfc" }
        val cnServices = FeatureInfo().apply { name = "cn.google.services" }
        val updater = FeatureInfo().apply { name = "com.google.android.feature.services_updater" }

        val clean = arrayOf(keep)
        assertSame(clean, GmsRegionRestrictionHooker.filterFeatureResult(clean))

        val mixed = arrayOf(keep, cnServices, updater)
        val filtered = GmsRegionRestrictionHooker.filterFeatureResult(mixed) as Array<*>
        assertNotSame(mixed, filtered)
        assertEquals(1, filtered.size)
        assertSame(keep, filtered[0])

        val cleanList = listOf(keep)
        assertSame(cleanList, GmsRegionRestrictionHooker.filterFeatureResult(cleanList))
        val mixedList = listOf(keep, cnServices, updater)
        val filteredList = GmsRegionRestrictionHooker.filterFeatureResult(mixedList) as List<*>
        assertEquals(1, filteredList.size)
        assertSame(keep, filteredList[0])

        assertNull(GmsRegionRestrictionHooker.filterFeatureResult(null))
        val other = "not-a-feature-list"
        assertSame(other, GmsRegionRestrictionHooker.filterFeatureResult(other))
    }

    @Test
    fun gmsRegionHookerHandlesAndroid17PackageManagerWithoutComputerEngineFeatureMethods() {
        class FakeAndroid17Pms {
            @Suppress("unused", "UNUSED_PARAMETER")
            fun hasSystemFeature(name: String, version: Int): Boolean = true
        }
        class FakeAndroid17IPmImpl {
            @Suppress("unused")
            fun getSystemAvailableFeatures(): Any = emptyList<FeatureInfo>()
        }
        class FakeAndroid17ComputerEngine {
            @Suppress("unused")
            fun getInstalledPackagesBody(): Any = emptyList<Any>()
        }
        class FakeLegacyComputerEngine {
            @Suppress("unused", "UNUSED_PARAMETER")
            fun hasSystemFeature(name: String, version: Int): Boolean = false
            @Suppress("unused")
            fun getSystemAvailableFeatures(): Any = emptyList<FeatureInfo>()
        }

        assertEquals(1, GmsRegionRestrictionHooker.findHasSystemFeatureMethods(FakeAndroid17Pms::class.java).size)
        assertEquals(0, GmsRegionRestrictionHooker.findAvailableFeaturesMethods(FakeAndroid17Pms::class.java).size)

        assertEquals(0, GmsRegionRestrictionHooker.findHasSystemFeatureMethods(FakeAndroid17IPmImpl::class.java).size)
        assertEquals(1, GmsRegionRestrictionHooker.findAvailableFeaturesMethods(FakeAndroid17IPmImpl::class.java).size)

        assertEquals(0, GmsRegionRestrictionHooker.findHasSystemFeatureMethods(FakeAndroid17ComputerEngine::class.java).size)
        assertEquals(0, GmsRegionRestrictionHooker.findAvailableFeaturesMethods(FakeAndroid17ComputerEngine::class.java).size)

        assertEquals(1, GmsRegionRestrictionHooker.findHasSystemFeatureMethods(FakeLegacyComputerEngine::class.java).size)
        assertEquals(1, GmsRegionRestrictionHooker.findAvailableFeaturesMethods(FakeLegacyComputerEngine::class.java).size)
    }

    @Test
    fun assistantRuntimeExtractsUserIdFromAllRepresentations() {
        assertEquals(10, AssistantRuntime.extractUserId(10))
        assertNull(AssistantRuntime.extractUserId(null))

        class FakeUserHandle(private val id: Int) {
            @Suppress("unused") fun getIdentifier(): Int = id
        }
        class FakeTargetUser(private val id: Int) {
            @Suppress("unused") fun getUserIdentifier(): Int = id
        }
        class FakeWrapper(private val handle: FakeUserHandle) {
            @Suppress("unused") fun getUserHandle(): FakeUserHandle = handle
        }

        assertEquals(0, AssistantRuntime.extractUserId(FakeUserHandle(0)))
        assertEquals(11, AssistantRuntime.extractUserId(FakeTargetUser(11)))
        assertEquals(12, AssistantRuntime.extractUserId(FakeWrapper(FakeUserHandle(12))))
    }

    @Test
    fun modernReflectFindsInheritedFieldsAndInvokesExactMethods() {
        open class Base {
            @Suppress("unused") private var secret: String = "base"
            open fun greet(name: String): String = "hi:$name"
        }
        class Sub : Base() {
            override fun greet(name: String): String = "hello:$name"
        }

        val sub = Sub()
        val field = ModernReflect.findField(Sub::class.java, "secret")
        assertEquals("base", field.get(sub))
        field.set(sub, "updated")
        assertEquals("updated", field.get(sub))

        val method = ModernReflect.findMethodExact(Sub::class.java, "greet", arrayOf(String::class.java))
        assertEquals("hello:world", method.invoke(sub, "world"))
        assertEquals("hello:xgoogle", ModernReflect.callMethod(sub, "greet", "xgoogle"))
    }

    @Test
    fun modernMethodHookParamPreservesThrowableUntilOverwritten() {
        val m = String::class.java.getMethod("length")
        val param = ModernMethodHook.MethodHookParam(m, "abc", emptyArray())
        val boom = IllegalStateException("boom")
        param.beginAfter(null, boom)

        assertSame(boom, param.throwable)
        try {
            param.resultOrThrow()
            fail("Expected boom to be rethrown")
        } catch (e: IllegalStateException) {
            assertSame(boom, e)
        }

        param.result = 42
        assertNull(param.throwable)
        assertEquals(42, param.resultOrThrow())
    }

    @Test
    fun soundTriggerCallGuardClassifiesModesAndBtDevices() {
        val isCall = SoundTriggerCallGuardHooks::class.java.getDeclaredMethod("isCallAudioMode", Int::class.javaPrimitiveType)
        isCall.isAccessible = true
        assertFalse(isCall.invoke(SoundTriggerCallGuardHooks, 0) as Boolean)
        for (mode in 1..6) {
            assertTrue("mode $mode should be call mode", isCall.invoke(SoundTriggerCallGuardHooks, mode) as Boolean)
        }
        assertFalse(isCall.invoke(SoundTriggerCallGuardHooks, 7) as Boolean)

        val isBt = SoundTriggerCallGuardHooks::class.java.getDeclaredMethod("isBtCommunicationDeviceType", Int::class.javaPrimitiveType)
        isBt.isAccessible = true
        assertTrue(isBt.invoke(SoundTriggerCallGuardHooks, 7) as Boolean)   // TYPE_BLUETOOTH_SCO
        assertTrue(isBt.invoke(SoundTriggerCallGuardHooks, 26) as Boolean)  // TYPE_BLE_HEADSET
        assertFalse(isBt.invoke(SoundTriggerCallGuardHooks, 2) as Boolean)  // TYPE_BUILTIN_SPEAKER
    }

    @Test
    fun soundTriggerGuardAndKeepAliveDoNotDependOnGoogleEntry() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault())
        val stEnabled = SoundTriggerCallGuardHooks::class.java.getDeclaredMethod("isEnabled")
        stEnabled.isAccessible = true

        // GOOGLE_ENTRY=false must NOT disable SoundTriggerCallGuardHooks when HEY_GOOGLE + HEY_GOOGLE_DSP are on.
        FeatureConfig.attach(
            SimpleMapPrefs(
                mapOf(
                    FeaturePolicy.GOOGLE_ENTRY to false,
                    FeaturePolicy.HEY_GOOGLE to true,
                    FeaturePolicy.HEY_GOOGLE_DSP to true,
                    "companion_ready" to true,
                ),
            ),
        )
        assertTrue(stEnabled.invoke(SoundTriggerCallGuardHooks) as Boolean)

        // All assistant switches off -> AssistantKeepAliveHooks must stay inactive.
        FeatureConfig.attach(
            SimpleMapPrefs(
                mapOf(
                    FeaturePolicy.HEY_GOOGLE to false,
                    FeaturePolicy.NAVIGATION to false,
                    FeaturePolicy.POWER_KEY to false,
                    FeaturePolicy.LENS to false,
                    FeaturePolicy.LIVE_TRANSLATE to false,
                ),
            ),
        )
        assertFalse(AssistantKeepAliveHooks.isEnabled())

        FeatureConfig.attach(
            SimpleMapPrefs(
                mapOf(
                    FeaturePolicy.HEY_GOOGLE to false,
                    FeaturePolicy.NAVIGATION to true,
                    FeaturePolicy.POWER_KEY to false,
                    FeaturePolicy.LENS to false,
                    FeaturePolicy.LIVE_TRANSLATE to false,
                ),
            ),
        )
        assertTrue(AssistantKeepAliveHooks.isEnabled())
    }

    private class SimpleMapPrefs(private val data: Map<String, Any>) : SharedPreferences {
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

    @Test
    fun xiaoAiNavRedirectDebounceClaimsAndReleasesAtomically() {
        val claim = XiaoAiNavRedirectHooks::class.java.getDeclaredMethod("claimRedirectSlot", Long::class.javaPrimitiveType)
        val release = XiaoAiNavRedirectHooks::class.java.getDeclaredMethod("releaseRedirectSlot", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
        claim.isAccessible = true
        release.isAccessible = true

        // Should succeed even at t = 0 right after boot.
        val prev = claim.invoke(XiaoAiNavRedirectHooks, 0L) as Long?
        assertTrue("First claim at t=0 must succeed", prev != null)
        // Immediate duplicate within debounce window must be rejected.
        assertNull(claim.invoke(XiaoAiNavRedirectHooks, 100L))
        // Releasing restores previous timestamp so an immediate retry can succeed.
        release.invoke(XiaoAiNavRedirectHooks, 0L, prev!!)
        val retry = claim.invoke(XiaoAiNavRedirectHooks, 50L) as Long?
        assertTrue("Retry after release must succeed", retry != null)
        // Restore clean state for any subsequent tests.
        release.invoke(XiaoAiNavRedirectHooks, 50L, retry!!)
    }

    @Test
    fun assistantSystemUiHooksResolvesAndroid14To17StartAssistSignatures() {
        class LegacyAssistManager {
            @Suppress("unused", "UNUSED_PARAMETER")
            fun startAssist(args: Bundle?) = Unit
        }
        class HyperOs3AssistManager {
            @Suppress("unused", "UNUSED_PARAMETER", "FunctionName")
            fun `startAssist$1`(args: Bundle?) = Unit
            @Suppress("unused", "UNUSED_PARAMETER")
            fun startAssist(args: Bundle?) = Unit
        }
        class Android17AssistManager {
            @Suppress("unused", "UNUSED_PARAMETER")
            fun startAssist(context: Context?, args: Bundle?) = Unit
        }
        abstract class AbstractAssistManager {
            @Suppress("unused", "UNUSED_PARAMETER")
            abstract fun startAssist(context: Context?, args: Bundle?)
        }

        val legacy = AssistantSystemUiHooks.resolveStartAssistTargets(LegacyAssistManager::class.java)
        assertEquals(1, legacy.size)
        assertEquals("startAssist", legacy[0].method.name)
        assertEquals(0, legacy[0].bundleIndex)

        val hos3 = AssistantSystemUiHooks.resolveStartAssistTargets(HyperOs3AssistManager::class.java)
        assertEquals(1, hos3.size)
        assertEquals("startAssist\$1", hos3[0].method.name)
        assertEquals(0, hos3[0].bundleIndex)

        val a17 = AssistantSystemUiHooks.resolveStartAssistTargets(Android17AssistManager::class.java)
        assertEquals(1, a17.size)
        assertEquals("startAssist", a17[0].method.name)
        assertEquals(1, a17[0].bundleIndex)

        assertTrue(AssistantSystemUiHooks.resolveStartAssistTargets(AbstractAssistManager::class.java).isEmpty())
    }

    private interface EmptyQsHost

    private class FakeMiuiQsHostAdapter(private val uid: Int) : EmptyQsHost {
        @Suppress("unused")
        fun getUserId(): Int = uid
    }

    private class HostWithoutGetUserId : EmptyQsHost

    private class FakeWalletTile(
        @Suppress("unused") val mHost: EmptyQsHost?,
        private val fallbackUid: Int,
    ) {
        @Suppress("unused")
        fun getCurrentTileUser(): Int = fallbackUid
    }

    private class FakePluginFactory {
        @Suppress("unused") fun createClassLoader(): ClassLoader? = null
        @Suppress("unused") fun createPlugin(): Any? = null
        @Suppress("unused") fun createPluginContext(): Any? = null
        @Suppress("unused") fun unrelatedHelper(): Unit = Unit
    }

    private object FakePluginInstanceInjector {
        @JvmStatic
        @Suppress("unused")
        val sClassLoaders: MutableMap<String, Any> = linkedMapOf()
    }

    @Test
    fun nativeQuickEntryResolvesUserIdFromRuntimeHostAdapterAndFallsBackToTileUser() {
        val adapter = FakeMiuiQsHostAdapter(0)
        val tileWithAdapter = FakeWalletTile(adapter, fallbackUid = 99)
        val fallbackMethod = ModernReflect.findMethodExact(
            FakeWalletTile::class.java,
            "getCurrentTileUser",
            emptyArray(),
        )
        // Declared field type is EmptyQsHost (0 methods, matching HyperOS 4+ QSHost),
        // yet runtime adapter's getUserId() is resolved and cached without NoSuchMethodError.
        assertEquals(0, NativeQuickEntryHooks.resolveTileUserId(tileWithAdapter, adapter, fallbackMethod))
        assertEquals(10, NativeQuickEntryHooks.resolveTileUserId(tileWithAdapter, FakeMiuiQsHostAdapter(10), fallbackMethod))

        // When runtime host lacks getUserId() or is null, falls back to QSTileImpl.getCurrentTileUser().
        val tileWithoutMethod = FakeWalletTile(HostWithoutGetUserId(), fallbackUid = 12)
        assertEquals(12, NativeQuickEntryHooks.resolveTileUserId(tileWithoutMethod, tileWithoutMethod.mHost, fallbackMethod))
        assertEquals(12, NativeQuickEntryHooks.resolveTileUserId(tileWithoutMethod, null, fallbackMethod))
        assertEquals(12, NativeQuickEntryHooks.resolveTileUserId(tileWithoutMethod, null, null))
    }

    @Test
    fun quickShareTileHooksSelectsDeoptTargetsAndCollectsCachedPluginLoaders() {
        val targets = QuickShareTileHooks.deoptimizePluginFactoryTargets(FakePluginFactory::class.java)
            .map { it.name }
            .toSet()
        assertEquals(setOf("createClassLoader", "createPlugin", "createPluginContext"), targets)

        val systemUiLoader = object : ClassLoader(null) {}
        val pluginLoader = object : ClassLoader(null) {}
        val otherLoader = object : ClassLoader(null) {}
        FakePluginInstanceInjector.sClassLoaders.clear()
        try {
            FakePluginInstanceInjector.sClassLoaders["other.plugin"] = otherLoader
            FakePluginInstanceInjector.sClassLoaders["miui.systemui.plugin"] = pluginLoader
            FakePluginInstanceInjector.sClassLoaders["self"] = systemUiLoader
            val collected = QuickShareTileHooks.extractCachedPluginLoaders(
                FakePluginInstanceInjector::class.java,
                systemUiLoader,
            )
            assertEquals(2, collected.size)
            // Direct "miui.systemui.plugin" match is prioritized first; systemUiLoader itself is excluded.
            assertSame(pluginLoader, collected[0])
            assertSame(otherLoader, collected[1])
        } finally {
            FakePluginInstanceInjector.sClassLoaders.clear()
        }
    }

    @Test
    fun powerKeyValuesWrittenByOlderBuildsAreNotSavedAsThePhonesOwn() {
        val ours = setOf("5", "1")
        assertEquals("unset", AssistantSettingsHooks.originalToSave(null, ours))
        assertEquals("unset", AssistantSettingsHooks.originalToSave("5", ours))
        assertEquals("unset", AssistantSettingsHooks.originalToSave("1", ours))
        assertEquals("4", AssistantSettingsHooks.originalToSave("4", ours))
    }

    @Test
    fun circleTickNeverUsesTheVibratorCachedInTheCapturedContext() {
        val asked = mutableListOf<String>()
        fun context(label: String, attribution: Context? = null) = object : ContextWrapper(null) {
            override fun createAttributionContext(attributionTag: String?): Context = attribution!!
            override fun getSystemService(name: String): Any? {
                asked += "$label:$name"
                return null
            }
        }

        val captured = context("captured", attribution = context("fresh"))
        assertNull(XiaoAiNavRedirectHooks.freshVibrator(captured))
        assertEquals(listOf("fresh:" + Context.VIBRATOR_MANAGER_SERVICE), asked)
    }

    @Test
    fun homeDoubleTapShouldOpenFollowsTruthTable() {
        for (circleOn in listOf(false, true)) {
            for (doubleTapOn in listOf(false, true)) {
                for (lineVisible in listOf(false, true)) {
                    for (hasOwnTarget in listOf(false, true)) {
                        val expected = circleOn && doubleTapOn && lineVisible && !hasOwnTarget
                        assertEquals(
                            "circleOn=$circleOn doubleTapOn=$doubleTapOn lineVisible=$lineVisible hasOwnTarget=$hasOwnTarget",
                            expected,
                            HomeDoubleTapHooks.shouldOpen(circleOn, doubleTapOn, lineVisible, hasOwnTarget),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun liveCaptionHooksPreserveStockValuesAndRequireValidResIdAndReadiness() {
        val targetResId = 0x01040123

        // deviceHasConfigString: ROM true is always preserved; false flips only when exact resId + enabled + ready.
        assertTrue(LiveCaptionHooks.resolveDeviceHasConfigString(true, 999, targetResId, false, false))
        assertTrue(LiveCaptionHooks.resolveDeviceHasConfigString(false, targetResId, targetResId, true, true))
        assertFalse(LiveCaptionHooks.resolveDeviceHasConfigString(false, targetResId + 1, targetResId, true, true))
        assertFalse(LiveCaptionHooks.resolveDeviceHasConfigString(false, targetResId, 0, true, true))
        assertFalse(LiveCaptionHooks.resolveDeviceHasConfigString(false, targetResId, targetResId, false, true))
        assertFalse(LiveCaptionHooks.resolveDeviceHasConfigString(false, targetResId, targetResId, true, false))

        // readServiceName: non-empty stock service is always preserved.
        val stockSvc = "com.vendor.captions/.StockService"
        assertEquals(stockSvc, LiveCaptionHooks.resolveServiceName(stockSvc, targetResId, targetResId, true, true))
        assertEquals(
            io.github.leekin2.xgoogle.CaptionPackages.CAPTIONS_SERVICE,
            LiveCaptionHooks.resolveServiceName("", targetResId, targetResId, true, true),
        )
        assertEquals(
            io.github.leekin2.xgoogle.CaptionPackages.CAPTIONS_SERVICE,
            LiveCaptionHooks.resolveServiceName(null, targetResId, targetResId, true, true),
        )
        assertNull(LiveCaptionHooks.resolveServiceName(null, targetResId + 1, targetResId, true, true))
        assertNull(LiveCaptionHooks.resolveServiceName(null, targetResId, 0, true, true))
        assertEquals("", LiveCaptionHooks.resolveServiceName("", targetResId, targetResId, true, false))

        // getSystemCaptionsServicePackageName: non-empty stock package is always preserved.
        assertEquals("com.vendor.as", LiveCaptionHooks.resolveCaptionsPackageName("com.vendor.as", true, true))
        assertEquals(
            io.github.leekin2.xgoogle.CaptionPackages.ASI,
            LiveCaptionHooks.resolveCaptionsPackageName("", true, true),
        )
        assertEquals(
            io.github.leekin2.xgoogle.CaptionPackages.ASI,
            LiveCaptionHooks.resolveCaptionsPackageName(null, true, true),
        )
        assertNull(LiveCaptionHooks.resolveCaptionsPackageName(null, false, true))
        assertNull(LiveCaptionHooks.resolveCaptionsPackageName(null, true, false))

        // Role#getDefaultHoldersAsUser: preserves non-empty holders and filters by role name.
        val existing = listOf("com.vendor.as")
        assertSame(
            existing,
            LiveCaptionHooks.resolveDefaultHolders(
                existing,
                io.github.leekin2.xgoogle.CaptionPackages.ROLE_SYSTEM_AUDIO_INTELLIGENCE,
                true,
                true,
            ),
        )
        val empty = emptyList<String>()
        assertEquals(
            listOf(io.github.leekin2.xgoogle.CaptionPackages.ASI),
            LiveCaptionHooks.resolveDefaultHolders(
                empty,
                io.github.leekin2.xgoogle.CaptionPackages.ROLE_SYSTEM_AUDIO_INTELLIGENCE,
                true,
                true,
            ),
        )
        assertSame(empty, LiveCaptionHooks.resolveDefaultHolders(empty, "android.app.role.OTHER", true, true))
        assertSame(
            empty,
            LiveCaptionHooks.resolveDefaultHolders(
                empty,
                io.github.leekin2.xgoogle.CaptionPackages.ROLE_SYSTEM_AUDIO_INTELLIGENCE,
                true,
                false,
            ),
        )
    }

    @Test
    fun liveCaptionReadyCacheStoresPositiveOnlyAndBlocksReentrancy() {
        LiveCaptionHooks.resetForTest()
        try {
            var calls = 0
            // Negative userId never runs check.
            assertFalse(LiveCaptionHooks.checkReadyWithCache(-1) { calls++; true })
            assertEquals(0, calls)

            // Unknown (null) and false are NOT cached permanently.
            assertFalse(LiveCaptionHooks.checkReadyWithCache(0) { calls++; null })
            assertFalse(LiveCaptionHooks.checkReadyWithCache(0) { calls++; false })
            assertEquals(2, calls)

            // Reentrant invocation while checking returns false without recursing.
            var reentrantResult: Boolean? = null
            assertTrue(LiveCaptionHooks.checkReadyWithCache(0) {
                calls++
                reentrantResult = LiveCaptionHooks.checkReadyWithCache(0) {
                    calls++
                    true
                }
                true
            })
            assertEquals(false, reentrantResult)
            assertEquals(3, calls)

            // Positive result IS cached: subsequent calls skip check completely.
            assertTrue(LiveCaptionHooks.checkReadyWithCache(0) { calls++; false })
            assertEquals(3, calls)

            // Other users are tracked independently.
            assertFalse(LiveCaptionHooks.checkReadyWithCache(10) { calls++; false })
            assertEquals(4, calls)
        } finally {
            LiveCaptionHooks.resetForTest()
        }
    }
}
