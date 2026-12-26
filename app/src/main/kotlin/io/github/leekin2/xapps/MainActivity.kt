// HyperOS-style components from compose-miuix-ui/miuix (Apache-2.0).
package io.github.leekin2.xapps

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.HighlightOff
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsControllerCompat
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xapps.common.ServiceHub
import io.github.leekin2.xgoogle.UpdateChecker
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.window.WindowDialog
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** One XApps part: its switch key, texts, icon and the screen holding its own settings. */
private class Part(val key: String, val title: Int, val summary: Int, val icon: ImageVector, val color: Color,
                   val settings: Class<out Activity>, val oldPackage: String)

private val PARTS = listOf(
    Part(Parts.GOOGLE, R.string.google, R.string.google_summary, Icons.Rounded.Search, Color(0xFF4285F4),
        io.github.leekin2.xgoogle.MainActivity::class.java, "io.github.leekin2.xgoogle"),
    Part(Parts.SECURITY, R.string.security, R.string.security_summary, Icons.Rounded.Shield, Color(0xFF34A853),
        io.github.leekin2.xsecurity.MainActivity::class.java, "io.github.leekin2.xsecurity"),
    Part(Parts.NOTIFY, R.string.notify, R.string.notify_summary, Icons.Rounded.Notifications, Color(0xFFFF8A00),
        io.github.leekin2.xnotify.SettingsActivity::class.java, "io.github.leekin2.xnotify"),
    Part(Parts.AOD, R.string.aod, R.string.aod_summary, Icons.Rounded.DarkMode, Color(0xFF5B5BD6),
        io.github.leekin2.xsecurity.AodActivity::class.java, "io.github.leekin2.xaod"),
)

