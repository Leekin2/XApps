package io.github.leekin2.xsecurity

import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xapps.common.RootShell
import io.github.leekin2.xsecurity.ui.Actions
import io.github.leekin2.xsecurity.ui.AppEntry
import io.github.leekin2.xsecurity.ui.AppLanguage
import io.github.leekin2.xsecurity.ui.ChoiceDialogState
import io.github.leekin2.xsecurity.ui.ClipboardDialogState
import io.github.leekin2.xsecurity.ui.Look
import io.github.leekin2.xsecurity.ui.MaterialScreen
import io.github.leekin2.xsecurity.ui.MiuixScreen
import io.github.leekin2.xsecurity.ui.UiState
import io.github.leekin2.xsecurity.ui.XTheme
import io.github.leekin2.xsecurity.ui.textsFor
import io.github.libxposed.service.XposedService
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

open class MainActivity : ComponentActivity() {
    /** The XAod panel subclass shows only the always-on display options. */
    protected open val aodOnly = false

    internal companion object {
        /** Set once the install's defaults have been frozen; keeps updates from resetting choices. */
        const val MATERIALIZED = "defaults_materialized"
        const val ROOT_TIMEOUT_SECONDS = 15L

        internal val KASHI_MASTER_CHILDREN: Map<String, List<String>> = mapOf(
            Features.KASHI_GAME_ALL to listOf(
                Features.GAME_MODES, Features.GT_SUPER_RES, Features.GT_HDR, Features.GT_DYNAMIC_PERF,
                Features.GT_TOUCH, Features.GT_MI_TIME, Features.GT_EXTRAS, Features.GAME_MACRO, Features.GAME_NETWORK,
            ),
            Features.KASHI_VIDEO_ALL to listOf(
                Features.VIDEO_TOOLBOX, Features.VIDEO_THEATRE, Features.VIDEO_DOLBY, Features.VIDEO_MEMC,
                Features.VIDEO_SUPER_RES, Features.VIDEO_CONTOURS, Features.VIDEO_TEMP_LIMIT,
            ),
            Features.KASHI_CALL_ALL to listOf(
                Features.CALL_TOOLBOX, Features.CALL_NOISE_REDUCTION,
            ),
            Features.KASHI_POWER_ALL to listOf(
                Features.BATTERY_LIFE, Features.POWER_EXTRAS,
            ),
            Features.KASHI_SYSTEM_ALL to listOf(
                Features.TOOLBOX, Features.DOCK, Features.CAR_SICKNESS, Features.SECOND_SPACE, Features.WARNINGS,
            ),
        )

        internal fun requiresFrameworkRestart(key: String): Boolean =
            key in Features.CORE_PATCH || key in arrayOf(
                Features.FLAG_SECURE, Features.POWER_SAVE_REFRESH, Features.POWER_SAVE_BRIGHTNESS,
                Features.HOME_SEARCH_GOOGLE, Features.DARK_MODE_ALL_APPS, Features.NIGHT_EYE_PROTECTION,
                Features.STORE_FORCE_CHOOSER, Features.STORE_GETAPPS_MINI, Features.CLIPBOARD_WHITELIST,
                Features.THEME_FIX_RESET, Features.FREEFORM_MOTION_CUES, Features.VOLUME_SAFETY_OFF,
                Features.NOTIFY_SHORT_VIBRATION, Features.MMS_COPY_CODE, Features.AOD_ALL, Features.AOD_KITS,
            )

        /**
         * Preserves enabled pre-1.4 sub-features when materializing consolidated Kashi master keys
         * for an existing install instead of clobbering them with false.
         */
        internal fun migratedKashiMasterValue(
            master: String,
            hadRun: Boolean,
            remote: SharedPreferences,
            local: SharedPreferences?,
            supported: (String) -> Boolean,
        ): Boolean {
            if (!hadRun || !supported(master)) return false
            val children = KASHI_MASTER_CHILDREN[master] ?: return false
            for (child in children) {
                if (!supported(child)) continue
                if (remote.contains(child)) {
                    if (runCatching { remote.getBoolean(child, false) }.getOrDefault(false)) return true
                } else if (local != null && local.contains(child)) {
                    if (runCatching { local.getBoolean(child, false) }.getOrDefault(false)) return true
                } else if (!Features.isVideoOption(child) && Features.legacyDefault(child)) {
                    return true
                }
            }
            return false
        }

        internal fun requiredScopes(
            aodOnly: Boolean,
            values: Map<String, Boolean>,
            hasTelephony: Boolean,
            hasMms: Boolean,
            hasAod: Boolean,
            nativeLauncher: Boolean = false,
        ): Set<String> = if (aodOnly) {
            buildSet {
                add("com.android.systemui")
                add("com.miui.aod")
                if (hasAod && values[Features.AOD_FULLSCREEN] == true) add("com.android.settings")
                if (values[Features.AOD_KITS] == true || (hasAod && values[Features.AOD_ALL] == true)) add("system")
            }
        } else {
            val supported = buildSet {
                add("system")
                add("com.miui.securitycenter")
                add("com.miui.powerkeeper")
                add("com.android.updater")
                add("com.xiaomi.joyose")
                add("com.android.thememanager")
                add("com.miui.guardprovider")
                add("com.xiaomi.finddevice")
                add("com.android.settings")
                add("com.android.systemui")
                if (hasTelephony) add("com.android.phone")
                if (hasMms) add("com.android.mms")
                if (hasAod) add("com.miui.aod")
            }
            // The privacy targets are asked for only while their own switch is on.
            val privacy = mapOf(
                Features.PRIVACY_OPERATOR to "com.mobiletools.systemhelper",
                Features.PRIVACY_TELECOM to "com.xiaomi.registration",
                Features.PRIVACY_MISIGHT to "com.miui.misightservice",
                Features.PRIVACY_AD_USAGE to "com.miui.systemAdSolution"
            ).filter { values[it.key] == true }.values
            val gameCenter = if (values[Features.GAME_CENTER_ADS_OFF] == true) listOf("com.miui.securityadd") else emptyList()
            val keyboard = if (values[Features.ENHANCED_KEYBOARD] == true) listOf("com.google.android.inputmethod.latin") else emptyList()
            val screenshot = if (values[Features.SCREENSHOT_MAX_QUALITY] == true || values[Features.SCREENSHOT_NO_CROP_LIMIT] == true)
                listOf("com.miui.screenshot") else emptyList()
            // On 0-DEX native launchers (HyperOS 4 Flutter/Rust MiuiHome), HOME_SEARCH_GOOGLE runs
            // strictly in system_server and com.miui.home cannot be hooked by LSPosed.
            val launcher = if (!nativeLauncher && (values[Features.HOME_SEARCH_GOOGLE] == true
                    || values[Features.HOME_PRESTART] == true || values[Features.HOME_REPORT] == true))
                listOf("com.miui.home") else emptyList()
            val backup = if (values[Features.BACKUP_SEARCH] == true) listOf("com.miui.backup") else emptyList()
            val recorder = if (values[Features.REC_PAUSE] == true || values[Features.REC_FPS_120] == true
                    || values[Features.REC_DRAW] == true || values[Features.REC_HIDE_STATUS_BAR] == true
                    || values[Features.REC_HIDE_NOTIFICATIONS] == true)
                listOf("com.miui.screenrecorder") else emptyList()
            val flagship = if (values[Features.GALLERY_EDITOR_UNLOCK] == true) FlagshipAppHooks.PACKAGES else emptySet()
            supported + privacy + gameCenter + keyboard + screenshot + launcher + backup + recorder + flagship
        }
    }
    private var preferences: SharedPreferences? = null
    private var state by mutableStateOf(UiState())
    @Volatile private var isNativeLauncher = false
    private var bindGeneration = 0L
    private val keyGenerations = mutableMapOf<String, Long>()
    private val intGenerations = mutableMapOf<String, Long>()
    private var clipboardGeneration = 0L
    private var lastLiveBroadcastAt = 0L
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "XSecurity-ui").apply { isDaemon = true }
    }
    private val connectTimeout = Runnable {
        if (!isFinishing && !isDestroyed && state.connected == null && XSecurityApp.current() == null) {
            state = state.copy(connected = false)
        }
    }
    private val texts get() = textsFor(state.language)

    /** The switches shown before LSPosed connects, and the screen's own choices. */
    private val local get() = getSharedPreferences("xsecurity_switches", MODE_PRIVATE)
    private val ui get() = getSharedPreferences("xsecurity_ui", MODE_PRIVATE)

    private val serviceWatcher = java.util.function.Consumer<XposedService?> { service ->
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (service == null) {
                bindGeneration++
                preferences = null
                if (state.connected != null) state = state.copy(connected = false, missingScopes = emptyList())
            } else bind(service)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // First run follows the system language; afterwards the user's choice wins.
        val language = runCatching { ui.getString("language", null) }.getOrNull()?.let(AppLanguage::of)
            ?: AppLanguage.forSystem(Locale.getDefault().language)
        val unsupportedReasons = buildUnsupportedReasons()
        val hasTelephony = Features.allowTelephony(this)
        val hasHardwareAon = DeviceCapabilities.hasHardwareAon()
        val nativeHome = runCatching {
            val info = packageManager.getApplicationInfo("com.miui.home", 0)
            info.flags and android.content.pm.ApplicationInfo.FLAG_HAS_CODE == 0
        }.getOrDefault(false)
        isNativeLauncher = nativeHome
        state = state.copy(
            aodOnly = aodOnly,
            values = Features.ALL.associateWith { runCatching { Features.read(this, local, it) }.getOrDefault(Features.defaultValue(it)) },
            language = language,
            nativeLauncher = nativeHome,
            look = Look(
                hyper = runCatching { ui.getBoolean("hyper", true) }.getOrDefault(true),
                theme = runCatching { ui.getInt("theme", 0) }.getOrDefault(0).coerceIn(0, 2),
                monet = runCatching { ui.getBoolean("monet", false) }.getOrDefault(false),
                blur = runCatching { ui.getBoolean("blur", false) }.getOrDefault(false),
            ),
            iconHidden = iconHidden(),
            clipboardApps = runCatching { local.getStringSet(Features.CLIPBOARD_APPS, emptySet()) }.getOrNull()?.size ?: 0,
            ints = io.github.leekin2.xsecurity.ui.CHOICES.values.associate {
                it.key to sanitizeInt(it.key, runCatching { local.getInt(it.key, it.default) }.getOrDefault(it.default))
            } + io.github.leekin2.xsecurity.ui.EXTRA_INT_DEFAULTS.mapValues { (k, def) ->
                sanitizeInt(k, runCatching { local.getInt(k, def) }.getOrDefault(def))
            },
            unsupportedReasons = unsupportedReasons,
            hasHardwareAon = hasHardwareAon,
            hasTelephony = hasTelephony,
        )
        val actions = Actions(
            onChange = ::change,
            onRestart = ::restartApps,
            onLanguage = ::changeLanguage,
            onLook = ::changeLook,
            onSettings = { state = state.copy(settingsOpen = it) },
            onLsposed = ::openLsposed,
            onHideIcon = ::setIconHidden,
            onPickClipboardApps = ::pickClipboardApps,
            onOpenExtendUnlock = ::openExtendUnlock,
            onPickChoice = ::pickChoice,
            onOpenKits = ::openKits,
            onRequestScopes = ::requestScopesNow,
            onSelectChoice = ::applyChoice,
            onDismissChoice = { state = state.copy(choiceDialog = null) },
            onSaveClipboardApps = ::saveClipboardApps,
            onDismissClipboard = { state = state.copy(clipboardDialog = null) },
            onBack = ::finish,
            onIntPreview = ::previewInt,
            onIntCommit = ::commitInt,
            onOpenPowerKeeperMenu = ::openPowerKeeperMenu,
        )
        setContent {
            XTheme(state.look) {
                if (state.look.hyper) MiuixScreen(state, actions) else MaterialScreen(state, actions)
            }
        }
        XSecurityApp.watch(serviceWatcher)
        // LSPosed hands its service right after the process starts; give a slow boot a few seconds.
        window.decorView.postDelayed(connectTimeout, 6000)
    }

    override fun onResume() {
        super.onResume()
        refreshOnResume()
    }

    protected open fun refreshOnResume() {
        val service = XSecurityApp.current() ?: return
        if (preferences == null) return
        val currentValues = state.values
        val bGen = bindGeneration
        runOnWorker {
            val missing = computeMissingScopes(service, currentValues)
            runOnUiThread {
                if (!isFinishing && !isDestroyed && bindGeneration == bGen) {
                    state = state.copy(missingScopes = missing)
                }
            }
        }
    }

    override fun onDestroy() {
        window.decorView.removeCallbacks(connectTimeout)
        XSecurityApp.unwatch(serviceWatcher)
        worker.shutdown()
        super.onDestroy()
    }

    private fun runOnWorker(onRejected: (() -> Unit)? = null, task: () -> Unit) {
        if (worker.isShutdown) {
            onRejected?.invoke()
            return
        }
        try {
            worker.execute(task)
        } catch (_: Throwable) {
            onRejected?.invoke()
        }
    }

    private fun bind(service: XposedService) {
        val bGen = ++bindGeneration
        val keySnapshot = keyGenerations.toMap()
        val intSnapshot = intGenerations.toMap()
        val clipSnapshot = clipboardGeneration
        runOnWorker {
            val remote = runCatching { service.getRemotePreferences(Features.GROUP) }
                .onFailure { android.util.Log.e(Hooks.TAG, "LSPosed settings unavailable", it) }.getOrNull()
            if (remote == null) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && bindGeneration == bGen) {
                        preferences = null
                        state = state.copy(connected = false, missingScopes = emptyList())
                    }
                }
                return@runOnWorker
            }
            materializeDefaults(remote)
            // Retired features are removed from both UI and hooks, including stored choices.
            val retired = arrayOf("powerkeeper_no_kill", "autostart_keep_grants", "system_reduce_cleaning",
                "developer_signature_test", "developer_downgrade_test", "developer_test_packages", "developer_certificate_sha256",
                "ims_icon_support", "ims_restart_pending", "gallery_google_backup", "find_device")
            if (retired.any { remote.contains(it) }) {
                try { remote.edit().apply { retired.forEach { remove(it) } }.commit() } catch (_: Throwable) {}
            }
            val values = Features.ALL.associateWith { Features.read(this@MainActivity, remote, it) }
            val clipApps = runCatching { remote.getStringSet(Features.CLIPBOARD_APPS, null) }.getOrNull() ?: emptySet()
            val ints = io.github.leekin2.xsecurity.ui.CHOICES.values.associate { choice ->
                choice.key to sanitizeInt(choice.key, runCatching { remote.getInt(choice.key, choice.default) }.getOrDefault(choice.default))
            } + io.github.leekin2.xsecurity.ui.EXTRA_INT_DEFAULTS.mapValues { (k, def) ->
                sanitizeInt(k, runCatching { remote.getInt(k, def) }.getOrDefault(def))
            }
            local.edit().apply {
                retired.forEach { remove(it) }
                values.forEach { (k, v) -> putBoolean(k, v) }
                putStringSet(Features.CLIPBOARD_APPS, clipApps.toSet())
                ints.forEach { (k, v) -> putInt(k, v) }
            }.apply()
            val missing = computeMissingScopes(service, values)
            runOnUiThread {
                if (isFinishing || isDestroyed || bindGeneration != bGen) return@runOnUiThread
                preferences = remote
                val mergedValues = values.mapValues { (k, v) ->
                    if (keyGenerations[k] == keySnapshot[k]) v else (state.values[k] ?: v)
                }
                val mergedInts = ints.mapValues { (k, v) ->
                    if (intGenerations[k] == intSnapshot[k]) v else (state.ints[k] ?: v)
                }
                val mergedClip = if (clipboardGeneration == clipSnapshot) clipApps.size else state.clipboardApps
                state = state.copy(
                    connected = true,
                    values = mergedValues,
                    clipboardApps = mergedClip,
                    ints = mergedInts,
                    missingScopes = missing
                )
                requestMissingScope(service, mergedValues, force = false)
            }
        }
    }

    /**
     * One time per install, freeze the effective settings so later default changes never reset
     * them. A new install starts with everything off; an install that has run before keeps its
     * pre-1.4 defaults (and any switch it already stored). Runs before settings are read, so the
     * stored values win from here on. Keys the user has already set are left untouched.
     */
    private fun materializeDefaults(remote: SharedPreferences) {
        if (!runCatching { remote.getBoolean(MATERIALIZED, false) }.getOrDefault(false)) {
            val hadRun = Features.ALL.any { remote.contains(it) || local.contains(it) } || ui.all.isNotEmpty()
            val editor = remote.edit()
            for (key in Features.ALL) {
                if (key != Features.APP_INFO_BUTTONS && !Features.defaultValue(key) && !Features.isVideoOption(key) && !remote.contains(key)) {
                    val value = if (key in KASHI_MASTER_CHILDREN) {
                        migratedKashiMasterValue(key, hadRun, remote, local) { Features.isSupported(this, it) }
                    } else if (hadRun && Features.isSupported(this, key)) {
                        Features.legacyDefault(key)
                    } else {
                        false
                    }
                    editor.putBoolean(key, value)
                }
            }
            try { editor.putBoolean(MATERIALIZED, true).commit() } catch (_: Throwable) {}
        }
        // Inherit the effective master after freezing old defaults, while retaining explicit choices.
        if (!remote.contains(Features.APP_INFO_BUTTONS)) {
            val appInfo = runCatching { remote.getBoolean(Features.APP_INFO, false) }.getOrDefault(false)
            try { remote.edit().putBoolean(Features.APP_INFO_BUTTONS, appInfo).commit() } catch (_: Throwable) {}
        }
    }

    private fun buildUnsupportedReasons(): Map<String, String> = buildMap {
        for (key in Features.ALL) {
            val reason = runCatching { Features.unsupportedReasonCode(this@MainActivity, key) }.getOrNull()
            if (reason != null) put(key, reason)
        }
    }

    private fun computeMissingScopes(service: XposedService, values: Map<String, Boolean>): List<String> = runCatching {
        val scope = service.scope.toSet()
        val required = requiredScopes(
            aodOnly = aodOnly,
            values = values,
            hasTelephony = Features.allowTelephony(this),
            hasMms = Features.allowMms(this),
            hasAod = Features.allowAodHardware(),
            nativeLauncher = isNativeLauncher,
        )
        required.filter { it !in scope }
            .filter { it == "system" || runCatching { packageManager.getPackageInfo(it, 0) }.isSuccess }
            .sorted()
    }.getOrDefault(emptyList())

    private fun requestScopesNow() {
        val service = XSecurityApp.current()
        if (service == null) {
            openLsposed()
            return
        }
        requestMissingScope(service, state.values, force = true)
    }

    /**
     * Keep the fixed module targets selected. In XApps the scope is shared with XGoogle and XNotify,
     * so nothing outside this list is removed (the separate XSecurity removed unrelated entries).
     * Auto-prompts once per app version; explicit taps ([force] = true) always re-request.
     */
    private fun requestMissingScope(service: XposedService, values: Map<String, Boolean>, force: Boolean) {
        val bGen = bindGeneration
        runOnWorker {
            val missing = computeMissingScopes(service, values)
            runOnUiThread {
                if (!isFinishing && !isDestroyed && bindGeneration == bGen) {
                    state = state.copy(missingScopes = missing)
                }
            }
            if (missing.isEmpty()) return@runOnWorker
            val asked = getSharedPreferences("xsecurity_scope", MODE_PRIVATE)
            val version = runCatching { packageManager.getPackageInfo(packageName, 0).longVersionCode }.getOrDefault(0L)
            val requestKey = "asked:" + missing.joinToString("|")
            if (!force && runCatching { asked.getLong(requestKey, 0) }.getOrDefault(0L) == version) return@runOnWorker
            val listener = object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed || bindGeneration != bGen) return@runOnUiThread
                        val currentValues = state.values
                        runOnWorker {
                            val remaining = computeMissingScopes(service, currentValues)
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && bindGeneration == bGen) {
                                    state = state.copy(missingScopes = remaining)
                                }
                            }
                        }
                    }
                }
                override fun onScopeRequestFailed(message: String) {
                    android.util.Log.w(Hooks.TAG, "Scope request failed: $message")
                    runOnUiThread {
                        if (isFinishing || isDestroyed || bindGeneration != bGen) return@runOnUiThread
                        val currentValues = state.values
                        runOnWorker {
                            val remaining = computeMissingScopes(service, currentValues)
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && bindGeneration == bGen) {
                                    state = state.copy(missingScopes = remaining)
                                    if (force) openLsposed()
                                }
                            }
                        }
                    }
                }
            }
            val requested = runCatching {
                service.requestScope(missing, listener)
                asked.edit().putLong(requestKey, version).apply()
                true
            }.onFailure { android.util.Log.e(Hooks.TAG, "Scope request failed", it) }.getOrDefault(false)
            if (!requested && force) {
                runOnUiThread { if (!isFinishing && !isDestroyed) openLsposed() }
            }
        }
    }

    private fun change(key: String, value: Boolean) {
        if (value && !io.github.leekin2.xsecurity.ui.isFeatureSupportedOnDevice(state, key)) {
            val reason = io.github.leekin2.xsecurity.ui.unsupportedReasonText(state.unsupportedReasons[key], state.language)
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
            return
        }
        if (value && !io.github.leekin2.xsecurity.ui.featureAvailable(state, key)) {
            Toast.makeText(this, io.github.leekin2.xsecurity.ui.nativeLauncherHint(state.language), Toast.LENGTH_LONG).show()
            return
        }
        val remote = preferences
        if (remote == null) {
            Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show()
            return
        }
        val previous = state.values[key] == true
        val bGen = bindGeneration
        val kGen = (keyGenerations[key] ?: 0L) + 1L
        keyGenerations[key] = kGen
        val updatedValues = state.values + (key to value)
        state = state.copy(values = updatedValues)
        if (requiresFrameworkRestart(key)) {
            Toast.makeText(this, io.github.leekin2.xsecurity.ui.frameworkRestartHint(state.language), Toast.LENGTH_LONG).show()
        }
        val failMsg = texts.notConnected
        val app = applicationContext
        runOnWorker(
            onRejected = {
                if (!isFinishing && !isDestroyed && bindGeneration == bGen && keyGenerations[key] == kGen) {
                    state = state.copy(values = state.values + (key to previous))
                }
            }
        ) {
            val saved = runCatching { remote.edit().putBoolean(key, value).commit() }.getOrDefault(false)
            if (saved) {
                local.edit().putBoolean(key, value).apply()
                if (key == Features.AOD_KITS) sendAodLiveBroadcast(enabled = value)
                if (value) XSecurityApp.current()?.let { requestMissingScope(it, updatedValues, force = false) }
            } else {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && bindGeneration == bGen && keyGenerations[key] == kGen) {
                        state = state.copy(values = state.values + (key to previous))
                    }
                    Toast.makeText(app, failMsg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Lets the user pick which apps may read the clipboard in the background. */
    private fun pickClipboardApps() {
        val remote = preferences
        if (remote == null) {
            Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show()
            return
        }
        if (worker.isShutdown) return
        val selfPkg = packageName
        val pm = applicationContext.packageManager
        val pickTitle = texts.features[io.github.leekin2.xsecurity.ui.PICK_CLIPBOARD]?.title ?: ""
        runOnWorker {
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(launcher, 0)
                .map { AppEntry(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
                .filter { it.packageName != selfPkg }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase(Locale.ROOT) }
            val chosen = runCatching { remote.getStringSet(Features.CLIPBOARD_APPS, null) }.getOrNull()?.toSet() ?: emptySet()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (preferences == null) return@runOnUiThread
                state = state.copy(clipboardDialog = ClipboardDialogState(pickTitle, apps, chosen))
            }
        }
    }

    private fun saveClipboardApps(nextSet: Set<String>) {
        state = state.copy(clipboardDialog = null)
        val currentRemote = preferences
        if (currentRemote == null) {
            Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show()
            return
        }
        val previousCount = state.clipboardApps
        val bGen = bindGeneration
        val cGen = ++clipboardGeneration
        state = state.copy(clipboardApps = nextSet.size)
        val failMsg = texts.notConnected
        val app = applicationContext
        runOnWorker(
            onRejected = {
                if (!isFinishing && !isDestroyed && bindGeneration == bGen && clipboardGeneration == cGen) {
                    state = state.copy(clipboardApps = previousCount)
                }
            }
        ) {
            val saved = runCatching {
                currentRemote.edit().putStringSet(Features.CLIPBOARD_APPS, nextSet).commit()
            }.getOrDefault(false)
            if (saved) {
                local.edit().putStringSet(Features.CLIPBOARD_APPS, nextSet).apply()
            } else {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && bindGeneration == bGen && clipboardGeneration == cGen) {
                        state = state.copy(clipboardApps = previousCount)
                    }
                    Toast.makeText(app, failMsg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Value picker for a switch that takes one; saved where the hooks read it. */
    private fun pickChoice(switchKey: String) {
        val choice = io.github.leekin2.xsecurity.ui.CHOICES[switchKey] ?: return
        if (preferences == null) return Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show()
        val shown = state.ints[choice.key] ?: choice.default
        val pick = texts.features[choice.pick]
        state = state.copy(
            choiceDialog = ChoiceDialogState(
                switchKey = switchKey,
                title = pick?.title ?: "",
                values = choice.values,
                labels = choice.values.map { choice.format(it, state.language) },
                selectedValue = shown,
            )
        )
    }

    private fun applyChoice(switchKey: String, value: Int) {
        state = state.copy(choiceDialog = null)
        val choice = io.github.leekin2.xsecurity.ui.CHOICES[switchKey] ?: return
        commitInt(choice.key, value)
    }

    private fun previewInt(intKey: String, rawValue: Int) {
        val value = sanitizeInt(intKey, rawValue)
        state = state.copy(ints = state.ints + (intKey to value))
        val now = SystemClock.uptimeMillis()
        if (now - lastLiveBroadcastAt >= 60L) {
            lastLiveBroadcastAt = now
            sendAodLiveForInt(intKey, value)
        }
    }

    private fun commitInt(intKey: String, rawValue: Int) {
        val value = sanitizeInt(intKey, rawValue)
        val remote = preferences ?: return Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show()
        val defaultVal = io.github.leekin2.xsecurity.ui.CHOICES.values.firstOrNull { it.key == intKey }?.default
            ?: io.github.leekin2.xsecurity.ui.EXTRA_INT_DEFAULTS[intKey] ?: 0
        val previous = state.ints[intKey] ?: defaultVal
        val bGen = bindGeneration
        val iGen = (intGenerations[intKey] ?: 0L) + 1L
        intGenerations[intKey] = iGen
        state = state.copy(ints = state.ints + (intKey to value))
        sendAodLiveForInt(intKey, value)
        val failMsg = texts.notConnected
        val app = applicationContext
        runOnWorker(
            onRejected = {
                if (!isFinishing && !isDestroyed && bindGeneration == bGen && intGenerations[intKey] == iGen) {
                    state = state.copy(ints = state.ints + (intKey to previous))
                }
            }
        ) {
            val saved = runCatching {
                val edit = remote.edit().putInt(intKey, value)
                if (intKey == Features.AOD_KITS_Y) {
                    val curStyles = remote.getString(Features.AOD_KITS_STYLES, "") ?: ""
                    edit.putString(Features.AOD_KITS_STYLES, KitLayout.clearStyles(curStyles, true, false))
                }
                edit.commit()
            }.getOrDefault(false)
            if (saved) {
                local.edit().putInt(intKey, value).apply()
            } else {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && bindGeneration == bGen && intGenerations[intKey] == iGen) {
                        state = state.copy(ints = state.ints + (intKey to previous))
                    }
                    Toast.makeText(app, failMsg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun sanitizeInt(intKey: String, value: Int): Int = when (intKey) {
        Features.AOD_KITS_Y -> io.github.leekin2.xsecurity.ui.clampAodKitsY(value)
        Features.AOD_CHARGING_POS -> io.github.leekin2.xsecurity.ui.clampAodChargingPos(value)
        else -> value
    }

    private fun sendAodLiveForInt(intKey: String, value: Int) {
        when (intKey) {
            Features.AOD_KITS_Y -> sendAodLiveBroadcast(y = value)
            Features.AOD_CHARGING_POS -> sendAodLiveBroadcast(chargingPos = value)
            Features.AOD_GLOW_COLOR -> sendAodLiveBroadcast(glowColor = value)
            Features.AOD_NOW_PLAYING_STYLE -> sendAodLiveBroadcast(nowPlayingStyle = value)
        }
    }

    /** Sends partial live updates to System UI & AOD so changes apply without rebooting. */
    private fun sendAodLiveBroadcast(
        enabled: Boolean? = null,
        y: Int? = null,
        chargingPos: Int? = null,
        glowColor: Int? = null,
        nowPlayingStyle: Int? = null,
    ) {
        val app = applicationContext
        for (targetPkg in arrayOf("com.android.systemui", "com.miui.aod")) {
            try {
                val intent = Intent(AodOverlay.ACTION_KITS).setPackage(targetPkg)
                if (enabled != null) intent.putExtra("enabled", enabled)
                if (y != null) {
                    intent.putExtra("y", y)
                    intent.putExtra("y_all", true)
                }
                if (chargingPos != null) intent.putExtra("charging_pos", chargingPos)
                if (glowColor != null) intent.putExtra("glow_color", glowColor)
                if (nowPlayingStyle != null) intent.putExtra("now_playing_style", nowPlayingStyle)
                app.sendBroadcast(intent)
            } catch (_: Throwable) {}
        }
    }

    /** Syncs AOD preferences changed in KitsActivity and recomputes missing scopes against the fresh values. */
    protected fun refreshAodState() {
        val service = XSecurityApp.current() ?: return
        val bGen = bindGeneration
        val kitsKeyGen = keyGenerations[Features.AOD_KITS]
        val yIntGen = intGenerations[Features.AOD_KITS_Y]
        val posIntGen = intGenerations[Features.AOD_CHARGING_POS]
        val baseValues = state.values
        runOnWorker {
            val remote = runCatching { service.getRemotePreferences(Features.GROUP) }.getOrNull() ?: return@runOnWorker
            val kitsEnabled = runCatching { Features.read(this@MainActivity, remote, Features.AOD_KITS) }.getOrNull()
            val kitsY = runCatching { remote.getInt(Features.AOD_KITS_Y, 0) }.getOrNull()
            val chargingPos = runCatching { remote.getInt(Features.AOD_CHARGING_POS, 120) }.getOrNull()
            try {
                local.edit().apply {
                    if (kitsEnabled != null) putBoolean(Features.AOD_KITS, kitsEnabled)
                    if (kitsY != null) putInt(Features.AOD_KITS_Y, kitsY)
                    if (chargingPos != null) putInt(Features.AOD_CHARGING_POS, chargingPos)
                }.apply()
            } catch (_: Throwable) {}
            val effectiveValues = if (kitsEnabled != null) baseValues + (Features.AOD_KITS to kitsEnabled) else baseValues
            val missing = computeMissingScopes(service, effectiveValues)
            runOnUiThread {
                if (isFinishing || isDestroyed || bindGeneration != bGen) return@runOnUiThread
                var nextValues = state.values
                if (kitsEnabled != null && keyGenerations[Features.AOD_KITS] == kitsKeyGen) {
                    nextValues = nextValues + (Features.AOD_KITS to kitsEnabled)
                }
                var nextInts = state.ints
                if (kitsY != null && intGenerations[Features.AOD_KITS_Y] == yIntGen) {
                    nextInts = nextInts + (Features.AOD_KITS_Y to io.github.leekin2.xsecurity.ui.clampAodKitsY(kitsY))
                }
                if (chargingPos != null && intGenerations[Features.AOD_CHARGING_POS] == posIntGen) {
                    nextInts = nextInts + (Features.AOD_CHARGING_POS to io.github.leekin2.xsecurity.ui.clampAodChargingPos(chargingPos))
                }
                if (nextValues != state.values || nextInts != state.ints || missing != state.missingScopes) {
                    state = state.copy(values = nextValues, ints = nextInts, missingScopes = missing)
                }
            }
        }
    }

    private fun changeLanguage(language: AppLanguage) {
        ui.edit().putString("language", language.code).apply()
        state = state.copy(language = language)
    }

    private fun changeLook(look: Look) {
        ui.edit().putBoolean("hyper", look.hyper).putInt("theme", look.theme)
            .putBoolean("monet", look.monet).putBoolean("blur", look.blur).apply()
        state = state.copy(look = look)
    }

    /** Opens XSecurity's page in LSPosed (or LSPosed's main screen / parasitic shell host). */
    private fun openLsposed() {
        val user = android.os.Process.myUid() / 100000
        val module = Intent(Intent.ACTION_MAIN).setComponent(ComponentName("org.lsposed.manager", "org.lsposed.manager.ui.activity.MainActivity"))
            .setData(Uri.parse("module://$packageName:$user"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val parasitic = Intent(Intent.ACTION_MAIN)
            .addCategory("org.lsposed.manager.LAUNCH_MANAGER")
            .setComponent(ComponentName("com.android.shell", "com.android.shell.BugreportWarningActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { startActivity(module); true }.getOrDefault(false)
            || runCatching { startActivity(packageManager.getLaunchIntentForPackage("org.lsposed.manager")!!); true }.getOrDefault(false)
            || runCatching { startActivity(parasitic); true }.getOrDefault(false)
        if (launched) return
        val hint = io.github.leekin2.xsecurity.ui.lsposedOpenHint(state.language, state.hasTelephony)
        val fallbackMsg = if (state.connected == true) hint else texts.notConnected
        if (worker.isShutdown) {
            Toast.makeText(this, fallbackMsg, Toast.LENGTH_LONG).show()
            return
        }
        val app = applicationContext
        runOnWorker(onRejected = { Toast.makeText(this, fallbackMsg, Toast.LENGTH_LONG).show() }) {
            val ok = runCatching {
                val (code, out) = runRoot("am start --user $user -c org.lsposed.manager.LAUNCH_MANAGER com.android.shell/.BugreportWarningActivity")
                code == 0 && !out.contains("Error:", ignoreCase = true) && !out.contains("Exception", ignoreCase = true)
            }.getOrDefault(false)
            if (!ok) runOnUiThread {
                Toast.makeText(app, fallbackMsg, Toast.LENGTH_LONG).show()
            }
        }
    }

    // The alias class is under the code namespace, which differs from the application id.
    private val launcherAlias get() = ComponentName(this, "io.github.leekin2.xapps.Launcher")

    private fun iconHidden() = runCatching {
        packageManager.getComponentEnabledSetting(launcherAlias) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }.getOrDefault(false)

    /** Hides or shows the home screen icon; the app still opens from LSPosed when hidden. */
    private fun setIconHidden(hidden: Boolean) {
        runCatching {
            packageManager.setComponentEnabledSetting(launcherAlias,
                if (hidden) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP)
            state = state.copy(iconHidden = hidden)
        }.onFailure { Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show() }
    }

    /** Opens XAod's lock screen kits editor. */
    private fun openKits() {
        runCatching {
            startActivity(android.content.Intent(this, io.github.leekin2.xsecurity.KitsActivity::class.java))
        }.onFailure { Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show() }
    }

    private fun runRoot(cmd: String): Pair<Int, String> {
        val process = ProcessBuilder("su", "-c", RootShell.bounded(cmd, ROOT_TIMEOUT_SECONDS.toInt()))
            .redirectErrorStream(true).start()
        try {
            runCatching { process.outputStream.close() }
            val out = StringBuilder()
            val reader = Thread({
                try {
                    process.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(1024)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            synchronized(out) {
                                if (out.length < 4096) out.append(buf, 0, minOf(n, 4096 - out.length))
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }, "XSecurity-su-read").apply { isDaemon = true; start() }
            val finished = process.waitFor(ROOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                reader.interrupt()
                reader.join(500)
                return -1 to synchronized(out) { out.toString() }
            }
            reader.join(1000)
            return process.exitValue() to synchronized(out) { out.toString() }
        } finally {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun openExtendUnlock() {
        val app = applicationContext
        val failMsg = texts.features[io.github.leekin2.xsecurity.ui.EXTEND_UNLOCK_FAILED]?.title ?: texts.restartFailed
        runOnWorker(onRejected = { Toast.makeText(this, failMsg, Toast.LENGTH_LONG).show() }) {
            val ok = runCatching {
                runRoot("am start -n com.google.android.gms/.trustagent.TrustAgentSearchEntryPointActivity").first == 0
            }.getOrDefault(false)
            if (!ok) runOnUiThread {
                Toast.makeText(app, failMsg, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Opens PowerKeeper's hidden CloudInfoActivity directly on devices without a dialer. */
    private fun openPowerKeeperMenu() {
        val app = applicationContext
        val failMsg = texts.features[io.github.leekin2.xsecurity.ui.POWERKEEPER_MENU_FAILED]?.title ?: texts.restartFailed
        runOnWorker(onRejected = { Toast.makeText(this, failMsg, Toast.LENGTH_LONG).show() }) {
            val ok = runCatching {
                val (code, out) = runRoot("am start -n com.miui.powerkeeper/${PowerKeeperHooks.CLOUD_INFO} --es caller contacts")
                code == 0 && !out.contains("Error:", ignoreCase = true) && !out.contains("Exception", ignoreCase = true)
            }.getOrDefault(false)
            if (!ok) runOnUiThread {
                Toast.makeText(app, failMsg, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Changes apply when the scope apps start again; this needs root. */
    private fun restartApps() {
        if (worker.isShutdown) return
        val t = texts
        val app = applicationContext
        state = state.copy(restarting = true)
        // Runs on the single-threaded worker so every queued RemotePreferences.commit() flushes first.
        runOnWorker(onRejected = { if (!isFinishing && !isDestroyed) state = state.copy(restarting = false) }) {
            // Root is proven by "id -u" printing 0; a process that is already gone is not a failure.
            // Processes are found by exact name: "pkill -f" would also match (and kill) this shell.
            val cmd = if (aodOnly) {
                "id -u; for p in \$(pidof com.miui.aod com.miui.aod:keyguardeditor com.android.systemui); do kill \$p; done; true"
            } else {
                val names = (linkedSetOf(
                    "com.miui.securitycenter", "com.miui.securitycenter.remote", "com.miui.securitycenter.power",
                    "com.miui.securitycenter:ui", "com.miui.securitycenter.bootaware", "com.miui.powerkeeper",
                    "com.xiaomi.joyose", "com.android.updater", "com.android.thememanager", "com.miui.guardprovider",
                    "com.xiaomi.finddevice", "com.android.settings", "com.android.mms", "com.miui.home",
                    "com.miui.aod", "com.miui.screenshot", "com.miui.backup"
                ) + FlagshipAppHooks.PACKAGES).joinToString(" ")
                "id -u; am force-stop com.miui.securityadd; am force-stop com.miui.securitycenter; am force-stop com.android.updater; " +
                    "for p in \$(pidof $names); do kill \$p; done; true"
            }
            val ok = runCatching {
                val (code, output) = runRoot(cmd)
                code >= 0 && output.lineSequence().firstOrNull()?.trim() == "0"
            }.getOrDefault(false)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) state = state.copy(restarting = false)
                Toast.makeText(app, if (ok) t.restarted else t.restartFailed, Toast.LENGTH_LONG).show()
            }
        }
    }
}
