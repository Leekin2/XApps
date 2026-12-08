package io.github.leekin2.xsecurity

import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.leekin2.xsecurity.ui.Actions
import io.github.leekin2.xsecurity.ui.AppLanguage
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

    private companion object {
        /** Set once the install's defaults have been frozen; keeps updates from resetting choices. */
        const val MATERIALIZED = "defaults_materialized"
        const val ROOT_TIMEOUT_SECONDS = 15L
    }
    private var preferences: SharedPreferences? = null
    private var state by mutableStateOf(UiState())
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
            if (service == null) {
                preferences = null
                if (state.connected != null) state = state.copy(connected = false)
            } else bind(service)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // First run follows the system language; afterwards the user's choice wins.
        val language = ui.getString("language", null)?.let(AppLanguage::of) ?: AppLanguage.forSystem(Locale.getDefault().language)
        state = state.copy(
            aodOnly = aodOnly,
            values = Features.ALL.associateWith { Features.read(local, it) },
            language = language,
            nativeLauncher = runCatching {
                val info = packageManager.getApplicationInfo("com.miui.home", 0)
                info.flags and android.content.pm.ApplicationInfo.FLAG_HAS_CODE == 0
            }.getOrDefault(false),
            look = Look(ui.getBoolean("hyper", true), ui.getInt("theme", 0).coerceIn(0, 2), ui.getBoolean("monet", false), ui.getBoolean("blur", false)),
            iconHidden = iconHidden(),
            clipboardApps = local.getStringSet(Features.CLIPBOARD_APPS, emptySet())?.size ?: 0,
            ints = io.github.leekin2.xsecurity.ui.CHOICES.values.associate { it.key to local.getInt(it.key, it.default) }
        )
        val actions = Actions(::change, ::restartApps, ::changeLanguage, ::changeLook,
            { state = state.copy(settingsOpen = it) }, ::openLsposed, ::setIconHidden, ::pickClipboardApps, ::openExtendUnlock, ::pickChoice, onOpenKits = ::openKits)
        setContent {
            XTheme(state.look) {
                if (state.look.hyper) MiuixScreen(state, actions) else MaterialScreen(state, actions)
            }
        }
        XSecurityApp.watch(serviceWatcher)
        // LSPosed hands its service right after the process starts; give a slow boot a few seconds.
        window.decorView.postDelayed(connectTimeout, 6000)
    }

    override fun onDestroy() {
        window.decorView.removeCallbacks(connectTimeout)
        XSecurityApp.unwatch(serviceWatcher)
        worker.shutdown()
        super.onDestroy()
    }

    private fun bind(service: XposedService) {
        val remote = runCatching { service.getRemotePreferences(Features.GROUP) }
            .onFailure { android.util.Log.e(Hooks.TAG, "LSPosed settings unavailable", it) }.getOrNull()
        preferences = remote
        // The service itself proves the module is enabled; settings may still be unavailable.
        state = state.copy(connected = true)
        if (remote != null) {
            materializeDefaults(remote)
            // Retired features are removed from both UI and hooks, including stored choices.
            val retired = arrayOf("powerkeeper_no_kill", "autostart_keep_grants", "system_reduce_cleaning",
                "developer_signature_test", "developer_downgrade_test", "developer_test_packages", "developer_certificate_sha256",
                "ims_icon_support", "ims_restart_pending", "gallery_google_backup", "find_device")
            remote.edit().apply { retired.forEach { remove(it) } }.apply()
            val values = Features.ALL.associateWith { Features.read(remote, it) }
            val clipApps = runCatching { remote.getStringSet(Features.CLIPBOARD_APPS, null) }.getOrNull() ?: emptySet()
            val ints = io.github.leekin2.xsecurity.ui.CHOICES.values.associate { choice ->
                choice.key to runCatching { remote.getInt(choice.key, choice.default) }.getOrDefault(choice.default)
            }
            local.edit().apply {
                retired.forEach { remove(it) }
                values.forEach { (k, v) -> putBoolean(k, v) }
                putStringSet(Features.CLIPBOARD_APPS, clipApps.toSet())
                ints.forEach { (k, v) -> putInt(k, v) }
            }.apply()
            state = state.copy(values = values, clipboardApps = clipApps.size, ints = ints)
        }
        requestMissingScope(service)
    }

    /**
     * One time per install, freeze the effective settings so later default changes never reset
     * them. A new install starts with everything off; an install that has run before keeps its
     * pre-1.4 defaults (and any switch it already stored). Runs before settings are read, so the
     * stored values win from here on. Keys the user has already set are left untouched.
     */
    private fun materializeDefaults(remote: SharedPreferences) {
        if (!remote.getBoolean(MATERIALIZED, false)) {
            val hadRun = Features.ALL.any { remote.contains(it) || local.contains(it) } || ui.all.isNotEmpty()
            val editor = remote.edit()
            for (key in Features.ALL) {
                if (key != Features.APP_INFO_BUTTONS && !Features.defaultValue(key) && !Features.isVideoOption(key) && !remote.contains(key)) {
                    editor.putBoolean(key, if (hadRun) Features.legacyDefault(key) else false)
                }
            }
            editor.putBoolean(MATERIALIZED, true).apply()
        }
        // Inherit the effective master after freezing old defaults, while retaining explicit choices.
        if (!remote.contains(Features.APP_INFO_BUTTONS)) {
            remote.edit().putBoolean(Features.APP_INFO_BUTTONS, remote.getBoolean(Features.APP_INFO, false)).apply()
        }
    }

    /**
     * Keep the fixed module targets selected. In XApps the scope is shared with XGoogle and XNotify,
     * so nothing outside this list is removed (the separate XSecurity removed unrelated entries).
     */
    private fun requestMissingScope(service: XposedService) {
        runCatching {
            val scope = service.scope.toSet()
            val supported = setOf("system", "com.miui.securitycenter", "com.miui.powerkeeper",
                "com.android.updater", "com.xiaomi.joyose", "com.android.thememanager", "com.miui.guardprovider", "com.xiaomi.finddevice", "com.android.settings", "com.android.systemui", "com.android.phone", "com.android.mms", "com.miui.aod")
            // The privacy targets are asked for only while their own switch is on.
            val privacy = mapOf(Features.PRIVACY_OPERATOR to "com.mobiletools.systemhelper",
                Features.PRIVACY_TELECOM to "com.xiaomi.registration", Features.PRIVACY_MISIGHT to "com.miui.misightservice",
                Features.PRIVACY_AD_USAGE to "com.miui.systemAdSolution")
                .filter { state.values[it.key] == true }.values
            val gameCenter = if (state.values[Features.GAME_CENTER_ADS_OFF] == true) listOf("com.miui.securityadd") else emptyList()
            val keyboard = if (state.values[Features.ENHANCED_KEYBOARD] == true) listOf("com.google.android.inputmethod.latin") else emptyList()
            val screenshot = if (state.values[Features.SCREENSHOT_MAX_QUALITY] == true || state.values[Features.SCREENSHOT_NO_CROP_LIMIT] == true)
                listOf("com.miui.screenshot") else emptyList()
            val flagship = if (state.values[Features.GALLERY_EDITOR_UNLOCK] == true) FlagshipAppHooks.PACKAGES else emptySet()
            val missing = (supported + privacy + gameCenter + keyboard + screenshot + flagship).filter { it !in scope }
                .filter { it == "system" || runCatching { packageManager.getPackageInfo(it, 0) }.isSuccess }
            if (missing.isEmpty()) return
            val version = packageManager.getPackageInfo(packageName, 0).longVersionCode
            val asked = getSharedPreferences("xsecurity_scope", MODE_PRIVATE)
            val requestKey = "asked:" + missing.sorted().joinToString("|")
            if (asked.getLong(requestKey, 0) == version) return
            service.requestScope(missing, object : XposedService.OnScopeEventListener {})
            asked.edit().putLong(requestKey, version).apply()
        }.onFailure { android.util.Log.e(Hooks.TAG, "Scope request failed", it) }
    }

    private fun change(key: String, value: Boolean) {
        if (value && !io.github.leekin2.xsecurity.ui.featureAvailable(state, key)) {
            Toast.makeText(this, io.github.leekin2.xsecurity.ui.nativeLauncherHint(state.language), Toast.LENGTH_LONG).show()
            return
        }
        val remote = preferences
        if (remote == null) {
            Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show()
            return
        }
        remote.edit().putBoolean(key, value).apply()
        local.edit().putBoolean(key, value).apply()
        state = state.copy(values = state.values + (key to value))
        if (key in Features.CORE_PATCH || key in arrayOf(Features.FLAG_SECURE, Features.POWER_SAVE_REFRESH, Features.POWER_SAVE_BRIGHTNESS)) {
            Toast.makeText(this, io.github.leekin2.xsecurity.ui.frameworkRestartHint(state.language), Toast.LENGTH_LONG).show()
        }
        if (value) XSecurityApp.current()?.let(::requestMissingScope)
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
        val pickTitle = texts.features[io.github.leekin2.xsecurity.ui.PICK_CLIPBOARD]?.title
        worker.execute {
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(launcher, 0)
                .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .filter { it.first != selfPkg }
                .distinctBy { it.first }
                .sortedBy { it.second.lowercase(Locale.ROOT) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val currentRemote = preferences ?: return@runOnUiThread
                val chosen = (currentRemote.getStringSet(Features.CLIPBOARD_APPS, null) ?: emptySet()).toMutableSet()
                val labels = apps.map { "${it.second}\n${it.first}" }.toTypedArray()
                val checked = BooleanArray(apps.size) { apps[it].first in chosen }
                android.app.AlertDialog.Builder(this)
                    .setTitle(pickTitle)
                    .setMultiChoiceItems(labels, checked) { _, index, on ->
                        if (on) chosen.add(apps[index].first) else chosen.remove(apps[index].first)
                    }
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        currentRemote.edit().putStringSet(Features.CLIPBOARD_APPS, chosen.toSet()).apply()
                        local.edit().putStringSet(Features.CLIPBOARD_APPS, chosen.toSet()).apply()
                        state = state.copy(clipboardApps = chosen.size)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    /** Value picker for a switch that takes one; saved where the hooks read it. */
    private fun pickChoice(switchKey: String) {
        val choice = io.github.leekin2.xsecurity.ui.CHOICES[switchKey] ?: return
        val remote = preferences ?: return Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show()
        val shown = state.ints[choice.key] ?: choice.default
        val pick = texts.features[choice.pick]
        android.app.AlertDialog.Builder(this)
            .setTitle(pick?.title)
            .setSingleChoiceItems(choice.values.map { choice.format(it, state.language) }.toTypedArray(), choice.values.indexOf(shown)) { dialog, index ->
                val value = choice.values[index]
                remote.edit().putInt(choice.key, value).apply()
                local.edit().putInt(choice.key, value).apply()
                state = state.copy(ints = state.ints + (choice.key to value))
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
        val hint = when (state.language) {
            AppLanguage.TR -> "LSPosed yöneticisini bildirimden veya *#*#5776733#*#* ile açın"
            AppLanguage.RU -> "Откройте LSPosed через уведомление или *#*#5776733#*#*"
            AppLanguage.ES -> "Abre LSPosed desde la notificación o con *#*#5776733#*#*"
            AppLanguage.ZH -> "请从通知栏或拨号 *#*#5776733#*#* 打开 LSPosed"
            AppLanguage.EN -> "Open LSPosed from its notification or dial *#*#5776733#*#*"
        }
        val fallbackMsg = if (state.connected == true) hint else texts.notConnected
        if (worker.isShutdown) {
            Toast.makeText(this, fallbackMsg, Toast.LENGTH_LONG).show()
            return
        }
        val app = applicationContext
        worker.execute {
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

    private fun iconHidden() = packageManager.getComponentEnabledSetting(launcherAlias) ==
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    /** Hides or shows the home screen icon; the app still opens from LSPosed when hidden. */
    private fun setIconHidden(hidden: Boolean) {
        runCatching {
            packageManager.setComponentEnabledSetting(launcherAlias,
                if (hidden) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP)
            state = state.copy(iconHidden = hidden)
        }.onFailure { Toast.makeText(this, texts.notConnected, Toast.LENGTH_SHORT).show() }
    }

    /** Google's own page; Play services does not let other apps open it, so this needs root. */
    private fun openKits() {
        startActivity(android.content.Intent(this, io.github.leekin2.xsecurity.KitsActivity::class.java))
    }

    private fun runRoot(cmd: String): Pair<Int, String> {
        val process = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread({
            runCatching {
                process.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(1024)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        if (out.length < 4096) out.append(buf, 0, n)
                    }
                }
            }
        }, "XSecurity-su-read").apply { isDaemon = true; start() }
        val finished = process.waitFor(ROOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            reader.join(500)
            return -1 to out.toString()
        }
        reader.join(1000)
        return process.exitValue() to out.toString()
    }

    private fun openExtendUnlock() {
        if (worker.isShutdown) return
        val app = applicationContext
        val failMsg = texts.features[io.github.leekin2.xsecurity.ui.EXTEND_UNLOCK_FAILED]?.title ?: texts.restartFailed
        worker.execute {
            val ok = runCatching {
                runRoot("am start -n com.google.android.gms/.trustagent.TrustAgentSearchEntryPointActivity").first == 0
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
        worker.execute {
            // Root is proven by "id -u" printing 0; a process that is already gone is not a failure.
            // Processes are found by exact name: "pkill -f" would also match (and kill) this shell.
            val cmd = if (aodOnly) {
                "id -u; for p in \$(pidof com.miui.aod com.miui.aod:keyguardeditor com.android.systemui); do kill \$p; done; true"
            } else {
                val names = "com.miui.securitycenter com.miui.securitycenter.remote com.miui.securitycenter.power " +
                    "com.miui.securitycenter:ui com.miui.securitycenter.bootaware com.miui.powerkeeper com.xiaomi.joyose com.android.updater com.android.thememanager com.miui.guardprovider com.xiaomi.finddevice com.android.settings com.android.mms com.miui.home com.miui.aod com.miui.screenshot"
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
