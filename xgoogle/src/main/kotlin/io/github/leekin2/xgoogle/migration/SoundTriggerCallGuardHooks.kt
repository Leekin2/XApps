package io.github.leekin2.xgoogle.migration

import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import io.github.leekin2.xgoogle.FeatureConfig
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Unloads active DSP keyphrase sound models (`ISoundTriggerHw.unloadSoundModel` -> `pal_stream_close`)
 * before voice-call audio modes or Bluetooth SCO links activate, and cleanly reloads & resumes them
 * once the call/SCO session returns to normal.
 *
 * On some Qualcomm AudioReach/SoundWire platforms (e.g. Xiaomi 17 Pro Max / canoe), AOSP's default
 * `stopRecognition()` leaves the `HOTWORD_VOICE_UI` GSL/SPF graph open (`ENG_LOADED`) on the ADSP,
 * causing `cp_trans_soundwire.cpp` to assert and drop BT SCO calls when voice call audio starts.
 * Unloading to 0 active models before `AudioDeviceBroker.setCommunicationRouteForClient` (BT SCO /
 * BLE Headset), `AudioSystem.setPhoneState`, or `BtHelper.startBluetoothSco` avoids the SoundWire
 * transition crash without disabling Hardware DSP or restarting Google App.
 *
 * Lock ordering (strictly acyclic):
 *   (optional AudioService mSetModeLock / AudioDeviceBroker mDeviceStateLock)
 *     -> SoundTriggerHelper.mLock
 *       -> SoundTriggerModule / SoundTriggerMiddleware -> ISoundTriggerHw
 * `SoundTriggerHelper` and `SoundTriggerMiddleware` never acquire AudioService/AudioDeviceBroker
 * locks, and post-call reload runs asynchronously on a dedicated background looper.
 */
internal object SoundTriggerCallGuardHooks {
    private const val TAG = "AssistantBridge-STCallGuard"

    private const val SOUND_TRIGGER_HELPER = "com.android.server.soundtrigger.SoundTriggerHelper"
    private const val AUDIO_SYSTEM_ADAPTER = "com.android.server.audio.AudioSystemAdapter"
    private const val AUDIO_SYSTEM = "android.media.AudioSystem"
    private const val AUDIO_DEVICE_BROKER = "com.android.server.audio.AudioDeviceBroker"
    private const val AUDIO_DEVICE_ATTRIBUTES = "android.media.AudioDeviceAttributes"
    private const val BT_HELPER = "com.android.server.audio.BtHelper"

    // AudioDeviceInfo constants for BT voice/communication routes.
    private const val DEVICE_TYPE_BLUETOOTH_SCO = 7
    private const val DEVICE_TYPE_BLE_HEADSET = 26

    private const val ACTION_SCO_AUDIO_STATE = "android.bluetooth.headset.profile.action.AUDIO_STATE_CHANGED"
    private const val ACTION_HFP_CONNECTION_STATE = "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED"
    private const val EXTRA_BT_STATE = "android.bluetooth.profile.extra.STATE"

    private const val BT_STATE_DISCONNECTED = 0
    private const val BT_AUDIO_DISCONNECTED = 10
    private const val BT_AUDIO_CONNECTING = 11
    private const val BT_AUDIO_CONNECTED = 12
    private const val BT_PROFILE_HEADSET = 1
    private const val BT_PROFILE_LE_AUDIO = 22

    // Slightly past AOSP DeviceStateHandler.CALL_INACTIVE_MSG_DELAY_MS (1000ms) so ADSP/BT SCO
    // teardown and RESOURCES_AVAILABLE settle before reloading the keyphrase model.
    private const val RELOAD_DELAY_MS = 1_200L
    private val RELOAD_RETRY_DELAYS_MS = longArrayOf(2_500L, 5_000L)
    private const val BT_SCO_CONNECT_TIMEOUT_MS = 8_000L
    private const val SCO_STATE_INACTIVE = 0

    private val helpersLock = Any()
    private val trackedHelpers = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

    private val audioCallActive = AtomicBoolean(false)
    private val btScoActive = AtomicBoolean(false)
    private val commRouteBtActive = AtomicBoolean(false)
    // Held true across RELOAD_DELAY_MS so PAL RESOURCES_AVAILABLE at T+25ms cannot bypass settle.
    private val reloadSettlePending = AtomicBoolean(false)
    private val reloadLock = Any()
    private var reloadGeneration = 0L

