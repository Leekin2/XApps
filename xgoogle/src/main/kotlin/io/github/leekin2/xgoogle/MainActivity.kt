package io.github.leekin2.xgoogle

import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.ui.AppLanguage
import io.github.leekin2.xgoogle.ui.AssistantInfo
import io.github.leekin2.xgoogle.ui.Look
import io.github.leekin2.xgoogle.ui.MaterialScreen
import io.github.leekin2.xgoogle.ui.MiuixScreen
import io.github.leekin2.xgoogle.ui.XGoogleState
import io.github.leekin2.xgoogle.ui.XGoogleTheme
import io.github.leekin2.xgoogle.ui.CompanionState
import io.github.leekin2.xgoogle.ui.DialogKind
import io.github.leekin2.xgoogle.ui.textsFor
import io.github.libxposed.service.XposedService
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val liveKeys = setOf(FeaturePolicy.CIRCLE_VIBRATE, FeaturePolicy.HEY_GOOGLE, FeaturePolicy.HEY_GOOGLE_DSP,
        FeaturePolicy.CIRCLE_LONG_PRESS, FeaturePolicy.CIRCLE_SIDE_HOLD, FeaturePolicy.CIRCLE_DOUBLE_TAP,
        FeaturePolicy.POWER_KEY)
    private val savingKeys = mutableSetOf<String>()
    private var preferences: SharedPreferences? = null
    private var companionCheckedThisResume = false
    private var companionCheckedAt: Long? = null
    private var companionUpdateOffered = false
    private var pendingCaptionPackage: String? = null
    private var state by mutableStateOf(XGoogleState())
    private val texts get() = textsFor(this, state.language)
    private val uiPreferences by lazy { getSharedPreferences("xgoogle_ui", MODE_PRIVATE) }
    private val sharedUiPreferences by lazy { getSharedPreferences("xapps_ui", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // First run follows the system language; afterwards the user's choice wins.
        val saved = uiPreferences.getString("language", null) ?: sharedUiPreferences.getString("language", null)
        val unsupported = XGoogleState.detectUnsupportedFeatures(this)
        val isTablet = DeviceCapabilities.isTablet()
        val hasGps = DeviceCapabilities.hasGps(this)
        state = state.copy(language = saved?.let(AppLanguage::of) ?: AppLanguage.forSystem(Locale.getDefault().language),
            features = cachedFeatures(unsupported),
            unsupportedFeatures = unsupported,
            isTablet = isTablet,
            hasGps = hasGps,
            look = Look(uiPreferences.getBoolean("hyper_style", sharedUiPreferences.getBoolean("hyper", true)),
                uiPreferences.getInt("look_theme", sharedUiPreferences.getInt("theme", 0)).coerceIn(0, 2),
                uiPreferences.getBoolean("look_monet", sharedUiPreferences.getBoolean("monet", false)),
                uiPreferences.getBoolean("look_blur", sharedUiPreferences.getBoolean("blur", false))))
        // If LSPosed never answers (module disabled), stop waiting and show the real state.
        window.decorView.postDelayed({ if (!isDestroyed && state.loading) state = state.copy(loading = false) }, 2000)
        setContent {
            var tab by rememberSaveable { mutableIntStateOf(0) }
            XGoogleTheme(state.look) {
                if (state.look.hyper) MiuixScreen(state, ::changeSetting, ::openAssistant, ::changeIconVisibility,
                    ::openModuleManager, ::openRepository, ::openTelegram, ::changeLanguage,
                    ::changeLook, ::confirmDialog, ::dismissDialog, { showDialog(DialogKind.RESTART) }, ::checkUpdates, ::openSupport,
                    ::openGoogleRestore, ::openEarthquakeAlerts, ::openLiveCaptionSettings, ::changeGoogleMount, ::finish, tab) { tab = it }
                else MaterialScreen(state, ::changeSetting, ::openAssistant, ::changeIconVisibility,
                    ::openModuleManager, ::openRepository, ::openTelegram, ::changeLanguage,
                    ::changeLook, ::confirmDialog, ::dismissDialog, { showDialog(DialogKind.RESTART) }, ::checkUpdates, ::openSupport,
                    ::openGoogleRestore, ::openEarthquakeAlerts, ::openLiveCaptionSettings, ::changeGoogleMount, ::finish, tab) { tab = it }
            }
        }
        SettingsConnection.connect(this)
    }

    override fun onResume() {
        super.onResume()
        companionCheckedThisResume = false
        state = state.copy(assistant = readAssistant(), iconHidden = iconHidden())
        refreshScopes()
        if (preferences != null && shouldCheckCompanion()) checkCompanion(false)
        refreshGoogleMount()
    }

    private fun runAsync(onRejected: (() -> Unit)? = null, task: () -> Unit) {
        if (isDestroyed || worker.isShutdown) {
            onRejected?.invoke()
            return
        }
        try {
            worker.execute(task)
        } catch (_: RejectedExecutionException) {
            onRejected?.invoke()
        }
    }

    override fun onDestroy() {
        SettingsConnection.detach(this)
        worker.shutdown()
        super.onDestroy()
    }

    fun onFrameworkChanged(service: XposedService?) {
        if (isDestroyed) return
        // The first callback arrives before LSPosed binds; keep showing the cached values.
        if (service == null && state.loading) return
        preferences = runCatching { service?.getRemotePreferences(FeatureConfig.GROUP) }.getOrNull()
        syncPreferences()
        if (service != null) requestMissingScope(service)
        refreshScopes()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && shouldCheckCompanion()) checkCompanion(false)
    }

    /**
     * LSPosed drops an app from the scope when it is reinstalled (Google Wallet, the Google app),
     * and XGoogle then silently stops working there. Ask LSPosed once per installation to add the
     * installed apps XGoogle works in back; the camera only while its Lens button is on, Wallet
     * only while its switch is on.
     */
    private fun requestMissingScope(service: XposedService) {
        try {
            val scope = service.scope.toSet()
            // The merged XApps scope.list also names the XSecurity/XNotify targets and the optional
            // Photos/Maps apps; ask only for the apps this XGoogle's switched-on features work in.
            val declared = activeScopes()
            val appVersion = runCatching { packageManager.getPackageInfo(packageName, 0).longVersionCode }.getOrDefault(0L)
            val missing = declared.filter { it.isNotEmpty() && it != FeatureScopes.SYSTEM && it !in scope }
                // Play services and GSF are asked for only when Timeline is turned on (requestScopes).
                .filter { it != TimelineHooks.GMS && it != TimelineHooks.GSF }
                .mapNotNull { name ->
                    val installed = runCatching { packageManager.getPackageInfo(name, 0).firstInstallTime }.getOrNull()
                    // Once per XApps version, so a dismissed request is offered again after an update.
                    installed?.let { name to "scope_asked_${name}_${it}_$appVersion" }
                }
                .filterNot { (_, asked) -> uiPreferences.getBoolean(asked, false) }
            if (missing.isEmpty()) return
            service.requestScope(missing.map { it.first }, object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    runOnUiThread { if (!isDestroyed) refreshScopes() }
                }
            })
            uiPreferences.edit().apply { missing.forEach { (_, asked) -> putBoolean(asked, true) } }.apply()
        } catch (_: Throwable) {}
    }

    private fun readAssistant(): AssistantInfo = when (val label = AssistantSelection.label(this)) {
        null -> AssistantInfo.Hidden
        "" -> AssistantInfo.None
        else -> AssistantInfo.App(label)
    }

    private fun changeLanguage(language: AppLanguage) {
        uiPreferences.edit().putString("language", language.code).apply()
        sharedUiPreferences.edit().putString("language", language.code).apply()
        state = state.copy(language = language)
    }

    private fun changeLook(look: Look) {
        uiPreferences.edit().putBoolean("hyper_style", look.hyper).putInt("look_theme", look.theme)
            .putBoolean("look_monet", look.monet).putBoolean("look_blur", look.blur).apply()
        sharedUiPreferences.edit().putBoolean("hyper", look.hyper).putInt("theme", look.theme)
            .putBoolean("monet", look.monet).putBoolean("blur", look.blur).apply()
        state = state.copy(look = look)
    }

    private fun syncPreferences() {
        val remote = preferences
        val unsupported = state.unsupportedFeatures
        val values = if (remote == null) state.features else XGoogleState.featureKeys.associateWith { key ->
            if (key in unsupported) {
                false
            } else {
                val def = FeaturePolicy.defaultValue(this, key)
                runCatching { remote.getBoolean(key, def) }.getOrNull() ?: def
            }
        }
        state = state.copy(connected = remote != null, features = values, loading = false)
        if (remote != null) cacheFeatures(values)
    }

    /** Last values read from LSPosed, so the screen opens without switches flipping. */
    private fun cachedFeatures(unsupported: Map<String, String> = state.unsupportedFeatures): Map<String, Boolean> =
        XGoogleState.featureKeys.associateWith { key ->
            if (key in unsupported) false
            else uiPreferences.getBoolean("feature_$key", FeaturePolicy.defaultValue(this, key))
        }

    private fun cacheFeatures(values: Map<String, Boolean>) {
        val editor = uiPreferences.edit()
        values.forEach { (key, enabled) -> editor.putBoolean("feature_$key", enabled) }
        editor.apply()
    }

    private fun changeSetting(key: String, enabled: Boolean) {
        if (state.busy || preferences == null || key in savingKeys || !state.isSupported(key)) return
        if (key == FeaturePolicy.LIVE_CAPTION) {
            changeLiveCaption(enabled)
            return
        }
        if (key == FeaturePolicy.HEY_GOOGLE && enabled) checkCompanion(true)
        else saveSetting(key, enabled)
        // On HyperOS the navigation handle and live translate reach Google through the companion.
        if (enabled && key in COMPANION_FEATURES && state.companion == CompanionState.MISSING && SystemCompatibility.isHyperOs())
            showDialog(DialogKind.COMPANION_OFFER)
        if (enabled) SettingsConnection.requestScopes(this, key) { result ->
            if (isDestroyed) return@requestScopes
            refreshScopes()
            if (state.dialog != DialogKind.NONE) return@requestScopes
            when (result) {
                SettingsConnection.ScopeResult.DENIED -> error(texts.scopeDenied)
                SettingsConnection.ScopeResult.SYSTEM_MISSING -> error(texts.scopeSystemMissing)
                else -> Unit
            }
        }
    }

    private fun saveSetting(key: String, enabled: Boolean, companionInstalled: Boolean? = null) {
        val settings = preferences ?: return
        if (!savingKeys.add(key)) return
        val t = texts
        val hyperOs = SystemCompatibility.isHyperOs()
        val appContext = applicationContext
        val companionState = state.companion
        // HyperOS already has a default-wallet action for double-pressing power, and the
        // companion owns the nav-handle key: change the system first, save only after it worked.
        val system: ((Boolean) -> Boolean)? = when {
            !hyperOs -> null
            key == FeaturePolicy.WALLET -> { on -> CompanionInstaller.applyHyperOsWalletPower(on); false }
            key == FeaturePolicy.NAVIGATION && (companionState.installed || companionState == CompanionState.UNKNOWN) -> { on ->
                if (companionState.installed || runCatching { CompanionState.valueOf(CompanionInstaller.check(appContext)).installed }.getOrDefault(false)) {
                    CompanionInstaller.applyHyperOsNavigationKey(on)
                }
                false
            }
            key == FeaturePolicy.POWER_KEY && (companionState.installed || companionState == CompanionState.UNKNOWN) -> { on ->
                if (companionState.installed || runCatching { CompanionState.valueOf(CompanionInstaller.check(appContext)).installed }.getOrDefault(false)) {
                    CompanionInstaller.applyHyperOsPowerKey(on)
                }
                false
            }
            key == FeaturePolicy.HEY_GOOGLE_DSP && (companionState.installed || companionState == CompanionState.UNKNOWN) -> { on ->
                if (companionState.installed || runCatching { CompanionState.valueOf(CompanionInstaller.check(appContext)).installed }.getOrDefault(false)) {
                    CompanionInstaller.applyHyperOsHotwordDspResult(on)
                } else false
            }
            else -> null
        }
        runAsync(onRejected = { savingKeys.remove(key) }) {
            var previousPayment: WalletPayment.Previous? = null
            var dspRebootRequired = false
            val result = runCatching {
                // The double press opens the default wallet: make sure that is Google before saving.
                if (key == FeaturePolicy.WALLET && enabled) previousPayment = WalletPayment(appContext).ensureGoogle()
                try {
                    system?.let { apply ->
                        dspRebootRequired = runCatching { apply(enabled) }.getOrElse {
                            throw if (it is RootShell.Failure) it
                            else IOException(if (key == FeaturePolicy.WALLET) t.errWalletPower else t.errSaveGeneric)
                        }
                    }
                    val editor = settings.edit().putBoolean(key, enabled)
                    companionInstalled?.let { editor.putBoolean("companion_ready", it) }
                    if (!editor.commit()) {
                        system?.let { apply -> try { val _ = apply(!enabled) } catch (_: Throwable) {} }
                        throw IOException(t.errSave)
                    }
                } catch (failure: Throwable) {
                    previousPayment?.let { previous ->
                        runCatching { WalletPayment(appContext).restore(previous) }
                            .onFailure { android.util.Log.w("XGoogle", "Failed to restore previous payment app", it) }
                    }
                    throw failure
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                savingKeys.remove(key)
                result.onSuccess {
                    state = state.copy(features = state.features + (key to enabled))
                    cacheFeatures(state.features)
                    if (key == FeaturePolicy.TIMELINE && !enabled) SettingsConnection.dropIntegrityScopes(null, false)
                    refreshScopes()
                    // Most hooks are put in place as their app starts (Wallet's too); the vibration
                    // switch is read live, and Hey Google has its own install dialog.
                    if (key !in liveKeys) android.widget.Toast.makeText(this, t.restartHint, android.widget.Toast.LENGTH_LONG).show()
                    if (dspRebootRequired) android.widget.Toast.makeText(this, t.dspRebootHint, android.widget.Toast.LENGTH_LONG).show()
                    if (previousPayment != null) android.widget.Toast.makeText(this, t.walletDefaultSet, android.widget.Toast.LENGTH_LONG).show()
                }.onFailure { error(failureText(it, t.errSaveGeneric)) }
            }
        }
    }

    private fun refreshGoogleMount() {
        runAsync {
            val mounted = runCatching { CompanionInstaller.googleMountEnabled() }.getOrNull()
            runOnUiThread {
                if (!isDestroyed) state = state.copy(googleMountEnabled = mounted)
            }
        }
    }

    private fun changeGoogleMount(enabled: Boolean) {
        if (state.googleMountBusy || state.googleMountEnabled == null) return
        state = state.copy(googleMountBusy = true)
        runAsync(onRejected = { state = state.copy(googleMountBusy = false) }) {
            val result = runCatching { CompanionInstaller.setGoogleMountEnabled(enabled) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                state = state.copy(googleMountBusy = false)
                result.onSuccess { state = state.copy(googleMountEnabled = enabled) }
                    .onFailure { failure ->
                        error(if (failure is RootShell.Failure) failureText(failure, texts.googleMountError)
                            else texts.googleMountError)
                    }
            }
        }
    }

    private fun checkCompanion(enableAfterCheck: Boolean) {
        if (state.busy) return
        val lastCheck = companionCheckedAt
        if (!enableAfterCheck && (companionCheckedThisResume ||
            (lastCheck != null && SystemClock.elapsedRealtime() - lastCheck < 30_000L))) return
        companionCheckedThisResume = true
        state = state.copy(busy = true, companion = CompanionState.CHECKING)
        val appContext = applicationContext
        runAsync(onRejected = { state = state.copy(busy = false) }) {
            val result = runCatching { CompanionState.valueOf(CompanionInstaller.check(appContext)) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                state = state.copy(busy = false)
                result.onSuccess { installed ->
                    companionCheckedAt = SystemClock.elapsedRealtime()
                    state = state.copy(companion = installed)
                    if (enableAfterCheck) when (installed) {
                        CompanionState.READY, CompanionState.PENDING, CompanionState.OUTDATED, CompanionState.NOT_MOUNTED -> saveSetting(FeaturePolicy.HEY_GOOGLE, true, true)
                        CompanionState.DISABLED -> showDialog(DialogKind.DISABLED)
                        else -> showDialog(DialogKind.INSTALL)
                    }
                    else if (!installed.installed && state.features[FeaturePolicy.HEY_GOOGLE] == true)
                        saveSetting(FeaturePolicy.HEY_GOOGLE, false, false)
                    if (enableAfterCheck || state.dialog != DialogKind.NONE) return@onSuccess
                    // Offer each once: an update per app run, the install once per phone.
                    if (installed == CompanionState.OUTDATED && !companionUpdateOffered) {
                        companionUpdateOffered = true
                        showDialog(DialogKind.COMPANION_UPDATE)
                    } else if (installed == CompanionState.MISSING && SystemCompatibility.isHyperOs()
                        && !uiPreferences.getBoolean("companion_offered", false)) {
                        uiPreferences.edit().putBoolean("companion_offered", true).apply()
                        showDialog(DialogKind.COMPANION_OFFER)
                    }
                }.onFailure {
                    companionCheckedAt = null
                    state = state.copy(companion = CompanionState.UNKNOWN)
                    if (enableAfterCheck) error(if (it is RootShell.Failure) failureText(it, texts.errCheckCompanion) else texts.errCheckCompanion)
                }
            }
        }
    }

    private data class HyperOsDisabledFlags(val navigationOff: Boolean, val powerOff: Boolean, val dspOff: Boolean)

    private fun captureHyperOsDisabledFlags() = HyperOsDisabledFlags(
        navigationOff = state.features[FeaturePolicy.NAVIGATION] == false,
        powerOff = state.features[FeaturePolicy.POWER_KEY] == false,
        dspOff = state.features[FeaturePolicy.HEY_GOOGLE_DSP] == false,
    )

    private fun installCompanionAndApplyFlags(appContext: android.content.Context, flags: HyperOsDisabledFlags): Boolean? {
        CompanionInstaller.install(appContext)
        val mounted = runCatching { CompanionInstaller.googleMountEnabled() }.getOrNull()
        // Without these markers the companion's first boot would override disabled preferences.
        if (SystemCompatibility.isHyperOs()) {
            if (flags.navigationOff) CompanionInstaller.applyHyperOsNavigationKey(false)
            if (flags.powerOff) CompanionInstaller.applyHyperOsPowerKey(false)
            if (flags.dspOff) CompanionInstaller.applyHyperOsHotwordDspResult(false)
        }
        return mounted
    }

    /** Hey Google turns itself on with the install; an update or the Circle to Search offer leaves it as it is. */
    private fun installCompanion(enableHeyGoogle: Boolean = true) {
        val settings = preferences ?: return
        companionCheckedAt = null
        state = state.copy(busy = true, companion = CompanionState.INSTALLING, dialog = DialogKind.NONE)
        val t = texts
        val appContext = applicationContext
        val flags = captureHyperOsDisabledFlags()
        runAsync(onRejected = { state = state.copy(busy = false, companion = CompanionState.UNKNOWN) }) {
            var mounted: Boolean? = null
            val result = runCatching {
                mounted = installCompanionAndApplyFlags(appContext, flags)
                val editor = settings.edit().putBoolean("companion_ready", true)
                if (enableHeyGoogle) editor.putBoolean(FeaturePolicy.HEY_GOOGLE, true)
                if (!editor.commit())
                    throw IOException(t.errCompanionSaved)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                state = state.copy(
                    busy = false,
                    googleMountEnabled = if (result.isSuccess) mounted else state.googleMountEnabled,
                )
                syncPreferences()
                result.onSuccess {
                    state = state.copy(companion = CompanionState.PENDING)
                    showDialog(if (enableHeyGoogle) DialogKind.INSTALLED else DialogKind.COMPANION_DONE)
                }.onFailure {
                    state = state.copy(companion = CompanionState.UNKNOWN)
                    error(failureText(it, t.errCompanionInstall))
                }
            }
        }
    }

    /**
     * Live Caption stages ASI and PCS during module installation so overlay metamodules pick up
     * the privileged apps cleanly. Enabling verifies both packages first and rolls back the marker
     * on failure; disabling always removes the marker and turns the preference off even if the
     * module reinstall fails.
     */
    private fun changeLiveCaption(enabled: Boolean) {
        val settings = preferences ?: return
        if (enabled) {
            val missing = CaptionPackages.missing(this)
            if (missing.isNotEmpty()) {
                pendingCaptionPackage = missing.first()
                showDialog(DialogKind.CAPTION_INSTALL)
                return
            }
        }
        if (!savingKeys.add(FeaturePolicy.LIVE_CAPTION)) return
        companionCheckedAt = null
        val previousCompanion = state.companion
        state = state.copy(busy = true, companion = CompanionState.INSTALLING, dialog = DialogKind.NONE)
        val t = texts
        val appContext = applicationContext
        val flags = captureHyperOsDisabledFlags()
        runAsync(onRejected = {
            savingKeys.remove(FeaturePolicy.LIVE_CAPTION)
            state = state.copy(busy = false, companion = previousCompanion)
        }) {
            var mounted: Boolean? = null
            if (enabled) {
                var markerSet = false
                val result = runCatching {
                    CompanionInstaller.setLiveCaption(true)
                    markerSet = true
                    mounted = installCompanionAndApplyFlags(appContext, flags)
                    if (!CompanionInstaller.liveCaptionPrepared()) throw IOException(t.errLiveCaptionPrepare)
                    val editor = settings.edit()
                        .putBoolean(FeaturePolicy.LIVE_CAPTION, true)
                        .putBoolean("companion_ready", true)
                    if (!editor.commit()) throw IOException(t.errSave)
                }
                if (result.isFailure && markerSet) {
                    runCatching { CompanionInstaller.setLiveCaption(false) }
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    savingKeys.remove(FeaturePolicy.LIVE_CAPTION)
                    state = state.copy(
                        busy = false,
                        googleMountEnabled = if (result.isSuccess) mounted else state.googleMountEnabled,
                    )
                    syncPreferences()
                    result.onSuccess {
                        state = state.copy(companion = CompanionState.PENDING)
                        refreshScopes()
                        showDialog(DialogKind.COMPANION_DONE)
                        SettingsConnection.requestScopes(this, FeaturePolicy.LIVE_CAPTION) { scopeResult ->
                            if (isDestroyed) return@requestScopes
                            refreshScopes()
                            if (state.dialog != DialogKind.NONE) return@requestScopes
                            when (scopeResult) {
                                SettingsConnection.ScopeResult.DENIED -> error(texts.scopeDenied)
                                SettingsConnection.ScopeResult.SYSTEM_MISSING -> error(texts.scopeSystemMissing)
                                else -> Unit
                            }
                        }
                    }.onFailure {
                        state = state.copy(companion = CompanionState.UNKNOWN)
                        error(failureText(it, t.errCompanionInstall))
                    }
                }
            } else {
                var markerCleared = false
                var installFailure: Throwable? = null
                val result = runCatching {
                    CompanionInstaller.setLiveCaption(false)
                    markerCleared = true
                    try {
                        mounted = installCompanionAndApplyFlags(appContext, flags)
                    } catch (failure: Throwable) {
                        installFailure = failure
                    }
                    val editor = settings.edit().putBoolean(FeaturePolicy.LIVE_CAPTION, false)
                    if (installFailure == null) editor.putBoolean("companion_ready", true)
                    if (!editor.commit()) throw IOException(t.errSave)
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    savingKeys.remove(FeaturePolicy.LIVE_CAPTION)
                    state = state.copy(
                        busy = false,
                        googleMountEnabled = if (result.isSuccess && installFailure == null) mounted else state.googleMountEnabled,
                    )
                    syncPreferences()
                    refreshScopes()
                    when {
                        result.isFailure && !markerCleared -> {
                            state = state.copy(companion = previousCompanion)
                            error(failureText(result.exceptionOrNull()!!, t.errSaveGeneric))
                        }
                        result.isFailure -> {
                            state = state.copy(companion = CompanionState.UNKNOWN)
                            error(failureText(result.exceptionOrNull()!!, t.errSave))
                        }
                        installFailure != null -> {
                            state = state.copy(companion = CompanionState.UNKNOWN)
                            error(t.errLiveCaptionDisableReinstall)
                        }
                        else -> {
                            state = state.copy(companion = CompanionState.PENDING)
                            showDialog(DialogKind.COMPANION_DONE)
                        }
                    }
                }
            }
        }
    }

    private fun openAssistant() {
        runCatching { AssistantSelection.open(this) }.onFailure { error(texts.errOpenAssistant) }
    }

    // The alias class is under the code namespace, which differs from the application id.
    private val launcherAlias get() = ComponentName(this, "io.github.leekin2.xapps.Launcher")

    private fun iconHidden() = runCatching {
        packageManager.getComponentEnabledSetting(launcherAlias) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }.getOrDefault(false)

    private fun changeIconVisibility(hidden: Boolean) {
        if (hidden) showDialog(DialogKind.HIDE_ICON) else setIconHidden(false)
    }

    private fun setIconHidden(hidden: Boolean) {
        runCatching {
            packageManager.setComponentEnabledSetting(launcherAlias,
                if (hidden) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP)
            state = state.copy(iconHidden = hidden)
        }.onFailure { error(texts.errIcon) }
    }

    private fun confirmDialog() {
        val dialog = state.dialog
        dismissDialog()
        when (dialog) {
            DialogKind.INSTALL -> installCompanion()
            DialogKind.COMPANION_UPDATE, DialogKind.COMPANION_OFFER -> installCompanion(false)
            DialogKind.HIDE_ICON -> setIconHidden(true)
            DialogKind.RESTART -> restartApps()
            DialogKind.UPDATE -> openUrl(UpdateChecker.RELEASES, texts.errRepository)
            DialogKind.RESTORE_INSTALL -> runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$RESTORE_PACKAGE"))) }
                .onFailure { openUrl("https://play.google.com/store/apps/details?id=$RESTORE_PACKAGE", texts.errRestore) }
            DialogKind.CAPTION_INSTALL -> {
                val pkg = pendingCaptionPackage ?: CaptionPackages.ASI
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg"))) }
                    .onFailure { openUrl("https://play.google.com/store/apps/details?id=$pkg", texts.errLiveCaptionStore) }
            }
            else -> Unit
        }
    }

    private fun activeScopes(): List<String> {
        val navigationOn = state.features[FeaturePolicy.NAVIGATION] == true && state.isSupported(FeaturePolicy.NAVIGATION)
        return state.features.filter { (key, on) ->
            on && state.isSupported(key) && (key != FeaturePolicy.CIRCLE_DOUBLE_TAP || navigationOn)
        }.keys.flatMap { key -> FeatureScopes.required(this, key) }.distinct()
    }

    /**
     * HyperOS hides LSPosed's scope request notice, so the status card lists what is missing:
     * the LSPosed scopes of every switched-on feature that are installed but not ticked.
     */
    private fun refreshScopes() {
        val scope = runCatching { SettingsConnection.currentScope() }.getOrNull()
        if (scope == null || !state.connected) { state = state.copy(missingScopes = emptyList(), missingTimelineScopes = false); return }
        val missingPackages = activeScopes()
            .filter { it !in scope }
        val missing = missingPackages.mapNotNull { name ->
                if (name == FeatureScopes.SYSTEM) name
                else runCatching { packageManager.getApplicationInfo(name, 0) }.getOrNull()
                    ?.let { packageManager.getApplicationLabel(it).toString() }
            }
        state = state.copy(missingScopes = missing, missingTimelineScopes =
            missingPackages.any { it == "com.google.android.gms" || it == "com.google.android.gsf" })
    }

    private fun shouldCheckCompanion() = SystemCompatibility.isHyperOs() || usesCompanion()

    private fun usesCompanion() = state.features[FeaturePolicy.HEY_GOOGLE] == true ||
        state.features[FeaturePolicy.LIVE_CAPTION] == true ||
        (SystemCompatibility.isHyperOs() && COMPANION_FEATURES.any { state.features[it] == true })

    /**
     * Opens LSPosed, asking for XGoogle's page (enable switch and scope list). LSPosed builds that
     * ignore outside links (2.2.1 on HyperOS) just open their main screen; parasitic LSPosed 2.x
     * launches via shell's BugreportWarningActivity.
     */
    private fun openModuleManager() {
        if (state.missingScopes.isEmpty() && state.companion == CompanionState.OUTDATED) {
            showDialog(DialogKind.COMPANION_UPDATE)
            return
        }
        val user = android.os.Process.myUid() / 100000
        val module = Intent(Intent.ACTION_MAIN).setComponent(ComponentName("org.lsposed.manager", "org.lsposed.manager.ui.activity.MainActivity"))
            .setData(Uri.parse("module://$packageName:$user"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (runCatching { startActivity(module) }.isSuccess) return
        val launch = packageManager.getLaunchIntentForPackage("org.lsposed.manager")
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launch != null && runCatching { startActivity(launch) }.isSuccess) return
        val parasitic = Intent(Intent.ACTION_MAIN)
            .addCategory("org.lsposed.manager.LAUNCH_MANAGER")
            .setComponent(ComponentName("com.android.shell", "com.android.shell.BugreportWarningActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { startActivity(parasitic) }.isSuccess) return
        val t = texts
        runAsync {
            val result = runCatching {
                val output = RootShell.run(
                    "am start --user $user -c org.lsposed.manager.LAUNCH_MANAGER com.android.shell/.BugreportWarningActivity",
                    10,
                )
                if ("Error" in output) throw IOException(output)
            }
            runOnUiThread {
                if (!isDestroyed) result.onFailure { error(t.errLsposed) }
            }
        }
    }

    private fun checkUpdates() {
        if (state.update == io.github.leekin2.xgoogle.ui.UpdateStatus.CHECKING) return
        state = state.copy(update = io.github.leekin2.xgoogle.ui.UpdateStatus.CHECKING)
        val installedCode = runCatching { packageManager.getPackageInfo(packageName, 0).longVersionCode }.getOrDefault(0L)
        runAsync(onRejected = { state = state.copy(update = io.github.leekin2.xgoogle.ui.UpdateStatus.IDLE) }) {
            val result = runCatching { UpdateChecker.latest() }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onSuccess { release ->
                    if (UpdateChecker.isNewer(release, BuildConfig.VERSION_NAME, installedCode)) {
                        state = state.copy(update = io.github.leekin2.xgoogle.ui.UpdateStatus.AVAILABLE,
                            updateVersion = UpdateChecker.displayVersion(release.version, release.versionCode),
                            dialog = DialogKind.UPDATE)
                    } else state = state.copy(update = io.github.leekin2.xgoogle.ui.UpdateStatus.LATEST)
                }.onFailure { state = state.copy(update = io.github.leekin2.xgoogle.ui.UpdateStatus.FAILED) }
            }
        }
    }

    private fun openSupport() = openUrl("https://t.me/Xgooogle", texts.errSupport)

    /**
     * Google Play services runs the Android Earthquake Alerts System on China ROMs too, but HyperOS
     * China's Settings has no Safety & emergency page to reach its switch. The screen is not
     * exported, so it is opened as root.
     */
    private fun openEarthquakeAlerts() {
        val t = texts
        val user = android.os.Process.myUid() / 100000
        runAsync {
            val result = runCatching {
                val output = RootShell.run("am start --user $user -n $EARTHQUAKE_ACTIVITY", 15)
                // am can report a missing activity and still exit 0.
                if ("Error" in output) throw IOException(output)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onFailure { error(t.errEarthquake) }
            }
        }
    }

    /** Opens ASI's Live Caption settings activity directly as root (hidden from HyperOS Settings). */
    private fun openLiveCaptionSettings() {
        val t = texts
        val user = android.os.Process.myUid() / 100000
        runAsync {
            val result = runCatching {
                val output = RootShell.run(
                    "am start --user $user -a ${CaptionPackages.SETTINGS_ACTION} -p ${CaptionPackages.ASI}",
                    15,
                )
                if ("Error" in output) throw IOException(output)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onFailure { error(t.errLiveCaptionSettings) }
            }
        }
    }

    /**
     * China ROMs have no Google setup wizard, so the Google backup is never offered after a reset.
     * Android Switch's cloud restore needs WRITE_SECURE_SETTINGS. Check the actual grant first:
     * a failed root command must not be ignored, or Switch crashes when Restore is pressed.
     * Its main screen is the last resort.
     */
    private fun openGoogleRestore() {
        if (state.restoreOpening) return
        if (runCatching { packageManager.getPackageInfo(RESTORE_PACKAGE, 0) }.isFailure) {
            showDialog(DialogKind.RESTORE_INSTALL)
            return
        }
        val restore = Intent().setClassName(RESTORE_PACKAGE, RESTORE_ACTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val t = texts
        val user = android.os.Process.myUid() / 100000
        val appPm = applicationContext.packageManager
        state = state.copy(restoreOpening = true)
        runAsync(onRejected = { state = state.copy(restoreOpening = false) }) {
            // On Pixels Android Switch is a system app; installed from Play it lacks the secure
            // settings permission and crashes when it records the restore (skipped or finished).
            val preparation = runCatching {
                GoogleRestoreAccess.prepare(
                    { appPm.checkPermission(GoogleRestoreAccess.SECURE_SETTINGS, RESTORE_PACKAGE) == PackageManager.PERMISSION_GRANTED },
                    { RootShell.run("pm grant --user $user $RESTORE_PACKAGE ${GoogleRestoreAccess.SECURE_SETTINGS}", 15) }
                )
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val failure = preparation.exceptionOrNull()
                if (failure != null) {
                    state = state.copy(restoreOpening = false)
                    android.util.Log.w("XGoogle", "RESTORE: permission preparation failed", failure)
                    error(t.errRestorePermission)
                    return@runOnUiThread
                }
                if (runCatching { startActivity(restore) }.isSuccess) {
                    state = state.copy(restoreOpening = false)
                    return@runOnUiThread
                }
                runAsync(onRejected = { state = state.copy(restoreOpening = false) }) {
                    val result = runCatching {
                        val output = RootShell.run("am start --user $user -n $RESTORE_PACKAGE/$RESTORE_ACTIVITY", 15)
                        // am can report a missing activity and still exit 0.
                        if ("Error" in output) throw IOException(output)
                    }
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        state = state.copy(restoreOpening = false)
                        if (result.isSuccess) return@runOnUiThread
                        val fallback = packageManager.getLaunchIntentForPackage(RESTORE_PACKAGE)
                        if (fallback != null) {
                            runCatching { startActivity(fallback) }.onFailure { error(t.errRestore) }
                        } else {
                            error(t.errRestore)
                        }
                    }
                }
            }
        }
    }

    private fun openUrl(url: String, failure: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.onFailure { error(failure) }
    }

    /** Restarts the scope apps with root so most switches apply without a reboot. */
    private fun restartApps() {
        if (state.restarting) return
        val scope = runCatching { SettingsConnection.currentScope() }.getOrNull() ?: return
        state = state.copy(restarting = true)
        val t = texts
        runAsync(onRejected = { state = state.copy(restarting = false) }) {
            val result = runCatching { RootShell.run(ScopeRestart.command(scope, android.os.Process.myUid() / 100000), 30) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                state = state.copy(restarting = false)
                result.onSuccess { android.widget.Toast.makeText(this, t.restartDone, android.widget.Toast.LENGTH_LONG).show() }
                    .onFailure { error(failureText(it, t.errRestart)) }
            }
        }
    }

    /** Words root and Wallet payment problems; other errors keep their own (already translated) text. */
    private fun failureText(failure: Throwable, fallback: String): String {
        val t = texts
        return when (failure) {
            is RootShell.Failure -> when (failure.reason) {
                RootShell.Reason.AUTHORIZATION -> t.rootDenied
                RootShell.Reason.UNAVAILABLE -> t.rootMissing
                RootShell.Reason.TIMEOUT -> t.rootTimeout
                else -> fallback + "\n\n" + t.rootFailed
            }
            is WalletPayment.Failure -> when (failure.problem) {
                WalletPayment.Problem.NO_WALLET -> t.errNoWallet
                WalletPayment.Problem.NO_NFC -> t.errNoNfc
                else -> t.errWalletPayment
            }
            else -> failure.message ?: fallback
        }
    }

    private fun showDialog(kind: DialogKind) { state = state.copy(dialog = kind) }
    private fun dismissDialog() { state = state.copy(dialog = DialogKind.NONE) }
    private fun error(message: String) { state = state.copy(dialog = DialogKind.ERROR, dialogText = message) }
    private fun openRepository() {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Leekin2/XGoogle"))) }
            .onFailure { error(texts.errRepository) }
    }
    private fun openTelegram() {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/emcleek"))) }
            .onFailure { error(texts.errTelegram) }
    }

}

/** HyperOS features that reach Google through the companion module, besides Hey Google. */
private val COMPANION_FEATURES = setOf(FeaturePolicy.NAVIGATION, FeaturePolicy.LIVE_TRANSLATE, FeaturePolicy.POWER_KEY)

private const val RESTORE_PACKAGE = "com.google.android.apps.restore"
private const val EARTHQUAKE_ACTIVITY = "com.google.android.gms/com.google.android.location.settings.EAlertSettingsV31Activity"
private const val RESTORE_ACTIVITY = "com.google.android.apps.pixelmigrate.cloudrestore.component.CloudRestoreFlowActivity"