class MainActivity : ComponentActivity() {
    internal companion object {
        const val TAG = "XApps"
        const val FREEPPS_REFRESH_COOLDOWN_MS = 30_000L
        const val PREF_AUTO_UPDATE_CHECK = "auto_update_check"
        const val PREF_FREEPPS_INTRO_HIDDEN = "freepps_intro_hidden"
        const val PREF_UPDATE_CHECKED_AT = "update_checked_at"
        const val PREF_UPDATE_VERSION = "update_version"
        const val PREF_UPDATE_CODE = "update_code"
        const val UPDATE_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
        val mainHandler = Handler(Looper.getMainLooper())
        val backupInFlight = AtomicBoolean(false)
        val updateCheckInFlight = AtomicBoolean(false)
        var backupBusy by mutableStateOf(false)
        var activeInstance: MainActivity? = null

        val freePpsWorker by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "XApps-freepps-worker").apply { isDaemon = true }
            }
        }
        val freePpsRefreshInFlight = AtomicBoolean(false)
        var freePpsSnapshot by mutableStateOf(FreePpsController.Snapshot(FreePpsController.Status.LOADING))
        var freePpsBusy by mutableStateOf(false)
        var freePpsGeneration = 0L
        var freePpsLastCheckedAtMs = 0L
        var freePpsRootDenied = false

        internal fun shouldCheckUpdate(enabled: Boolean, lastCheckedAtMs: Long, nowMs: Long): Boolean {
            if (!enabled) return false
            if (lastCheckedAtMs <= 0L || lastCheckedAtMs > nowMs) return true
            return (nowMs - lastCheckedAtMs) >= UPDATE_CHECK_INTERVAL_MS
        }

        internal fun shouldExplainFreePps(isActive: Boolean, hidden: Boolean): Boolean =
            !isActive && !hidden

        internal fun shouldRefreshFreePps(
            busy: Boolean,
            rootDenied: Boolean,
            status: FreePpsController.Status,
            lastCheckedAtMs: Long,
            nowElapsedMs: Long,
        ): Boolean {
            if (busy || rootDenied) return false
            if (lastCheckedAtMs == 0L || status == FreePpsController.Status.LOADING) return true
            return (nowElapsedMs - lastCheckedAtMs) >= FREEPPS_REFRESH_COOLDOWN_MS
        }

        /**
         * Picks the summary string for a hub card. Phones always keep their full stock summaries;
         * tablets omit mentions of hardware they lack (NFC Wallet, cellular VoLTE, OLED AOD).
         */
        internal fun summaryResForPart(
            partKey: String,
            defaultSummaryRes: Int,
            isTablet: Boolean,
            hasAodHardware: Boolean,
            hasNfcHce: Boolean,
            hasTelephony: Boolean,
        ): Int {
            if (!isTablet) return defaultSummaryRes
            return when (partKey) {
                Parts.AOD -> if (!hasAodHardware) R.string.aod_summary_no_hw else defaultSummaryRes
                Parts.GOOGLE -> if (!hasNfcHce) R.string.google_summary_tablet_no_nfc else defaultSummaryRes
                Parts.SECURITY -> if (!hasTelephony) R.string.security_summary_tablet_no_telephony else defaultSummaryRes
                else -> defaultSummaryRes
            }
        }
    }

    private var service by mutableStateOf<XposedService?>(null)
    private var prefsError by mutableStateOf(false)
    private var switches by mutableStateOf(mapOf<String, Boolean>())
    private var oldInstalled by mutableStateOf(listOf<Part>())
    private var iconHidden by mutableStateOf(false)
    private var autoUpdateCheck by mutableStateOf(true)
    private var freePpsIntroHidden by mutableStateOf(false)
    private var availableUpdate by mutableStateOf<String?>(null)
    private var bindGeneration = 0L
    private val keyGenerations = mutableMapOf<String, Long>()
    private val localPrefs get() = getSharedPreferences("xapps_hub_switches", MODE_PRIVATE)
    private val installedVersionCode: Long by lazy {
        runCatching { packageManager.getPackageInfo(packageName, 0).longVersionCode }
            .getOrDefault(BuildConfig.VERSION_CODE.toLong())
    }

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "XApps-main-worker").apply { isDaemon = true }
    }

    // The alias class is under the code namespace.
    private val launcherAlias get() = ComponentName(this, "io.github.leekin2.xapps.Launcher")

    private val exportBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        val current = service
        if (current == null) {
            Toast.makeText(this, getString(R.string.not_connected), Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        if (!backupInFlight.compareAndSet(false, true)) return@registerForActivityResult
        backupBusy = true
        val appContext = applicationContext
        val resolver = appContext.contentResolver
        runOnWorker(
            onRejected = {
                backupInFlight.set(false)
                backupBusy = false
            }
        ) {
            val outcome = try {
                runCatching {
                    val (json, result) = ConfigBackup.exportJson(current)
                    openTruncatingOutputStream(resolver, uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("Cannot open output stream")
                    result
                }
            } finally {
                backupInFlight.set(false)
            }
            mainHandler.post {
                backupBusy = backupInFlight.get()
                outcome.onSuccess { result ->
                    Toast.makeText(appContext, appContext.getString(R.string.backup_exported, result.entries), Toast.LENGTH_LONG).show()
                }.onFailure { error ->
                    Log.w(TAG, "Backup export failed", error)
                    Toast.makeText(appContext, appContext.getString(R.string.backup_failed), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val importBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val current = service
        if (current == null) {
            Toast.makeText(this, getString(R.string.not_connected), Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        if (!backupInFlight.compareAndSet(false, true)) return@registerForActivityResult
        backupBusy = true
        val appContext = applicationContext
        val resolver = appContext.contentResolver
        runOnWorker(
            onRejected = {
                backupInFlight.set(false)
                backupBusy = false
            }
        ) {
            val outcome = try {
                runCatching {
                    val raw = resolver.openInputStream(uri)?.use { ConfigBackup.readBoundedUtf8(it) }
                        ?: error("Cannot open input stream")
                    val result = ConfigBackup.importJson(current, raw, appContext)
                    result to readSwitches(current)
                }
            } finally {
                backupInFlight.set(false)
            }
            mainHandler.post {
                backupBusy = backupInFlight.get()
                outcome.onSuccess { (result, loaded) ->
                    val target = activeInstance
                    if (target != null && !target.isDestroyed && target.service === current) {
                        target.applyRestoredSwitches(loaded)
                    }
                    val message = if (result.skippedUnsupportedCount > 0) {
                        appContext.getString(
                            R.string.backup_restored_with_skipped,
                            result.entries,
                            result.skippedUnsupportedCount,
                        )
                    } else {
                        appContext.getString(R.string.backup_restored, result.entries)
                    }
                    Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
                }.onFailure { error ->
                    Log.w(TAG, "Backup restore failed", error)
                    Toast.makeText(appContext, appContext.getString(R.string.backup_invalid), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val listener = object : XposedServiceHelper.OnServiceListener {
        override fun onServiceBind(value: XposedService) {
            runOnUiThread { if (!isDestroyed) bind(value) }
        }
        override fun onServiceDied(value: XposedService) {
            runOnUiThread {
                if (!isDestroyed && service === value) {
                    bindGeneration++
                    prefsError = false
                    service = null
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeInstance = this
        enableEdgeToEdge()
        switches = PARTS.associate {
            val def = Parts.defaultEnabled(it.key)
            it.key to runCatching { localPrefs.getBoolean(it.key, def) }.getOrDefault(def)
        }
        autoUpdateCheck = runCatching { localPrefs.getBoolean(PREF_AUTO_UPDATE_CHECK, true) }.getOrDefault(true)
        freePpsIntroHidden = runCatching { localPrefs.getBoolean(PREF_FREEPPS_INTRO_HIDDEN, false) }.getOrDefault(false)
        availableUpdate = readStoredAvailableUpdate()
        if (autoUpdateCheck) maybeCheckUpdateOnStart()
        // ServiceHub delivers the currently bound service immediately if already connected.
        ServiceHub.register(listener)
        setContent { Theme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        iconHidden = runCatching {
            packageManager.getComponentEnabledSetting(launcherAlias) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }.getOrDefault(false)
        // Re-checked on return from an uninstall.
        oldInstalled = PARTS.filter { part ->
            runCatching { packageManager.getPackageInfo(part.oldPackage, 0) }.isSuccess
        }
        maybeRefreshFreePpsStatus()
    }

    /** Hides or shows the home screen icon; the app still opens from LSPosed when hidden. */
    private fun changeIconHidden(hidden: Boolean) {
        runCatching {
            packageManager.setComponentEnabledSetting(launcherAlias,
                if (hidden) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP)
            iconHidden = hidden
        }.onFailure { Log.w(TAG, "Failed to update launcher icon visibility", it) }
    }

    private fun changeAutoUpdateCheck(enabled: Boolean) {
        autoUpdateCheck = enabled
        runCatching { localPrefs.edit().putBoolean(PREF_AUTO_UPDATE_CHECK, enabled).apply() }
        availableUpdate = if (enabled) readStoredAvailableUpdate() else null
        if (enabled) maybeCheckUpdateOnStart()
    }

    private fun readStoredAvailableUpdate(): String? {
        if (!autoUpdateCheck) return null
        val version = runCatching { localPrefs.getString(PREF_UPDATE_VERSION, null) }.getOrNull()?.trim().orEmpty()
        val code = runCatching { localPrefs.getLong(PREF_UPDATE_CODE, 0L) }.getOrDefault(0L)
        if (version.isEmpty()) return null
        val stored = UpdateChecker.Release(version, code, UpdateChecker.RELEASES)
        if (!UpdateChecker.isNewer(stored, BuildConfig.VERSION_NAME, installedVersionCode)) return null
        return UpdateChecker.displayVersion(version, code)
    }

    private fun maybeCheckUpdateOnStart() {
        val now = System.currentTimeMillis()
        val lastChecked = runCatching { localPrefs.getLong(PREF_UPDATE_CHECKED_AT, 0L) }.getOrDefault(0L)
        if (!shouldCheckUpdate(autoUpdateCheck, lastChecked, now)) return
        if (!updateCheckInFlight.compareAndSet(false, true)) return
        val appContext = applicationContext
        val installedCode = installedVersionCode
        // Dedicated daemon thread so a slow network request never blocks saving hub switches.
        val thread = Thread({
            try {
                val release = UpdateChecker.latest()
                val checkedAt = System.currentTimeMillis()
                runCatching {
                    appContext.getSharedPreferences("xapps_hub_switches", MODE_PRIVATE).edit()
                        .putLong(PREF_UPDATE_CHECKED_AT, checkedAt)
                        .putString(PREF_UPDATE_VERSION, release.version)
                        .putLong(PREF_UPDATE_CODE, release.versionCode)
                        .apply()
                }
                val label = if (UpdateChecker.isNewer(release, BuildConfig.VERSION_NAME, installedCode)) {
                    UpdateChecker.displayVersion(release.version, release.versionCode)
                } else {
                    null
                }
                mainHandler.post {
                    val target = activeInstance
                    if (target != null && !target.isDestroyed) {
                        target.availableUpdate = if (target.autoUpdateCheck) label else null
                    }
                }
            } catch (error: Throwable) {
                Log.w(TAG, "Start-up update check failed", error)
            } finally {
                updateCheckInFlight.set(false)
            }
        }, "XApps-update-check").apply { isDaemon = true }
        runCatching { thread.start() }.onFailure {
            updateCheckInFlight.set(false)
            Log.w(TAG, "Could not start update check thread", it)
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        ServiceHub.unregister(listener)
        worker.shutdown()
        super.onDestroy()
    }

    private fun applyRestoredSwitches(loaded: Map<String, Boolean>) {
        bindGeneration++
        for (part in PARTS) {
            keyGenerations[part.key] = (keyGenerations[part.key] ?: 0L) + 1L
        }
        switches = loaded
        cacheSwitches(loaded)
    }

    private fun cacheSwitches(values: Map<String, Boolean>) {
        try {
            localPrefs.edit().apply { values.forEach { (k, v) -> putBoolean(k, v) } }.apply()
        } catch (_: Throwable) {}
    }

    private fun bind(value: XposedService) {
        prefsError = false
        service = value
        val bGen = ++bindGeneration
        val keySnapshot = keyGenerations.toMap()
        runOnWorker {
            val loaded = readSwitchesOrNull(value)
            if (loaded != null) cacheSwitches(loaded)
            runOnUiThread {
                if (!isDestroyed && service === value && bindGeneration == bGen) {
                    if (loaded == null) {
                        Log.w(TAG, "Remote preferences unavailable after XposedService bind")
                        prefsError = true
                    } else {
                        prefsError = false
                        switches = loaded.mapValues { (k, v) ->
                            if (keyGenerations[k] == keySnapshot[k]) v else (switches[k] ?: v)
                        }
                    }
                }
            }
        }
    }

    private fun change(key: String, on: Boolean) {
        val current = service ?: return
        if (prefsError) {
            Toast.makeText(this, getString(R.string.not_connected), Toast.LENGTH_SHORT).show()
            return
        }
        val previous = switches[key] ?: Parts.defaultEnabled(key)
        val bGen = bindGeneration
        val kGen = (keyGenerations[key] ?: 0L) + 1L
        keyGenerations[key] = kGen
        switches = switches + (key to on)
        val appContext = applicationContext
        runOnWorker(
            onRejected = {
                if (!isDestroyed && service === current && bindGeneration == bGen && keyGenerations[key] == kGen) {
                    switches = switches + (key to previous)
                }
                Toast.makeText(appContext, appContext.getString(R.string.not_connected), Toast.LENGTH_SHORT).show()
            }
        ) {
            val prefs = runCatching { current.getRemotePreferences(Parts.GROUP) }.getOrNull()
            val saved = if (prefs != null) {
                runCatching { prefs.edit().putBoolean(key, on).commit() }.getOrDefault(false)
            } else {
                false
            }
            if (saved) {
                try { localPrefs.edit().putBoolean(key, on).apply() } catch (_: Throwable) {}
                // Root work goes to the root worker, so a waiting root prompt cannot hold up other switches.
                if (key == Parts.GOOGLE) {
                    runCatching { freePpsWorker.execute { ConfigBackup.applyGooglePart(appContext, current, on) } }
                }
            } else {
                runOnUiThread {
                    if (!isDestroyed && service === current && bindGeneration == bGen && keyGenerations[key] == kGen) {
                        switches = switches + (key to previous)
                        if (prefs == null) prefsError = true
                    }
                    Toast.makeText(appContext, appContext.getString(R.string.not_connected), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun readSwitchesOrNull(value: XposedService): Map<String, Boolean>? {
        val prefs = runCatching { value.getRemotePreferences(Parts.GROUP) }.getOrNull() ?: return null
        return PARTS.associate { part ->
            val def = Parts.defaultEnabled(part.key)
            val enabled = runCatching { prefs.getBoolean(part.key, def) }.getOrDefault(def)
            part.key to enabled
        }
    }

    private fun readSwitches(value: XposedService): Map<String, Boolean> =
        readSwitchesOrNull(value) ?: PARTS.associate { it.key to Parts.defaultEnabled(it.key) }

    private fun openTruncatingOutputStream(resolver: android.content.ContentResolver, uri: Uri): OutputStream? {
        for (mode in arrayOf("wt", "rwt", "w")) {
            val stream = runCatching { resolver.openOutputStream(uri, mode) }.getOrNull()
            if (stream != null) return stream
        }
        return null
    }

    private fun uninstallOldPackage(pkg: String) {
        val intent = Intent(Intent.ACTION_DELETE, Uri.fromParts("package", pkg, null))
        runCatching { startActivity(intent) }
            .onFailure { Log.w(TAG, "Could not launch uninstaller for $pkg", it) }
    }

    private fun launchExport() {
        runCatching { exportBackup.launch(ConfigBackup.defaultFileName()) }
            .onFailure {
                Log.w(TAG, "Could not launch document creator", it)
                Toast.makeText(this, getString(R.string.backup_failed), Toast.LENGTH_LONG).show()
            }
    }

    private fun launchImport() {
        runCatching { importBackup.launch(arrayOf("application/json", "*/*")) }
            .onFailure {
                Log.w(TAG, "Could not launch document picker", it)
                Toast.makeText(this, getString(R.string.backup_invalid), Toast.LENGTH_LONG).show()
            }
    }

    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure {
                Log.w(TAG, "Could not open url: $url", it)
                Toast.makeText(this, getString(R.string.link_open_failed, url), Toast.LENGTH_LONG).show()
            }
    }

    private fun runOnWorker(onRejected: (() -> Unit)? = null, task: () -> Unit) {
        try {
            worker.execute(task)
        } catch (rejected: Throwable) {
            Log.w(TAG, "Background task rejected", rejected)
            onRejected?.invoke()
        }
    }

    private fun runOnFreePpsWorker(onRejected: (() -> Unit)? = null, task: () -> Unit) {
        try {
            freePpsWorker.execute(task)
        } catch (rejected: Throwable) {
            Log.w(TAG, "FreePPS task rejected", rejected)
            onRejected?.invoke()
        }
    }

    private fun maybeRefreshFreePpsStatus() {
        val now = SystemClock.elapsedRealtime()
        if (!shouldRefreshFreePps(
                busy = freePpsBusy,
                rootDenied = freePpsRootDenied,
                status = freePpsSnapshot.status,
                lastCheckedAtMs = freePpsLastCheckedAtMs,
                nowElapsedMs = now,
            )
        ) {
            return
        }
        if (!freePpsRefreshInFlight.compareAndSet(false, true)) return
        val gen = ++freePpsGeneration
        runOnFreePpsWorker(
            onRejected = { freePpsRefreshInFlight.set(false) }
        ) {
            val loaded = try {
                FreePpsController.readStatus()
            } finally {
                freePpsRefreshInFlight.set(false)
            }
            val checkedAt = if (loaded.stateKnown) SystemClock.elapsedRealtime() else 0L
            mainHandler.post {
                if (gen == freePpsGeneration && !freePpsBusy) {
                    freePpsSnapshot = loaded
                    freePpsLastCheckedAtMs = checkedAt
                    freePpsRootDenied = loaded.status == FreePpsController.Status.NO_ROOT
                }
            }
        }
    }

    private fun hideFreePpsIntro() {
        freePpsIntroHidden = true
        runCatching { localPrefs.edit().putBoolean(PREF_FREEPPS_INTRO_HIDDEN, true).apply() }
    }

    private fun handleFreePpsClick(onShowIntro: () -> Unit) {
        if (freePpsBusy || freePpsSnapshot.status == FreePpsController.Status.LOADING) return
        if (freePpsSnapshot.status == FreePpsController.Status.UNSUPPORTED) {
            Toast.makeText(this, getString(R.string.freepps_toast_unsupported), Toast.LENGTH_SHORT).show()
            return
        }
        if (shouldExplainFreePps(isActive = freePpsSnapshot.isActive, hidden = freePpsIntroHidden)) {
            onShowIntro()
        } else {
            setFreePps(!freePpsSnapshot.isActive)
        }
    }

    private fun setFreePps(enable: Boolean) {
        if (freePpsBusy || freePpsSnapshot.status == FreePpsController.Status.LOADING) return
        if (freePpsSnapshot.status == FreePpsController.Status.UNSUPPORTED) {
            Toast.makeText(this, getString(R.string.freepps_toast_unsupported), Toast.LENGTH_SHORT).show()
            return
        }
        // Guard against a background refresh flipping the status to ACTIVE while the intro dialog was open.
        if (enable && freePpsSnapshot.isActive) return
        val gen = ++freePpsGeneration
        freePpsBusy = true
        val appContext = applicationContext
        runOnFreePpsWorker(
            onRejected = {
                mainHandler.post {
                    if (gen == freePpsGeneration) {
                        freePpsBusy = false
                    }
                    Toast.makeText(appContext, appContext.getString(R.string.freepps_toast_failed), Toast.LENGTH_SHORT).show()
                }
            }
        ) {
            val result = FreePpsController.setEnabled(enable)
            val shown = FreePpsController.resolveAfterToggle(result, FreePpsController::readStatus)
            // An unreadable state must be re-checked on the next resume instead of being cached.
            val checkedAt = if (shown.stateKnown) SystemClock.elapsedRealtime() else 0L
            mainHandler.post {
                if (gen == freePpsGeneration) {
                    freePpsBusy = false
                    freePpsSnapshot = shown
                    freePpsLastCheckedAtMs = checkedAt
                    freePpsRootDenied = shown.status == FreePpsController.Status.NO_ROOT
                }
                val toastRes = when (result.status) {
                    FreePpsController.Status.ACTIVE -> when {
                        result.tookOverStandalone -> R.string.freepps_toast_standalone_disabled
                        result.replugHint -> R.string.freepps_toast_enabled_replug
                        result.pdUnverified -> {
                            Log.w(TAG, "FreePPS active but pd node reads 0 (node=${result.node})")
                            R.string.freepps_toast_enabled_replug
                        }
                        else -> R.string.freepps_toast_enabled
                    }
                    FreePpsController.Status.INACTIVE -> R.string.freepps_toast_disabled
                    FreePpsController.Status.UNSUPPORTED -> R.string.freepps_toast_unsupported
                    FreePpsController.Status.NO_ROOT -> R.string.freepps_toast_no_root
                    FreePpsController.Status.MODULE_MISSING -> R.string.freepps_toast_module_missing
                    else -> R.string.freepps_toast_failed
                }
                Toast.makeText(appContext, appContext.getString(toastRes), Toast.LENGTH_LONG).show()
            }
        }
    }

    @Composable
    private fun Screen() {
        val connected = service != null && !prefsError
        val context = LocalContext.current
        val isTablet = remember { DeviceCapabilities.isTablet() }
        val hasAodHardware = remember { DeviceCapabilities.hasAodHardware() }
        val hasNfcHce = remember { DeviceCapabilities.hasNfcHce(context) }
        val hasTelephony = remember { DeviceCapabilities.hasTelephony(context) }
        val screenWidthDp = LocalConfiguration.current.screenWidthDp
        val isWide = screenWidthDp >= 600
        val isTwoColumn = screenWidthDp >= 720
        val contentModifier = if (isWide) {
            Modifier
                .widthIn(max = if (isTwoColumn) 840.dp else 720.dp)
                .fillMaxWidth()
        } else {
            Modifier.fillMaxWidth()
        }
        var showFreePpsIntro by rememberSaveable { mutableStateOf(false) }
        var freePpsIntroDontShowAgain by rememberSaveable { mutableStateOf(false) }
        Scaffold(
            topBar = {
                HubTopBar(
                    snapshot = freePpsSnapshot,
                    busy = freePpsBusy,
                    isWide = isWide,
                    isTwoColumn = isTwoColumn,
                    onToggleFreePps = {
                        handleFreePpsClick {
                            if (!showFreePpsIntro) {
                                freePpsIntroDontShowAgain = false
                                showFreePpsIntro = true
                            }
                        }
                    },
                )
            }
        ) { padding ->
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .overScrollVertical(),
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 32.dp),
                overscrollEffect = null
            ) {
                item { Status(connected, PARTS.count { switches[it.key] ?: Parts.defaultEnabled(it.key) }, contentModifier) }
                val updateLabel = availableUpdate
                if (autoUpdateCheck && updateLabel != null) item(key = "update") {
                    Card(contentModifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                        ArrowPreference(
                            title = stringResource(R.string.update_available_title, updateLabel),
                            summary = stringResource(R.string.update_available_summary),
                            startAction = { Tile(Icons.Rounded.SystemUpdate, Color(0xFF1E88E5)) },
                            onClick = { openUrl(UpdateChecker.RELEASES) },
                        )
                    }
                }
                if (oldInstalled.isNotEmpty()) item {
                    Column(contentModifier) {
                        SmallTitle(stringResource(R.string.group_old), Modifier.padding(top = 6.dp))
                        Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp)) {
                            oldInstalled.forEachIndexed { index, part ->
                                if (index > 0) HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
                                ArrowPreference(title = stringResource(part.title), summary = stringResource(R.string.old_summary),
                                    startAction = { Tile(Icons.Rounded.Delete, Color(0xFFE53935)) },
                                    onClick = { uninstallOldPackage(part.oldPackage) })
                            }
                        }
                    }
                }
                item {
                    Box(contentModifier) {
                        SmallTitle(stringResource(R.string.group_parts), Modifier.padding(top = 6.dp))
                    }
                }
                if (isTwoColumn) {
                    val rows = PARTS.chunked(2)
                    rows.forEachIndexed { rowIndex, rowParts ->
                        item(key = "parts_row_$rowIndex") {
                            Row(
                                contentModifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                rowParts.forEach { part ->
                                    PartCard(
                                        part, connected, isTablet, hasAodHardware, hasNfcHce, hasTelephony,
                                        Modifier.weight(1f),
                                    )
                                }
                                if (rowParts.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                } else {
                    PARTS.forEach { part ->
                        item(key = part.key) {
                            PartCard(
                                part, connected, isTablet, hasAodHardware, hasNfcHce, hasTelephony,
                                contentModifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
                item(key = "backup") {
                    Column(contentModifier) {
                        SmallTitle(stringResource(R.string.group_backup), Modifier.padding(top = 6.dp))
                        Card(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                            ArrowPreference(title = stringResource(R.string.backup_export),
                                summary = stringResource(R.string.backup_export_summary),
                                startAction = { Tile(Icons.Rounded.Backup, Color(0xFF00897B)) },
                                enabled = connected && !backupBusy,
                                onClick = ::launchExport)
                            HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
                            ArrowPreference(title = stringResource(R.string.backup_import),
                                summary = stringResource(R.string.backup_import_summary),
                                startAction = { Tile(Icons.Rounded.Restore, Color(0xFF3949AB)) },
                                enabled = connected && !backupBusy,
                                onClick = ::launchImport)
                        }
                    }
                }
                item(key = "icon") {
                    Card(contentModifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                        SwitchPreference(checked = iconHidden, onCheckedChange = ::changeIconHidden,
                            title = stringResource(R.string.xapps_hide_icon), summary = stringResource(R.string.xapps_hide_icon_summary),
                            startAction = { Tile(Icons.Rounded.VisibilityOff, null) })
                        HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
                        SwitchPreference(checked = autoUpdateCheck, onCheckedChange = ::changeAutoUpdateCheck,
                            title = stringResource(R.string.auto_update_check), summary = stringResource(R.string.auto_update_check_summary),
                            startAction = { Tile(Icons.Rounded.Update, null) })
                    }
                }
                item(key = "links") {
                    CommunityPanel(
                        contentModifier,
                        onOpenUrl = ::openUrl,
                        onCopyAddress = ::copyDonateAddress,
                    )
                }
                item {
                    Text(stringResource(R.string.xapps_restart_hint) + "\n" + stringResource(R.string.xapps_version, BuildConfig.VERSION_NAME),
                        contentModifier.padding(horizontal = 24.dp, vertical = 12.dp),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = 12.sp)
                }
            }
        }
        FreePpsIntroDialog(
            show = showFreePpsIntro,
            dontShowAgain = freePpsIntroDontShowAgain,
            onDontShowAgainChange = { freePpsIntroDontShowAgain = it },
            onDismiss = { showFreePpsIntro = false },
            onConfirm = {
                if (!showFreePpsIntro) return@FreePpsIntroDialog
                showFreePpsIntro = false
                if (freePpsIntroDontShowAgain) hideFreePpsIntro()
                setFreePps(true)
            },
        )
    }

    @Composable
    private fun FreePpsIntroDialog(
        show: Boolean,
        dontShowAgain: Boolean,
        onDontShowAgainChange: (Boolean) -> Unit,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ) {
        val scrollState = rememberScrollState()
        LaunchedEffect(show) {
            if (show) scrollState.scrollTo(0)
        }
        WindowDialog(
            show = show,
            title = stringResource(R.string.freepps_intro_title),
            onDismissRequest = onDismiss,
        ) {
            Column {
                Text(
                    text = stringResource(R.string.freepps_intro_message),
                    modifier = Modifier
                        .fillMaxWidth()
                        // Takes only the height left over, so the buttons stay visible on short screens.
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .toggleable(
                            value = dontShowAgain,
                            role = Role.Checkbox,
                            onValueChange = onDontShowAgainChange,
                        )
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                ) {
                    Checkbox(
                        state = ToggleableState(dontShowAgain),
                        onClick = null,
                    )
                    Text(
                        text = stringResource(R.string.freepps_intro_hide),
                        color = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(16.dp))
                Row {
                    TextButton(
                        text = stringResource(R.string.freepps_intro_no),
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.size(16.dp))
                    TextButton(
                        text = stringResource(R.string.freepps_intro_yes),
                        onClick = onConfirm,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
            }
        }
    }

    private fun copyDonateAddress() {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        if (clipboard == null) {
            Log.w(TAG, "Clipboard service unavailable")
            return
        }
        runCatching {
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("USDT (ERC20)", CommunityLinks.DONATE_USDT_ERC20))
        }.onSuccess {
            Toast.makeText(this, getString(R.string.link_coffee_copied), Toast.LENGTH_SHORT).show()
        }.onFailure {
            Log.w(TAG, "Could not copy donate address", it)
        }
    }

    @Composable
    private fun PartCard(
        part: Part,
        connected: Boolean,
        isTablet: Boolean,
        hasAodHardware: Boolean,
        hasNfcHce: Boolean,
        hasTelephony: Boolean,
        modifier: Modifier,
    ) {
        Card(modifier) {
            val on = switches[part.key] ?: Parts.defaultEnabled(part.key)
            val summaryRes = summaryResForPart(part.key, part.summary, isTablet, hasAodHardware, hasNfcHce, hasTelephony)
            SwitchPreference(
                checked = on,
                onCheckedChange = { change(part.key, it) },
                title = stringResource(part.title),
                summary = stringResource(summaryRes),
                startAction = { Tile(part.icon, part.color) },
                enabled = connected,
            )
            HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
            ArrowPreference(
                title = stringResource(R.string.open_settings),
                startAction = { Tile(Icons.Rounded.Tune, null) },
                enabled = on,
                onClick = {
                    runCatching { startActivity(Intent(this@MainActivity, part.settings)) }
                        .onFailure { Log.w(TAG, "Failed opening settings for ${part.key}", it) }
                },
            )
        }
    }

    @Composable
    private fun Status(connected: Boolean, activeParts: Int, modifier: Modifier = Modifier) {
        val colors = MiuixTheme.colorScheme
        val dark = colors.surface.luminance() < 0.5f
        val accent = if (connected) {
            if (dark) Color(0xFF4ADE80) else Color(0xFF1B8A3C)
        } else {
            if (dark) Color(0xFFFF6B6B) else Color(0xFFD32F2F)
        }
        Card(modifier.padding(horizontal = 12.dp).padding(top = 12.dp, bottom = 8.dp)) {
            Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(56.dp).squircleBackground(accent.copy(alpha = 0.16f), 18.dp),
                    contentAlignment = Alignment.Center) {
                    Icon(if (connected) Icons.Rounded.CheckCircle else Icons.Rounded.HighlightOff, null, Modifier.size(30.dp), tint = accent)
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(if (connected) R.string.connected else R.string.not_connected),
                        fontWeight = FontWeight.SemiBold, fontSize = 19.sp, color = accent)
                    Text(stringResource(if (connected) R.string.connected_summary else R.string.not_connected_summary),
                        color = colors.onSurfaceVariantSummary, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
                    Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusChip("$activeParts / ${PARTS.size}", accent)
                        StatusChip(stringResource(R.string.xapps_version, BuildConfig.VERSION_NAME), colors.onSurfaceVariantSummary)
                    }
                }
            }
        }
    }

    @Composable
    private fun HubTopBar(
        snapshot: FreePpsController.Snapshot,
        busy: Boolean,
        isWide: Boolean,
        isTwoColumn: Boolean,
        onToggleFreePps: () -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val textStyles = MiuixTheme.textStyles
        val rowModifier = if (isWide) {
            Modifier
                .widthIn(max = if (isTwoColumn) 840.dp else 720.dp)
                .fillMaxWidth()
        } else {
            Modifier.fillMaxWidth()
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surface)
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = rowModifier.padding(start = 24.dp, end = 16.dp, top = 16.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = textStyles.title1,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.xapps_subtitle),
                        style = textStyles.subtitle,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                FreePpsTopAction(
                    snapshot = snapshot,
                    busy = busy,
                    onClick = onToggleFreePps,
                )
            }
        }
    }

    @Composable
    private fun FreePpsTopAction(
        snapshot: FreePpsController.Snapshot,
        busy: Boolean,
        onClick: () -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        val dark = colors.surface.luminance() < 0.5f
        val loading = snapshot.status == FreePpsController.Status.LOADING
        val active = snapshot.isActive
        val unsupported = snapshot.status == FreePpsController.Status.UNSUPPORTED
        val canToggle = !busy && !loading
        val accent = when {
            active && snapshot.pdUnverified -> if (dark) Color(0xFFFBBF24) else Color(0xFFB45309)
            active -> if (dark) Color(0xFF4ADE80) else Color(0xFF1B8A3C)
            else -> colors.onSurfaceVariantSummary
        }
        val bgAlpha = if (active) 0.16f else 0.11f
        val borderAlpha = if (active) 0.36f else 0.22f
        val contentAlpha = when {
            loading || busy || unsupported -> 0.55f
            else -> 1f
        }
        val label = stringResource(R.string.freepps_label)
        val pillText = if (!snapshot.stateKnown) {
            label
        } else {
            val stateText = stringResource(if (active) R.string.freepps_state_on else R.string.freepps_state_off)
            stringResource(R.string.freepps_pill_format, label, stateText)
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .widthIn(max = 180.dp)
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(CircleShape)
                .toggleable(
                    value = active,
                    enabled = canToggle,
                    role = Role.Switch,
                    onValueChange = { onClick() },
                ),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier
                    .defaultMinSize(minHeight = 34.dp)
                    .alpha(contentAlpha)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = bgAlpha))
                    .border(1.dp, accent.copy(alpha = borderAlpha), CircleShape)
                    .padding(horizontal = 11.dp, vertical = 6.dp),
            ) {
                if (loading || busy) {
                    InfiniteProgressIndicator(
                        color = accent,
                        size = 14.dp,
                        strokeWidth = 1.6.dp,
                        orbitingDotSize = 2.5.dp,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Bolt,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = accent,
                    )
                }
                Text(
                    text = pillText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    @Composable
    private fun StatusChip(text: String, color: Color) {
        Text(
            text,
            fontSize = 12.sp,
            color = color,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(CircleShape)
                .background(color.copy(alpha = 0.12f))
                .padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }

    @Composable
    private fun Theme(content: @Composable () -> Unit) {
        val dark = isSystemInDarkTheme()
        val context = LocalContext.current
        LaunchedEffect(dark) {
            val activity = context as? Activity ?: return@LaunchedEffect
            WindowInsetsControllerCompat(activity.window, activity.window.decorView).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        val controller = remember(dark) { ThemeController(if (dark) ColorSchemeMode.MonetDark else ColorSchemeMode.MonetLight) }
        MiuixTheme(controller = controller, content = content)
    }
}

/** Coloured squircle tile with a white icon, or a plain icon when [color] is null. */
@Composable
internal fun Tile(icon: ImageVector, color: Color?) {
    if (color == null) {
        Box(Modifier.padding(end = 14.dp).size(38.dp), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        return
    }
    Box(Modifier.padding(end = 14.dp).size(38.dp).squircleBackground(color, 12.dp),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(22.dp), tint = Color.White)
    }
}