    private val fieldCache = object : ClassValue<ConcurrentHashMap<String, Field>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Field> = ConcurrentHashMap()
    }
    private val methodCache = object : ClassValue<ConcurrentHashMap<String, Method>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Method> = ConcurrentHashMap()
    }
    private val btScoConfirmed = AtomicBoolean(false)
    private val btScoTimeoutToken = Any()
    private val reloadToken = Any()
    private val reloadHandlerRef = AtomicReference<Handler?>()

    private fun getOrCreateReloadHandler(): Handler {
        reloadHandlerRef.get()?.let { return it }
        synchronized(reloadHandlerRef) {
            reloadHandlerRef.get()?.let { return it }
            val thread = HandlerThread("XGoogle-STCallGuard").apply { isDaemon = true }
            thread.start()
            return Handler(thread.looper).also { reloadHandlerRef.set(it) }
        }
    }

    fun install(loader: ClassLoader) {
        if (!hookSoundTriggerHelper(loader)) return
        val audioHooked = hookAudioPhoneState(loader)
        val btHooked = hookBtHelper(loader)
        val commRouteHooked = hookAudioDeviceBroker(loader)
        HookLog.i(
            TAG,
            "Installed SoundTrigger call/SCO unload guard " +
                "(audio=$audioHooked, btSco=$btHooked, commRoute=$commRouteHooked)",
        )
    }

    private fun isEnabled(): Boolean = runCatching {
        FeatureConfig.enabled(FeaturePolicy.HEY_GOOGLE) &&
            FeatureConfig.enabled(FeaturePolicy.HEY_GOOGLE_DSP)
    }.getOrDefault(false)

    private fun hasActiveGuard(): Boolean =
        audioCallActive.get() || btScoActive.get() || commRouteBtActive.get()

    private fun isRecognitionBlocked(): Boolean =
        hasActiveGuard() || reloadSettlePending.get()

    /**
     * AudioManager voice/call modes:
     * 1=MODE_RINGTONE, 2=MODE_IN_CALL, 3=MODE_IN_COMMUNICATION,
     * 4=MODE_CALL_SCREENING, 5=MODE_CALL_REDIRECT, 6=MODE_COMMUNICATION_REDIRECT.
     * Excludes 0=MODE_NORMAL and 7=MODE_ASSISTANT_CONVERSATION.
     */
    private fun isCallAudioMode(mode: Int): Boolean = mode in 1..6

    private fun trackHelper(helper: Any?) {
        if (helper == null) return
        synchronized(helpersLock) {
            trackedHelpers.add(helper)
        }
    }

    private fun untrackHelper(helper: Any?) {
        if (helper == null) return
        synchronized(helpersLock) {
            trackedHelpers.remove(helper)
        }
    }

    private fun snapshotHelpers(): List<Any> = synchronized(helpersLock) {
        if (trackedHelpers.isEmpty()) emptyList() else ArrayList(trackedHelpers)
    }

    private fun hookSoundTriggerHelper(loader: ClassLoader): Boolean {
        val cls = XposedHelpers.findClassIfExists(SOUND_TRIGGER_HELPER, loader) ?: return false
        val key = "st_call_guard:helper@${System.identityHashCode(cls.classLoader)}"
        if (!installedHooks.add(key)) return true
        return runCatching {
            val isAllowedMethods = cls.declaredMethods.filter { method ->
                method.name == "isRecognitionAllowed" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.returnType == Boolean::class.javaPrimitiveType &&
                    method.parameterTypes.size == 1
            }
            val deviceStateMethods = cls.declaredMethods.filter { method ->
                method.name == "onDeviceStateChanged" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.size == 1
            }
            val startKeyphraseMethods = cls.declaredMethods.filter { method ->
                method.name == "startKeyphraseRecognition" &&
                    !Modifier.isAbstract(method.modifiers)
            }
            val stopRecognitionMethods = cls.declaredMethods.filter { method ->
                method.name == "stopRecognition" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.size == 2
            }
            val unloadKeyphraseMethods = cls.declaredMethods.filter { method ->
                method.name == "unloadKeyphraseSoundModel" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            val detachMethods = cls.declaredMethods.filter { method ->
                method.name == "detach" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.isEmpty()
            }
            check(isAllowedMethods.isNotEmpty() && deviceStateMethods.isNotEmpty()) {
                "$SOUND_TRIGGER_HELPER required methods missing"
            }

            XposedBridge.atomic {
                XposedBridge.hookAllConstructors(
                    cls,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.throwable != null) return
                            trackHelper(param.thisObject)
                        }
                    },
                )

                startKeyphraseMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                trackHelper(param.thisObject)
                            }
                        },
                    )
                }

                detachMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                untrackHelper(param.thisObject)
                            }
                        },
                    )
                }

                isAllowedMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                trackHelper(param.thisObject)
                                if (!isEnabled() || !isRecognitionBlocked()) return
                                val modelData = param.args.firstOrNull() ?: return
                                if (callBoolean(modelData, "isKeyphraseModel") == true) {
                                    param.result = false
                                }
                            }
                        },
                    )
                }

                deviceStateMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.throwable != null) return
                                val helper = param.thisObject ?: return
                                trackHelper(helper)
                                if (!isEnabled()) return
                                val stateName = param.args.firstOrNull()?.toString() ?: return
                                if (stateName == "DISABLE") {
                                    unloadLoadedKeyphraseModels(helper, "device_state=DISABLE")
                                }
                            }
                        },
                    )
                }

                // Preserve MODEL_NOTLOADED if GSA explicitly calls stopKeyphraseRecognition while
                // we have unloaded the model (stock stopRecognition calls modelData.setLoaded()).
                stopRecognitionMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val modelData = param.args.firstOrNull() ?: return
                                param.extra = callBoolean(modelData, "isKeyphraseModel") == true &&
                                    callBoolean(modelData, "isModelNotLoaded") == true
                            }

                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.extra != true || param.throwable != null || param.result != 0) return
                                val modelData = param.args.firstOrNull() ?: return
                                if (callBoolean(modelData, "isRequested") != true &&
                                    callBoolean(modelData, "isModelNotLoaded") != true
                                ) {
                                    callVoid(modelData, "setNotLoaded")
                                }
                            }
                        },
                    )
                }

                // If GSA calls unloadKeyphraseSoundModel while the model is already unloaded by
                // this guard, cleanly remove it from SoundTriggerHelper maps and return STATUS_OK.
                unloadKeyphraseMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!isEnabled()) return
                                val helper = param.thisObject ?: return
                                val keyphraseId = param.args.firstOrNull() as? Int ?: return
                                if (handleAlreadyUnloadedKeyphrase(helper, keyphraseId)) {
                                    param.result = 0
                                }
                            }
                        },
                    )
                }
            }
            true
        }.onFailure {
            installedHooks.remove(key)
            HookLog.w(TAG, "SoundTriggerHelper hooks unavailable", it)
        }.getOrDefault(false)
    }

    private fun hookAudioPhoneState(loader: ClassLoader): Boolean {
        val adapterClass = XposedHelpers.findClassIfExists(AUDIO_SYSTEM_ADAPTER, loader)
        val adapterTargets = adapterClass?.declaredMethods?.filter { method ->
            method.name == "setPhoneState" &&
                !Modifier.isAbstract(method.modifiers) &&
                method.parameterTypes.isNotEmpty() &&
                method.parameterTypes[0] == Int::class.javaPrimitiveType
        }.orEmpty()
        val targets = if (adapterTargets.isNotEmpty()) {
            adapterTargets
        } else {
            XposedHelpers.findClassIfExists(AUDIO_SYSTEM, loader)?.declaredMethods?.filter { method ->
                method.name == "setPhoneState" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.isNotEmpty() &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType
            }.orEmpty()
        }
        if (targets.isEmpty()) return false
        val ownerClass = targets.first().declaringClass
        val key = "st_call_guard:audio@${ownerClass.name}@${System.identityHashCode(ownerClass.classLoader)}"
        if (!installedHooks.add(key)) return true
        return runCatching {
            XposedBridge.atomic {
                targets.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val mode = param.args.firstOrNull() as? Int ?: return
                                if (!isCallAudioMode(mode)) return
                                param.extra = !audioCallActive.getAndSet(true)
                                cancelPendingReload()
                                if (isEnabled()) {
                                    unloadAllActiveHelpers("audio_mode=$mode")
                                }
                            }

                            override fun afterHookedMethod(param: MethodHookParam) {
                                val mode = param.args.firstOrNull() as? Int ?: return
                                if (isCallAudioMode(mode)) {
                                    val failed = param.throwable != null ||
                                        (param.result is Int && param.result != 0)
                                    if (failed && param.extra == true) {
                                        audioCallActive.set(false)
                                        scheduleReload("audio_mode_failed=$mode")
                                    }
                                    return
                                }
                                if (audioCallActive.getAndSet(false)) {
                                    scheduleReload("audio_mode=$mode")
                                }
                            }
                        },
                    )
                }
            }
            true
        }.onFailure {
            installedHooks.remove(key)
            HookLog.w(TAG, "Audio phone-state hooks unavailable", it)
        }.getOrDefault(false)
    }

    private fun hookBtHelper(loader: ClassLoader): Boolean {
        val cls = XposedHelpers.findClassIfExists(BT_HELPER, loader) ?: return false
        val key = "st_call_guard:bt@${System.identityHashCode(cls.classLoader)}"
        if (!installedHooks.add(key)) return true
        return runCatching {
            val startMethods = cls.declaredMethods.filter { method ->
                method.name == "startBluetoothSco" && !Modifier.isAbstract(method.modifiers)
            }
            val stopMethods = cls.declaredMethods.filter { method ->
                method.name == "stopBluetoothSco" && !Modifier.isAbstract(method.modifiers)
            }
            val eventMethods = cls.declaredMethods.filter { method ->
                method.name == "onReceiveBtEvent" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == Intent::class.java
            }
            val resetMethods = cls.declaredMethods.filter { method ->
                method.name == "resetBluetoothSco" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.isEmpty()
            }
            val profileDisconnectedMethods = cls.declaredMethods.filter { method ->
                method.name == "onBtProfileDisconnected" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.isNotEmpty() &&
                    method.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (startMethods.isEmpty() && stopMethods.isEmpty() && eventMethods.isEmpty() &&
                resetMethods.isEmpty() && profileDisconnectedMethods.isEmpty()
            ) {
                installedHooks.remove(key)
                return false
            }
            XposedBridge.atomic {
                startMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                param.extra = !btScoActive.getAndSet(true)
                                cancelPendingReload()
                                if (isEnabled()) {
                                    unloadAllActiveHelpers("bt_sco_start")
                                }
                            }

                            override fun afterHookedMethod(param: MethodHookParam) {
                                val helper = param.thisObject
                                val scoState = helper?.let { getIntField(it, "mScoAudioState") }
                                val failed = param.throwable != null ||
                                    param.result == false ||
                                    (scoState != null && scoState == SCO_STATE_INACTIVE)
                                if (failed && param.extra == true) {
                                    btScoConfirmed.set(false)
                                    cancelBtScoTimeout()
                                    btScoActive.set(false)
                                    scheduleReload("bt_sco_start_failed")
                                } else if (param.extra == true) {
                                    scheduleBtScoStartTimeout(helper)
                                }
                            }
                        },
                    )
                }

                stopMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                btScoConfirmed.set(false)
                                cancelBtScoTimeout()
                                if (btScoActive.getAndSet(false)) {
                                    scheduleReload("bt_sco_stop")
                                }
                            }
                        },
                    )
                }

                eventMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val intent = param.args.firstOrNull() as? Intent ?: return
                                if (intent.action != ACTION_SCO_AUDIO_STATE) return
                                val state = intent.getIntExtra(EXTRA_BT_STATE, -1)
                                if (state == BT_AUDIO_CONNECTING || state == BT_AUDIO_CONNECTED) {
                                    btScoActive.set(true)
                                    if (state == BT_AUDIO_CONNECTED) {
                                        btScoConfirmed.set(true)
                                        cancelBtScoTimeout()
                                    }
                                    cancelPendingReload()
                                    if (isEnabled()) {
                                        unloadAllActiveHelpers("bt_audio_state=$state")
                                    }
                                }
                            }

                            override fun afterHookedMethod(param: MethodHookParam) {
                                val intent = param.args.firstOrNull() as? Intent ?: return
                                val disconnected = when (intent.action) {
                                    ACTION_SCO_AUDIO_STATE ->
                                        intent.getIntExtra(EXTRA_BT_STATE, -1) == BT_AUDIO_DISCONNECTED
                                    ACTION_HFP_CONNECTION_STATE ->
                                        intent.getIntExtra(EXTRA_BT_STATE, -1) == BT_STATE_DISCONNECTED
                                    else -> false
                                }
                                if (disconnected) {
                                    btScoConfirmed.set(false)
                                    cancelBtScoTimeout()
                                    if (btScoActive.getAndSet(false)) {
                                        scheduleReload("bt_event=${intent.action}")
                                    }
                                }
                            }
                        },
                    )
                }

                // Clear btScoActive if BT SCO is reset or HFP/LE Audio profile disconnects
                // (e.g. Bluetooth toggled off or stack crash) without touching AudioDeviceBroker locks.
                resetMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                btScoConfirmed.set(false)
                                cancelBtScoTimeout()
                                if (btScoActive.getAndSet(false)) {
                                    scheduleReload("bt_sco_reset")
                                }
                            }
                        },
                    )
                }

                profileDisconnectedMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                val profile = param.args.firstOrNull() as? Int ?: return
                                if (profile != BT_PROFILE_HEADSET && profile != BT_PROFILE_LE_AUDIO) return
                                if (profile == BT_PROFILE_HEADSET) {
                                    btScoConfirmed.set(false)
                                    cancelBtScoTimeout()
                                }
                                val clearedSco = (profile == BT_PROFILE_HEADSET) && btScoActive.getAndSet(false)
                                val clearedRoute = commRouteBtActive.getAndSet(false)
                                if (clearedSco || clearedRoute) {
                                    scheduleReload("bt_profile_disconnected=$profile")
                                }
                            }
                        },
                    )
                }
            }
            true
        }.onFailure {
            installedHooks.remove(key)
            HookLog.w(TAG, "BtHelper SCO hooks unavailable", it)
        }.getOrDefault(false)
    }

    /**
     * Hooks `AudioDeviceBroker.setCommunicationRouteForClient` and `updateCommunicationRoute` so
     * BT SCO (`TYPE_BLUETOOTH_SCO = 7`) and LE Audio (`TYPE_BLE_HEADSET = 26`) communication route
     * requests unload DSP keyphrase models even before `setPhoneState` (e.g. when Telecom calls
     * `setCommunicationDevice` ahead of `setNewModeOwner`, or on `mScoManagedByAudio = false`
     * / BLE Audio paths that bypass `BtHelper.startBluetoothSco`).
     */
    private fun hookAudioDeviceBroker(loader: ClassLoader): Boolean {
        val cls = XposedHelpers.findClassIfExists(AUDIO_DEVICE_BROKER, loader) ?: return false
        val key = "st_call_guard:comm_route@${System.identityHashCode(cls.classLoader)}"
        if (!installedHooks.add(key)) return true
        return runCatching {
            val setRouteMethods = cls.declaredMethods.filter { method ->
                method.name == "setCommunicationRouteForClient" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.any { it.name == AUDIO_DEVICE_ATTRIBUTES }
            }
            val updateRouteMethods = cls.declaredMethods.filter { method ->
                method.name == "updateCommunicationRoute" &&
                    !Modifier.isAbstract(method.modifiers)
            }
            if (setRouteMethods.isEmpty()) {
                installedHooks.remove(key)
                return false
            }
            XposedBridge.atomic {
                setRouteMethods.forEach { method ->
                    val deviceArgIndex = method.parameterTypes.indexOfFirst {
                        it.name == AUDIO_DEVICE_ATTRIBUTES
                    }
                    val eventSourceArgIndex = method.parameterTypes.indexOfLast {
                        it == String::class.java
                    }
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val device = param.args.getOrNull(deviceArgIndex) ?: return
                                val type = callInt(device, "getType") ?: return
                                if (!isBtCommunicationDeviceType(type)) return
                                val eventSource = if (eventSourceArgIndex >= 0) {
                                    param.args.getOrNull(eventSourceArgIndex) as? String
                                } else {
                                    null
                                }
                                // Do not skip setNewModeOwner when AudioDeviceBroker runs ahead of
                                // setPhoneState: afterHookedMethod clears the guard immediately if
                                // no BT communication route remains requested.
                                commRouteBtActive.set(true)
                                cancelPendingReload()
                                if (isEnabled()) {
                                    unloadAllActiveHelpers("comm_route_type=$type" + (if (eventSource != null) ":$eventSource" else ""))
                                }
                            }

                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (!commRouteBtActive.get()) return
                                val broker = param.thisObject ?: return
                                val stillRequested = isBtCommRouteRequested(broker)
                                val cleared = when (stillRequested) {
                                    false -> true
                                    true -> false
                                    null -> {
                                        val device = param.args.getOrNull(deviceArgIndex)
                                        val type = device?.let { callInt(it, "getType") }
                                        param.throwable != null ||
                                            type == null ||
                                            !isBtCommunicationDeviceType(type)
                                    }
                                }
                                if (cleared && commRouteBtActive.getAndSet(false)) {
                                    scheduleReload("comm_route_cleared")
                                }
                            }
                        },
                    )
                }

                updateRouteMethods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (!commRouteBtActive.get()) return
                                val broker = param.thisObject ?: return
                                val stillRequested = isBtCommRouteRequested(broker)
                                val shouldClear = stillRequested == false ||
                                    (stillRequested == null && !audioCallActive.get() && !btScoActive.get())
                                if (shouldClear && commRouteBtActive.getAndSet(false)) {
                                    scheduleReload("comm_route_updated")
                                }
                            }
                        },
                    )
                }
            }
            true
        }.onFailure {
            installedHooks.remove(key)
            HookLog.w(TAG, "AudioDeviceBroker communication-route hooks unavailable", it)
        }.getOrDefault(false)
    }

    private fun isBtCommunicationDeviceType(type: Int): Boolean =
        type == DEVICE_TYPE_BLUETOOTH_SCO || type == DEVICE_TYPE_BLE_HEADSET

    private fun isBtCommRouteRequested(broker: Any): Boolean? {
        val btSco = callBoolean(broker, "isBluetoothScoRequested")
            ?: callWithIntBoolean(broker, "isDeviceRequestedForCommunication", DEVICE_TYPE_BLUETOOTH_SCO)
        val bleHeadset = callBoolean(broker, "isBleHeadsetScoRequested")
            ?: callWithIntBoolean(broker, "isDeviceRequestedForCommunication", DEVICE_TYPE_BLE_HEADSET)
        if (btSco != null || bleHeadset != null) {
            return btSco == true || bleHeadset == true
        }
        val activeDevice = callObject(broker, "getCommunicationDevice")
            ?: callObject(broker, "requestedCommunicationDevice")
        if (activeDevice != null) {
            val type = callInt(activeDevice, "getType")
            if (type != null) return isBtCommunicationDeviceType(type)
        }
        val clients = getObjectField(broker, "mCommunicationRouteClients") as? Collection<*>
        if (clients != null) {
            return clients.any { client ->
                val dev = client?.let { callObject(it, "getDevice") ?: getObjectField(it, "mDevice") }
                val type = dev?.let { callInt(it, "getType") }
                type != null && isBtCommunicationDeviceType(type)
            }
        }
        return null
    }

    private fun cancelBtScoTimeout() {
        val handler = reloadHandlerRef.get() ?: return
        try { handler.removeCallbacksAndMessages(btScoTimeoutToken) } catch (_: Throwable) {}
    }

    private fun scheduleBtScoStartTimeout(btHelper: Any?) {
        val handler = runCatching { getOrCreateReloadHandler() }.getOrNull() ?: return
        val helperRef = java.lang.ref.WeakReference(btHelper)
        try {
            handler.removeCallbacksAndMessages(btScoTimeoutToken)
            handler.postDelayed(
                {
                    if (!btScoActive.get() || btScoConfirmed.get() || audioCallActive.get()) return@postDelayed
                    val helper = helperRef.get()
                    val scoOn = helper?.let { callBoolean(it, "isBluetoothScoOn") }
                    val scoState = helper?.let { getIntField(it, "mScoAudioState") }
                    val stillActive = scoOn == true || (scoState != null && scoState != SCO_STATE_INACTIVE)
                    if (!stillActive && btScoActive.getAndSet(false)) {
                        HookLog.i(TAG, "Cleared stale btScoActive after connect timeout")
                        scheduleReload("bt_sco_timeout")
                    }
                },
                btScoTimeoutToken,
                BT_SCO_CONNECT_TIMEOUT_MS,
            )
        } catch (_: Throwable) {}
    }

    private fun unloadAllActiveHelpers(reason: String) {
        val helpers = snapshotHelpers()
        if (helpers.isEmpty()) return
        for (helper in helpers) {
            unloadLoadedKeyphraseModels(helper, reason)
        }
    }

    private fun unloadLoadedKeyphraseModels(helper: Any, reason: String) {
        val lock = getObjectField(helper, "mLock") ?: return
        val identity = Binder.clearCallingIdentity()
        try {
            var unloaded = 0
            synchronized(lock) {
                if (getBooleanField(helper, "mIsDetached") == true) return
                val module = getObjectField(helper, "mModule") ?: return
                val modelMap = getObjectField(helper, "mModelDataMap") as? Map<*, *> ?: return
                if (modelMap.isEmpty()) return
                val models = ArrayList(modelMap.values)
                for (model in models) {
                    if (model == null) continue
                    if (callBoolean(model, "isKeyphraseModel") != true) continue
                    if (callBoolean(model, "isModelLoaded") != true) continue
                    // Only unload when the SoundModel payload is cached so reload is guaranteed.
                    if (callObject(model, "getSoundModel") == null) continue

                    if (callBoolean(model, "isModelStarted") == true) {
                        val stopStatus = callStopRecognitionLocked(helper, model, true)
                        if (stopStatus != 0 && callBoolean(model, "isModelStarted") == true) {
                            HookLog.w(TAG, "stopRecognitionLocked returned $stopStatus before unload ($reason)")
                            continue
                        }
                    }

                    if (callBoolean(model, "isModelLoaded") == true) {
                        val handle = callInt(model, "getHandle") ?: continue
                        val unloadStatus = callUnloadSoundModel(module, handle)
                        if (unloadStatus == 0) {
                            // Keep mRequested, mCallback, mRecognitionConfig, and mSoundModel intact
                            // so updateRecognitionLocked -> prepareForRecognition reloads automatically.
                            callVoid(model, "setNotLoaded")
                            unloaded++
                        } else {
                            HookLog.w(TAG, "unloadSoundModel(handle=$handle) returned $unloadStatus ($reason)")
                        }
                    }
                }
            }
            if (unloaded > 0) {
                HookLog.i(TAG, "Unloaded $unloaded keyphrase model(s) before $reason")
            }
        } catch (error: Throwable) {
            HookLog.w(TAG, "Failed to unload keyphrase models ($reason)", error)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun handleAlreadyUnloadedKeyphrase(helper: Any, keyphraseId: Int): Boolean {
        val lock = getObjectField(helper, "mLock") ?: return false
        return runCatching {
            synchronized(lock) {
                if (getBooleanField(helper, "mIsDetached") == true) return@synchronized false
                val model = callWithInt(helper, "getKeyphraseModelDataLocked", keyphraseId)
                    ?: return@synchronized false
                if (callBoolean(model, "isKeyphraseModel") != true) return@synchronized false
                if (callBoolean(model, "isModelNotLoaded") != true) return@synchronized false
                callWithBoolean(model, "setRequested", false)
                callWithInt(helper, "removeKeyphraseModelLocked", keyphraseId)
                true
            }
        }.getOrDefault(false)
    }

    private fun cancelPendingReload() {
        synchronized(reloadLock) {
            reloadGeneration++
            reloadSettlePending.set(false)
            val handler = reloadHandlerRef.get() ?: return
            try { handler.removeCallbacksAndMessages(reloadToken) } catch (_: Throwable) {}
        }
    }

    private fun scheduleReload(reason: String, attempt: Int = 0) {
        if (hasActiveGuard()) return
        val handler = runCatching { getOrCreateReloadHandler() }.getOrNull() ?: return
        val delayMs = if (attempt <= 0) RELOAD_DELAY_MS else RELOAD_RETRY_DELAYS_MS[(attempt - 1).coerceAtMost(RELOAD_RETRY_DELAYS_MS.lastIndex)]
        synchronized(reloadLock) {
            if (hasActiveGuard()) return
            val gen = ++reloadGeneration
            reloadSettlePending.set(true)
            val posted = runCatching {
                handler.removeCallbacksAndMessages(reloadToken)
                handler.postDelayed(
                    {
                        val shouldRun = synchronized(reloadLock) {
                            if (reloadGeneration != gen) return@synchronized false
                            reloadSettlePending.set(false)
                            true
                        }
                        if (!shouldRun || !isEnabled() || hasActiveGuard()) return@postDelayed
                        var needsRetry = false
                        for (helper in snapshotHelpers()) {
                            if (reloadHelper(helper, reason)) needsRetry = true
                        }
                        if (needsRetry && attempt < RELOAD_RETRY_DELAYS_MS.size && !hasActiveGuard()) {
                            scheduleReload("$reason#retry${attempt + 1}", attempt + 1)
                        }
                    },
                    reloadToken,
                    delayMs,
                )
            }.getOrDefault(false)
            if (!posted) {
                reloadSettlePending.set(false)
            }
        }
    }

    /** Returns true when at least one requested keyphrase model failed to reload and should be retried. */
    private fun reloadHelper(helper: Any, reason: String): Boolean {
        val lock = getObjectField(helper, "mLock") ?: return false
        val identity = Binder.clearCallingIdentity()
        var needsRetry = false
        try {
            var reloaded = 0
            synchronized(lock) {
                if (hasActiveGuard() || reloadSettlePending.get()) return false
                if (getBooleanField(helper, "mIsDetached") == true) return false
                if (getObjectField(helper, "mModule") == null) return false
                val modelMap = getObjectField(helper, "mModelDataMap") as? Map<*, *> ?: return false
                if (modelMap.isEmpty()) return false
                val models = ArrayList(modelMap.values)
                for (model in models) {
                    if (model == null) continue
                    if (callBoolean(model, "isKeyphraseModel") != true) continue
                    if (callBoolean(model, "isRequested") != true) continue
                    if (callBoolean(model, "isModelStarted") == true) continue
                    if (callBoolean(model, "isModelNotLoaded") != true) continue
                    val status = callUpdateRecognitionLocked(helper, model, true)
                    if (status == 0 && callBoolean(model, "isModelStarted") == true) {
                        reloaded++
                    } else if (status != 0) {
                        needsRetry = true
                        HookLog.w(TAG, "Reload updateRecognitionLocked returned $status ($reason)")
                    }
                }
            }
            if (reloaded > 0) {
                HookLog.i(TAG, "Reloaded and resumed $reloaded keyphrase model(s) after $reason")
            }
        } catch (error: Throwable) {
            needsRetry = true
            HookLog.w(TAG, "Failed to reload keyphrase models ($reason)", error)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        return needsRetry
    }

    private fun findField(cls: Class<*>, name: String): Field? {
        val perClass = fieldCache.get(cls)
        perClass[name]?.let { return it }
        var cur: Class<*>? = cls
        while (cur != null) {
            val found = runCatching { cur.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            if (found != null) {
                return perClass.putIfAbsent(name, found) ?: found
            }
            cur = cur.superclass
        }
        return null
    }

    private fun findMethod(cls: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        val perClass = methodCache.get(cls)
        val key = if (paramTypes.isEmpty()) {
            name
        } else {
            buildString {
                append(name)
                for (pt in paramTypes) append(':').append(pt.name)
            }
        }
        perClass[key]?.let { return it }
        var cur: Class<*>? = cls
        while (cur != null) {
            val found = runCatching {
                cur.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
            }.getOrNull()
            if (found != null) {
                return perClass.putIfAbsent(key, found) ?: found
            }
            cur = cur.superclass
        }
        return null
    }

    private fun getObjectField(target: Any, name: String): Any? =
        runCatching { findField(target.javaClass, name)?.get(target) }.getOrNull()

    private fun getBooleanField(target: Any, name: String): Boolean? =
        runCatching { findField(target.javaClass, name)?.getBoolean(target) }.getOrNull()

    private fun getIntField(target: Any, name: String): Int? =
        runCatching { findField(target.javaClass, name)?.getInt(target) }.getOrNull()

    private fun findMethodAssignable(cls: Class<*>, name: String, firstArgType: Class<*>, secondArgType: Class<*>): Method? {
        val exact = findMethod(cls, name, firstArgType, secondArgType)
        if (exact != null) return exact
        val perClass = methodCache.get(cls)
        val key = "$name~${firstArgType.name}:${secondArgType.name}"
        perClass[key]?.let { return it }
        var cur: Class<*>? = cls
        while (cur != null) {
            val found = runCatching {
                cur.declaredMethods.firstOrNull { m ->
                    m.name == name &&
                        m.parameterTypes.size == 2 &&
                        m.parameterTypes[0].isAssignableFrom(firstArgType) &&
                        m.parameterTypes[1] == secondArgType
                }?.apply { isAccessible = true }
            }.getOrNull()
            if (found != null) {
                return perClass.putIfAbsent(key, found) ?: found
            }
            cur = cur.superclass
        }
        return null
    }

    private fun callBoolean(target: Any, name: String): Boolean? =
        runCatching { findMethod(target.javaClass, name)?.invoke(target) as? Boolean }.getOrNull()

    private fun callInt(target: Any, name: String): Int? =
        runCatching { findMethod(target.javaClass, name)?.invoke(target) as? Int }.getOrNull()

    private fun callObject(target: Any, name: String): Any? =
        runCatching { findMethod(target.javaClass, name)?.invoke(target) }.getOrNull()

    private fun callVoid(target: Any, name: String) {
        try { findMethod(target.javaClass, name)?.invoke(target) } catch (_: Throwable) {}
    }

    private fun callWithBoolean(target: Any, name: String, value: Boolean) {
        try { findMethod(target.javaClass, name, Boolean::class.javaPrimitiveType!!)?.invoke(target, value) } catch (_: Throwable) {}
    }

    private fun callWithInt(target: Any, name: String, value: Int): Any? =
        runCatching { findMethod(target.javaClass, name, Int::class.javaPrimitiveType!!)?.invoke(target, value) }.getOrNull()

    private fun callWithIntBoolean(target: Any, name: String, value: Int): Boolean? =
        callWithInt(target, name, value) as? Boolean

    private fun callUnloadSoundModel(module: Any, handle: Int): Int =
        runCatching {
            findMethod(module.javaClass, "unloadSoundModel", Int::class.javaPrimitiveType!!)
                ?.invoke(module, handle) as? Int ?: Integer.MIN_VALUE
        }.getOrDefault(Integer.MIN_VALUE)

    private fun callStopRecognitionLocked(helper: Any, model: Any, notify: Boolean): Int =
        runCatching {
            val method = findMethodAssignable(
                helper.javaClass,
                "stopRecognitionLocked",
                model.javaClass,
                Boolean::class.javaPrimitiveType!!,
            ) ?: return@runCatching Integer.MIN_VALUE
            method.invoke(helper, model, notify) as? Int ?: Integer.MIN_VALUE
        }.getOrDefault(Integer.MIN_VALUE)

    private fun callUpdateRecognitionLocked(helper: Any, model: Any, notify: Boolean): Int =
        runCatching {
            val method = findMethodAssignable(
                helper.javaClass,
                "updateRecognitionLocked",
                model.javaClass,
                Boolean::class.javaPrimitiveType!!,
            ) ?: return@runCatching Integer.MIN_VALUE
            method.invoke(helper, model, notify) as? Int ?: Integer.MIN_VALUE
        }.getOrDefault(Integer.MIN_VALUE)
}
