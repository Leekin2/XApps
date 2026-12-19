// HyperOS-style components from compose-miuix-ui/miuix (Apache-2.0).
@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package io.github.leekin2.xnotify

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.HighlightOff
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Quickreply
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.IconButton as MaterialIconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold as MaterialScaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch as MaterialSwitch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text as MaterialText
import androidx.compose.material3.TextButton as MaterialTextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsControllerCompat
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xapps.common.RootShell
import io.github.leekin2.xapps.common.ServiceHub
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.window.WindowDialog
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class UiLook(val hyper: Boolean = true, val theme: Int = 0, val monet: Boolean = false)

internal data class SharedUiPrefs(val look: UiLook, val language: String)

/**
 * Settings screen for XNotify, stored in LSPosed's remote preferences so System UI and
 * Interconnectivity can read them without extra permissions. Follows XApps' shared look
 * (Miuix/Material, theme mode, Monet) and language preferences.
 */
class SettingsActivity : ComponentActivity() {
    companion object {
        const val GROUP = "settings"
        /** Phone -> tablet notifications (Interconnectivity, tablet pop-ups). */
        const val FORWARD = "forward"
        /** Xiaomi reply box and buttons for every notification (System UI). */
        const val REPLY = "reply"
        /** Music island: live spectrum bars in place of HyperOS' canned wave (System UI). */
        const val MUSIC_SPECTRUM = "music_spectrum"
        /** Charging island: live battery wattage for 10s instead of rated max (System UI). */
        const val CHARGE_ISLAND = "charge_island"
        /** "Clear all" erodes every notification card into drifting white dust (System UI). */
        const val CLEAR_PARTICLES = "clear_particles"
        /** Shade's clear-all pill turned into a circle (System UI). */
        const val ROUND_CLEAR = "round_clear"
        /** Replace the carrier name shown on the lock screen and shade (System UI). */
        const val CUSTOM_CARRIER = "custom_carrier"
        const val CARRIER_TEXT = "carrier_text"

        internal const val RESTART_SYSTEMUI_CMD =
            "id -u; pid=\$(pidof com.android.systemui); if [ -n \"\$pid\" ]; then kill \$pid; else killall com.android.systemui; fi"

        private val SUPPORTED_LANGUAGES = setOf("tr", "en", "ru", "es", "zh")

        private val PREF_EXECUTOR = Executors.newSingleThreadExecutor { r ->
            Thread(r, "xnotify-prefs").apply { isDaemon = true }
        }

        internal fun normalizeLanguage(code: String?): String {
            val lower = code?.trim()?.lowercase(Locale.ROOT)
            return if (lower != null && lower in SUPPORTED_LANGUAGES) lower else "en"
        }

        /**
         * Reads shared XApps UI appearance and language preferences, checking xapps_ui first,
         * then xsecurity_ui, then xgoogle_ui, and finally falling back to HyperOS defaults and
         * the system locale.
         */
        internal fun resolveSharedUiPrefs(
            xappsUi: SharedPreferences?,
            xsecurityUi: SharedPreferences?,
            xgoogleUi: SharedPreferences?,
            systemLanguage: String,
        ): SharedUiPrefs {
            val savedLang = readString(xappsUi, "language")
                ?: readString(xsecurityUi, "language")
                ?: readString(xgoogleUi, "language")
            val language = normalizeLanguage(savedLang ?: systemLanguage)

            val hyper = readBool(xappsUi, "hyper")
                ?: readBool(xsecurityUi, "hyper")
                ?: readBool(xgoogleUi, "hyper_style")
                ?: true

            val theme = (readInt(xappsUi, "theme")
                ?: readInt(xsecurityUi, "theme")
                ?: readInt(xgoogleUi, "look_theme")
                ?: 0).coerceIn(0, 2)

            val monet = readBool(xappsUi, "monet")
                ?: readBool(xsecurityUi, "monet")
                ?: readBool(xgoogleUi, "look_monet")
                ?: false

            return SharedUiPrefs(UiLook(hyper = hyper, theme = theme, monet = monet), language)
        }

        internal fun shouldUseTabletCarrierLabels(isTablet: Boolean, hasTelephony: Boolean): Boolean =
            isTablet && !hasTelephony

        internal fun shouldUseTabletCarrierLabels(context: android.content.Context?): Boolean =
            shouldUseTabletCarrierLabels(DeviceCapabilities.isTablet(), DeviceCapabilities.hasTelephony(context))

        internal fun carrierStringResIds(useTabletLabels: Boolean): Triple<Int, Int, Int> =
            if (!useTabletLabels) {
                Triple(R.string.settings_custom_carrier, R.string.settings_custom_carrier_summary, R.string.settings_carrier_text)
            } else {
                Triple(R.string.settings_custom_carrier_tablet, R.string.settings_custom_carrier_summary_tablet, R.string.settings_carrier_text_tablet)
            }

        private fun readString(prefs: SharedPreferences?, key: String): String? {
            if (prefs == null || !runCatching { prefs.contains(key) }.getOrDefault(false)) return null
            return runCatching { prefs.getString(key, null) }.getOrNull()
        }

        private fun readBool(prefs: SharedPreferences?, key: String): Boolean? {
            if (prefs == null || !runCatching { prefs.contains(key) }.getOrDefault(false)) return null
            return runCatching { prefs.getBoolean(key, false) }.getOrNull()
        }

        private fun readInt(prefs: SharedPreferences?, key: String): Int? {
            if (prefs == null || !runCatching { prefs.contains(key) }.getOrDefault(false)) return null
            return runCatching { prefs.getInt(key, 0) }.getOrNull()
        }
    }

    private var serviceListener: XposedServiceHelper.OnServiceListener? = null
    private var prefs by mutableStateOf<SharedPreferences?>(null)
    private var bindGeneration = 0L
    private val keyGenerations = mutableMapOf<String, Long>()
    private val localPrefs get() = getSharedPreferences("xnotify_switches", MODE_PRIVATE)
    private var reply by mutableStateOf(true)
    private var clearParticles by mutableStateOf(false)
    private var roundClear by mutableStateOf(false)
    private var customCarrier by mutableStateOf(false)
    private var carrierText by mutableStateOf("")
    private var chargeIsland by mutableStateOf(false)
    private var musicSpectrum by mutableStateOf(false)
    private var forward by mutableStateOf(true)
    private var restarting by mutableStateOf(false)
    private var uiLook by mutableStateOf(UiLook())
    private var appLanguage by mutableStateOf("en")
    private var useTabletCarrierLabels by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        title = "XNotify"
        loadSharedUiState()
        loadLocalCache()

        // Always register the ServiceHub listener even when a service is already bound, so
        // onServiceDied() and subsequent rebinds are observed and prefs never stay stuck on a dead Binder.
        val listener = object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(value: XposedService) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) attach(value)
                }
            }
            override fun onServiceDied(value: XposedService) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        bindGeneration++
                        prefs = null
                    }
                }
            }
        }
        serviceListener = listener
        ServiceHub.register(listener)
        val fallback = ScopeApp.service
        if (fallback != null && ServiceHub.current() == null) {
            attach(fallback)
        }

        setContent {
            val res = remember(appLanguage) { localizedResources(appLanguage) }
            Theme(uiLook) {
                if (uiLook.hyper) MiuixScreen(res, appLanguage)
                else MaterialScreen(res, appLanguage)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadSharedUiState()
    }

    override fun onDestroy() {
        serviceListener?.let {
            ServiceHub.unregister(it)
            serviceListener = null
        }
        super.onDestroy()
    }

    private fun loadSharedUiState() {
        val resolved = resolveSharedUiPrefs(
            xappsUi = runCatching { getSharedPreferences("xapps_ui", MODE_PRIVATE) }.getOrNull(),
            xsecurityUi = runCatching { getSharedPreferences("xsecurity_ui", MODE_PRIVATE) }.getOrNull(),
            xgoogleUi = runCatching { getSharedPreferences("xgoogle_ui", MODE_PRIVATE) }.getOrNull(),
            systemLanguage = Texts.primaryLocale(this).language,
        )
        uiLook = resolved.look
        appLanguage = resolved.language
        useTabletCarrierLabels = shouldUseTabletCarrierLabels(this)
    }

    private fun localizedResources(language: String): Resources {
        val app = applicationContext ?: this
        return runCatching {
            val config = Configuration(app.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(language))
            }
            app.createConfigurationContext(config).resources
        }.getOrElse { resources }
    }

    private fun loadLocalCache() {
        val lp = localPrefs
        reply = runCatching { lp.getBoolean(REPLY, true) }.getOrDefault(true)
        clearParticles = runCatching { lp.getBoolean(CLEAR_PARTICLES, false) }.getOrDefault(false)
        roundClear = runCatching { lp.getBoolean(ROUND_CLEAR, false) }.getOrDefault(false)
        customCarrier = runCatching { lp.getBoolean(CUSTOM_CARRIER, false) }.getOrDefault(false)
        carrierText = runCatching { lp.getString(CARRIER_TEXT, "") }.getOrNull().orEmpty()
        chargeIsland = runCatching { lp.getBoolean(CHARGE_ISLAND, false) }.getOrDefault(false)
        musicSpectrum = runCatching { lp.getBoolean(MUSIC_SPECTRUM, false) }.getOrDefault(false)
        forward = runCatching { lp.getBoolean(FORWARD, true) }.getOrDefault(true)
    }

    private fun attach(service: XposedService) {
        val bGen = ++bindGeneration
        val keySnapshot = keyGenerations.toMap()
        PREF_EXECUTOR.execute {
            val loaded = runCatching { service.getRemotePreferences(GROUP) }.getOrNull() ?: return@execute
            val rReply = runCatching { loaded.getBoolean(REPLY, true) }.getOrDefault(true)
            val rClearParticles = runCatching { loaded.getBoolean(CLEAR_PARTICLES, false) }.getOrDefault(false)
            val rRoundClear = runCatching { loaded.getBoolean(ROUND_CLEAR, false) }.getOrDefault(false)
            val rCustomCarrier = runCatching { loaded.getBoolean(CUSTOM_CARRIER, false) }.getOrDefault(false)
            val rCarrierText = runCatching { loaded.getString(CARRIER_TEXT, "") }.getOrNull().orEmpty()
            val rChargeIsland = runCatching { loaded.getBoolean(CHARGE_ISLAND, false) }.getOrDefault(false)
            val rMusicSpectrum = runCatching { loaded.getBoolean(MUSIC_SPECTRUM, false) }.getOrDefault(false)
            val rForward = runCatching { loaded.getBoolean(FORWARD, true) }.getOrDefault(true)
            try {
                localPrefs.edit()
                    .putBoolean(REPLY, rReply)
                    .putBoolean(CLEAR_PARTICLES, rClearParticles)
                    .putBoolean(ROUND_CLEAR, rRoundClear)
                    .putBoolean(CUSTOM_CARRIER, rCustomCarrier)
                    .putString(CARRIER_TEXT, rCarrierText)
                    .putBoolean(CHARGE_ISLAND, rChargeIsland)
                    .putBoolean(MUSIC_SPECTRUM, rMusicSpectrum)
                    .putBoolean(FORWARD, rForward)
                    .apply()
            } catch (_: Throwable) {}
            runOnUiThread {
                if (isFinishing || isDestroyed || bindGeneration != bGen) return@runOnUiThread
                prefs = loaded
                if (keyGenerations[REPLY] == keySnapshot[REPLY]) reply = rReply
                if (keyGenerations[CLEAR_PARTICLES] == keySnapshot[CLEAR_PARTICLES]) clearParticles = rClearParticles
                if (keyGenerations[ROUND_CLEAR] == keySnapshot[ROUND_CLEAR]) roundClear = rRoundClear
                if (keyGenerations[CUSTOM_CARRIER] == keySnapshot[CUSTOM_CARRIER]) customCarrier = rCustomCarrier
                if (keyGenerations[CARRIER_TEXT] == keySnapshot[CARRIER_TEXT]) carrierText = rCarrierText
                if (keyGenerations[CHARGE_ISLAND] == keySnapshot[CHARGE_ISLAND]) chargeIsland = rChargeIsland
                if (keyGenerations[MUSIC_SPECTRUM] == keySnapshot[MUSIC_SPECTRUM]) musicSpectrum = rMusicSpectrum
                if (keyGenerations[FORWARD] == keySnapshot[FORWARD]) forward = rForward
            }
        }
    }

    private fun saveBool(key: String, value: Boolean, rollback: () -> Unit) {
        val p = prefs ?: return
        val bGen = bindGeneration
        val kGen = (keyGenerations[key] ?: 0L) + 1L
        keyGenerations[key] = kGen
        val appContext = applicationContext
        val noServiceText = localizedResources(appLanguage).getString(R.string.settings_no_service)
        PREF_EXECUTOR.execute {
            val saved = runCatching { p.edit().putBoolean(key, value).commit() }.getOrDefault(false)
            if (saved) {
                try { localPrefs.edit().putBoolean(key, value).apply() } catch (_: Throwable) {}
            } else {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && bindGeneration == bGen && keyGenerations[key] == kGen) {
                        rollback()
                    }
                    Toast.makeText(appContext, noServiceText, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun saveString(key: String, value: String, rollback: () -> Unit) {
        val p = prefs ?: return
        val bGen = bindGeneration
        val kGen = (keyGenerations[key] ?: 0L) + 1L
        keyGenerations[key] = kGen
        val appContext = applicationContext
        val noServiceText = localizedResources(appLanguage).getString(R.string.settings_no_service)
        PREF_EXECUTOR.execute {
            val saved = runCatching { p.edit().putString(key, value).commit() }.getOrDefault(false)
            if (saved) {
                try { localPrefs.edit().putString(key, value).apply() } catch (_: Throwable) {}
            } else {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && bindGeneration == bGen && keyGenerations[key] == kGen) {
                        rollback()
                    }
                    Toast.makeText(appContext, noServiceText, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun triggerRestart() {
        if (restarting) return
        restarting = true
        val lang = appLanguage
        Thread({
            try { PREF_EXECUTOR.submit {}.get(2, TimeUnit.SECONDS) } catch (_: Throwable) {}
            val ok = runRootRestart()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                restarting = false
                if (!ok) Toast.makeText(this, rootLabel(lang), Toast.LENGTH_SHORT).show()
            }
        }, "xnotify-restart").apply { isDaemon = true }.start()
    }

    @Composable
    private fun MiuixScreen(res: Resources, lang: String) {
        val bar = MiuixScrollBehavior()
        val connected = prefs != null
        val isWideScreen = LocalConfiguration.current.screenWidthDp >= 600
        val contentWidth = if (isWideScreen) Modifier.widthIn(max = 720.dp).fillMaxWidth() else Modifier.fillMaxWidth()
        var editCarrierOpen by remember { mutableStateOf(false) }
        val carrierFieldState = rememberTextFieldState()
        val enabledCount = listOf(reply, clearParticles, roundClear, customCarrier, chargeIsland, musicSpectrum, forward).count { it }
        val (carrierTitleRes, carrierSummaryRes, carrierTextRes) = carrierStringResIds(useTabletCarrierLabels)

        Scaffold(
            topBar = {
                TopAppBar(
                    title = "XNotify",
                    subtitle = subtitleLabel(lang),
                    scrollBehavior = bar,
                    navigationIcon = {
                        IconButton(
                            onClick = { finish() }
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, null)
                        }
                    }
                )
            }
        ) { padding ->
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .overScrollVertical()
                    .nestedScroll(bar.nestedScrollConnection),
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(
                    top = padding.calculateTopPadding(),
                    bottom = padding.calculateBottomPadding() + 32.dp
                ),
                overscrollEffect = null
            ) {
                item(key = "status") {
                    Column(contentWidth) {
                        StatusCard(res, lang, connected, enabledCount, 7)
                    }
                }
                item(key = "shade") {
                    Column(contentWidth) {
                        SmallTitle(res.getString(R.string.settings_section_shade), Modifier.padding(top = 6.dp))
                        Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp)) {
                            SwitchPreference(
                                checked = reply,
                                onCheckedChange = { prev -> val old = reply; reply = prev; saveBool(REPLY, prev) { reply = old } },
                                title = res.getString(R.string.settings_reply),
                                summary = res.getString(R.string.settings_reply_summary),
                                startAction = { RowIcon(Icons.Rounded.Quickreply, Color(0xFFFF8A00)) },
                                enabled = connected
                            )
                            SwitchPreference(
                                checked = clearParticles,
                                onCheckedChange = { next -> val old = clearParticles; clearParticles = next; saveBool(CLEAR_PARTICLES, next) { clearParticles = old } },
                                title = res.getString(R.string.settings_clear_particles),
                                summary = res.getString(R.string.settings_clear_particles_summary),
                                startAction = { RowIcon(Icons.Rounded.AutoAwesome, Color(0xFFFF8A00)) },
                                enabled = connected
                            )
                            SwitchPreference(
                                checked = roundClear,
                                onCheckedChange = { next -> val old = roundClear; roundClear = next; saveBool(ROUND_CLEAR, next) { roundClear = old } },
                                title = res.getString(R.string.settings_round_clear),
                                summary = res.getString(R.string.settings_round_clear_summary),
                                startAction = { RowIcon(Icons.Rounded.RadioButtonUnchecked, Color(0xFFFF8A00)) },
                                enabled = connected
                            )
                            SwitchPreference(
                                checked = customCarrier,
                                onCheckedChange = { next -> val old = customCarrier; customCarrier = next; saveBool(CUSTOM_CARRIER, next) { customCarrier = old } },
                                title = res.getString(carrierTitleRes),
                                summary = res.getString(carrierSummaryRes),
                                startAction = { RowIcon(Icons.Rounded.CellTower, Color(0xFFFF8A00)) },
                                enabled = connected
                            )
                            HorizontalDivider(Modifier.padding(start = 56.dp, end = 16.dp))
                            ArrowPreference(
                                title = res.getString(carrierTextRes),
                                summary = carrierText.ifEmpty { null },
                                startAction = { RowIcon(Icons.Rounded.Edit, Color(0xFFFF8A00)) },
                                enabled = connected,
                                onClick = {
                                    carrierFieldState.setTextAndPlaceCursorAtEnd(carrierText.take(40))
                                    editCarrierOpen = true
                                }
                            )
                        }
                    }
                }
                item(key = "island") {
                    Column(contentWidth) {
                        SmallTitle(res.getString(R.string.settings_section_island), Modifier.padding(top = 6.dp))
                        Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp)) {
                            SwitchPreference(
                                checked = chargeIsland,
                                onCheckedChange = { next -> val old = chargeIsland; chargeIsland = next; saveBool(CHARGE_ISLAND, next) { chargeIsland = old } },
                                title = res.getString(R.string.settings_charge_island),
                                summary = res.getString(R.string.settings_charge_island_summary),
                                startAction = { RowIcon(Icons.Rounded.BatteryChargingFull, Color(0xFF2F9E6E)) },
                                enabled = connected
                            )
                            SwitchPreference(
                                checked = musicSpectrum,
                                onCheckedChange = { next -> val old = musicSpectrum; musicSpectrum = next; saveBool(MUSIC_SPECTRUM, next) { musicSpectrum = old } },
                                title = res.getString(R.string.settings_music_spectrum),
                                summary = res.getString(R.string.settings_music_spectrum_summary),
                                startAction = { RowIcon(Icons.Rounded.GraphicEq, Color(0xFFE0558E)) },
                                enabled = connected
                            )
                        }
                    }
                }
                item(key = "devices") {
                    Column(contentWidth) {
                        SmallTitle(res.getString(R.string.settings_section_devices), Modifier.padding(top = 6.dp))
                        Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp)) {
                            SwitchPreference(
                                checked = forward,
                                onCheckedChange = { next -> val old = forward; forward = next; saveBool(FORWARD, next) { forward = old } },
                                title = res.getString(R.string.settings_forward),
                                summary = res.getString(R.string.settings_forward_summary),
                                startAction = { RowIcon(Icons.Rounded.Devices, Color(0xFF4285F4)) },
                                enabled = connected
                            )
                        }
                    }
                }
                item(key = "restart") {
                    Column(contentWidth.padding(horizontal = 12.dp).padding(top = 14.dp)) {
                        TextButton(
                            text = restartLabel(lang),
                            onClick = ::triggerRestart,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = connected && !restarting,
                            colors = ButtonDefaults.textButtonColorsPrimary()
                        )
                        Text(
                            res.getString(R.string.settings_restart),
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
            }
        }

        WindowDialog(
            show = editCarrierOpen,
            title = res.getString(carrierTextRes),
            onDismissRequest = { editCarrierOpen = false }
        ) {
            Column {
                TextField(
                    state = carrierFieldState,
                    inputTransformation = InputTransformation.maxLengthTrim(40),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(20.dp))
                Row {
                    TextButton(
                        text = cancelLabel(lang),
                        onClick = { editCarrierOpen = false },
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.size(16.dp))
                    TextButton(
                        text = okLabel(lang),
                        onClick = {
                            val trimmed = carrierFieldState.text.toString().trim().take(40)
                            val old = carrierText
                            carrierText = trimmed
                            saveString(CARRIER_TEXT, trimmed) { carrierText = old }
                            editCarrierOpen = false
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary()
                    )
                }
            }
        }
    }

    @Composable
    private fun MaterialScreen(res: Resources, lang: String) {
        val bar = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
        val connected = prefs != null
        val isWideScreen = LocalConfiguration.current.screenWidthDp >= 600
        val contentWidth = if (isWideScreen) Modifier.widthIn(max = 720.dp).fillMaxWidth() else Modifier.fillMaxWidth()
        var editCarrierOpen by remember { mutableStateOf(false) }
        var carrierDraft by remember { mutableStateOf("") }
        val enabledCount = listOf(reply, clearParticles, roundClear, customCarrier, chargeIsland, musicSpectrum, forward).count { it }
        val (carrierTitleRes, carrierSummaryRes, carrierTextRes) = carrierStringResIds(useTabletCarrierLabels)

        MaterialScaffold(
            modifier = Modifier.nestedScroll(bar.nestedScrollConnection),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                LargeFlexibleTopAppBar(
                    title = { MaterialText("XNotify") },
                    subtitle = { MaterialText(subtitleLabel(lang)) },
                    navigationIcon = {
                        MaterialIconButton(onClick = { finish() }) {
                            MaterialIcon(Icons.AutoMirrored.Rounded.ArrowBack, null)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                    ),
                    windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                    scrollBehavior = bar
                )
            }
        ) { padding ->
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(contentWidth.padding(horizontal = 16.dp)) {
                    Spacer(Modifier.height(12.dp))
                    MaterialStatusCard(res, lang, connected, enabledCount, 7)

                    MaterialGroup(res.getString(R.string.settings_section_shade)) {
                        MaterialToggleRow(0, 5, Icons.Rounded.Quickreply, res.getString(R.string.settings_reply),
                            res.getString(R.string.settings_reply_summary), reply, connected) { prev ->
                            val old = reply; reply = prev; saveBool(REPLY, prev) { reply = old }
                        }
                        MaterialToggleRow(1, 5, Icons.Rounded.AutoAwesome, res.getString(R.string.settings_clear_particles),
                            res.getString(R.string.settings_clear_particles_summary), clearParticles, connected) { next ->
                            val old = clearParticles; clearParticles = next; saveBool(CLEAR_PARTICLES, next) { clearParticles = old }
                        }
                        MaterialToggleRow(2, 5, Icons.Rounded.RadioButtonUnchecked, res.getString(R.string.settings_round_clear),
                            res.getString(R.string.settings_round_clear_summary), roundClear, connected) { next ->
                            val old = roundClear; roundClear = next; saveBool(ROUND_CLEAR, next) { roundClear = old }
                        }
                        MaterialToggleRow(3, 5, Icons.Rounded.CellTower, res.getString(carrierTitleRes),
                            res.getString(carrierSummaryRes), customCarrier, connected) { next ->
                            val old = customCarrier; customCarrier = next; saveBool(CUSTOM_CARRIER, next) { customCarrier = old }
                        }
                        MaterialActionRow(4, 5, Icons.Rounded.Edit, res.getString(carrierTextRes),
                            carrierText, connected) {
                            carrierDraft = carrierText.take(40)
                            editCarrierOpen = true
                        }
                    }

                    MaterialGroup(res.getString(R.string.settings_section_island)) {
                        MaterialToggleRow(0, 2, Icons.Rounded.BatteryChargingFull, res.getString(R.string.settings_charge_island),
                            res.getString(R.string.settings_charge_island_summary), chargeIsland, connected) { next ->
                            val old = chargeIsland; chargeIsland = next; saveBool(CHARGE_ISLAND, next) { chargeIsland = old }
                        }
                        MaterialToggleRow(1, 2, Icons.Rounded.GraphicEq, res.getString(R.string.settings_music_spectrum),
                            res.getString(R.string.settings_music_spectrum_summary), musicSpectrum, connected) { next ->
                            val old = musicSpectrum; musicSpectrum = next; saveBool(MUSIC_SPECTRUM, next) { musicSpectrum = old }
                        }
                    }

                    MaterialGroup(res.getString(R.string.settings_section_devices)) {
                        MaterialToggleRow(0, 1, Icons.Rounded.Devices, res.getString(R.string.settings_forward),
                            res.getString(R.string.settings_forward_summary), forward, connected) { next ->
                            val old = forward; forward = next; saveBool(FORWARD, next) { forward = old }
                        }
                    }

                    Spacer(Modifier.height(20.dp))
                    Button(
                        onClick = ::triggerRestart,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = connected && !restarting
                    ) {
                        MaterialText(restartLabel(lang))
                    }
                    MaterialText(
                        res.getString(R.string.settings_restart),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp)
                    )
                    Spacer(Modifier.height(24.dp))
                }
            }
        }

        if (editCarrierOpen) {
            AlertDialog(
                onDismissRequest = { editCarrierOpen = false },
                shape = MaterialTheme.shapes.extraLarge,
                title = { MaterialText(res.getString(carrierTextRes)) },
                text = {
                    OutlinedTextField(
                        value = carrierDraft,
                        onValueChange = { carrierDraft = it.take(40) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    MaterialTextButton(onClick = {
                        val trimmed = carrierDraft.trim().take(40)
                        val old = carrierText
                        carrierText = trimmed
                        saveString(CARRIER_TEXT, trimmed) { carrierText = old }
                        editCarrierOpen = false
                    }) { MaterialText(okLabel(lang)) }
                },
                dismissButton = {
                    MaterialTextButton(onClick = { editCarrierOpen = false }) {
                        MaterialText(cancelLabel(lang))
                    }
                }
            )
        }
    }

    @Composable
    private fun MaterialStatusCard(res: Resources, lang: String, connected: Boolean, activeCount: Int, totalCount: Int) {
        val scheme = MaterialTheme.colorScheme
        val dark = scheme.surface.luminance() < 0.5f
        val (container, content) = if (connected) {
            if (dark) Color(0xFF1F4D26) to Color(0xFFB9F0C0) else Color(0xFFC9EFCB) to Color(0xFF14501E)
        } else {
            scheme.errorContainer to scheme.onErrorContainer
        }
        Surface(modifier = Modifier.fillMaxWidth(), color = container, contentColor = content, shape = MaterialTheme.shapes.extraLarge) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                MaterialIcon(
                    if (connected) Icons.Rounded.CheckCircle else Icons.Rounded.HighlightOff,
                    null,
                    Modifier.size(34.dp)
                )
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f)) {
                    MaterialText(if (connected) activeLabel(lang) else inactiveLabel(lang), style = MaterialTheme.typography.titleLarge)
                    MaterialText(
                        if (connected) res.getString(R.string.settings_restart) else res.getString(R.string.settings_no_service),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MaterialText(
                            onCountLabel(lang, activeCount, totalCount),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(content.copy(alpha = 0.14f))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                        MaterialText(
                            versionLabel(lang, BuildConfig.VERSION_NAME),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(content.copy(alpha = 0.14f))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun MaterialGroup(title: String, content: @Composable () -> Unit) {
        Column(Modifier.padding(top = 24.dp)) {
            MaterialText(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, bottom = 8.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) { content() }
        }
    }

    @Composable
    private fun MaterialToggleRow(
        index: Int,
        count: Int,
        icon: ImageVector,
        title: String,
        summary: String,
        checked: Boolean,
        enabled: Boolean,
        onChange: (Boolean) -> Unit,
    ) {
        SegmentedListItem(
            modifier = Modifier.fillMaxWidth(),
            shapes = ListItemDefaults.segmentedShapes(index, count).let {
                if (count == 1) it.copy(shape = MaterialTheme.shapes.large) else it
            },
            colors = ListItemDefaults.segmentedColors(
                containerColor = MaterialTheme.colorScheme.surfaceBright,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceBright,
                supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant
            ),
            enabled = enabled,
            onClick = { onChange(!checked) },
            verticalAlignment = Alignment.CenterVertically,
            leadingContent = {
                Box(
                    Modifier.size(40.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    MaterialIcon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            trailingContent = {
                MaterialSwitch(
                    checked = checked,
                    onCheckedChange = null,
                    enabled = enabled,
                    thumbContent = if (checked || enabled) {
                        { MaterialIcon(if (checked) Icons.Rounded.Check else Icons.Rounded.Close, null, Modifier.size(SwitchDefaults.IconSize)) }
                    } else null,
                    colors = SwitchDefaults.colors(
                        checkedIconColor = MaterialTheme.colorScheme.primary,
                        uncheckedIconColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    )
                )
            },
            supportingContent = { MaterialText(summary) },
            content = { MaterialText(title) }
        )
    }

    @Composable
    private fun MaterialActionRow(
        index: Int,
        count: Int,
        icon: ImageVector,
        title: String,
        summary: String,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        SegmentedListItem(
            modifier = Modifier.fillMaxWidth(),
            shapes = ListItemDefaults.segmentedShapes(index, count).let {
                if (count == 1) it.copy(shape = MaterialTheme.shapes.large) else it
            },
            colors = ListItemDefaults.segmentedColors(
                containerColor = MaterialTheme.colorScheme.surfaceBright,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceBright,
                supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant
            ),
            enabled = enabled,
            onClick = onClick,
            verticalAlignment = Alignment.CenterVertically,
            leadingContent = {
                Box(
                    Modifier.size(40.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    MaterialIcon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            trailingContent = { MaterialIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
            supportingContent = if (summary.isNotEmpty()) { { MaterialText(summary) } } else null,
            content = { MaterialText(title) }
        )
    }

    @Composable
    private fun StatusCard(res: Resources, lang: String, connected: Boolean, activeCount: Int, totalCount: Int) {
        val colors = MiuixTheme.colorScheme
        val dark = colors.surface.luminance() < 0.5f
        val accent = if (connected) {
            if (dark) Color(0xFF4ADE80) else Color(0xFF1B8A3C)
        } else {
            if (dark) Color(0xFFFF6B6B) else Color(0xFFD32F2F)
        }
        Card(Modifier.padding(horizontal = 12.dp).padding(top = 12.dp, bottom = 8.dp)) {
            Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.size(56.dp).squircleBackground(accent.copy(alpha = 0.16f), 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Notifications, null, Modifier.size(28.dp), tint = accent)
                    }
                    Box(
                        Modifier
                            .size(20.dp)
                            .align(Alignment.BottomEnd)
                            .clip(CircleShape)
                            .background(colors.surfaceContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (connected) Icons.Rounded.CheckCircle else Icons.Rounded.HighlightOff,
                            null,
                            Modifier.size(16.dp),
                            tint = accent
                        )
                    }
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (connected) activeLabel(lang) else inactiveLabel(lang),
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = accent
                    )
                    Text(
                        if (connected) res.getString(R.string.settings_restart) else res.getString(R.string.settings_no_service),
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                    Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusChip(onCountLabel(lang, activeCount, totalCount), accent)
                        StatusChip(versionLabel(lang, BuildConfig.VERSION_NAME), colors.onSurfaceVariantSummary)
                    }
                }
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
    private fun RowIcon(icon: ImageVector, tint: Color?) {
        Icon(
            icon,
            null,
            Modifier.padding(end = 16.dp).size(24.dp),
            tint = tint ?: MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
    }

    @Composable
    private fun Theme(look: UiLook, content: @Composable () -> Unit) {
        val dark = when (look.theme) {
            1 -> false
            2 -> true
            else -> isSystemInDarkTheme()
        }
        val context = LocalContext.current
        LaunchedEffect(dark) {
            val activity = context as? Activity ?: return@LaunchedEffect
            WindowInsetsControllerCompat(activity.window, activity.window.decorView).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        if (look.hyper) {
            val mode = if (look.monet) {
                if (dark) ColorSchemeMode.MonetDark else ColorSchemeMode.MonetLight
            } else {
                if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light
            }
            val controller = remember(mode) { ThemeController(mode) }
            MiuixTheme(controller = controller, content = content)
        } else {
            MaterialExpressiveTheme(
                colorScheme = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context),
                motionScheme = MotionScheme.expressive(),
                content = content
            )
        }
    }

    private fun subtitleLabel(lang: String): String = when (lang) {
        "tr" -> "Bildirim paneli ve Süper Ada"
        "ru" -> "Шторка и Super Island"
        "es" -> "Panel y Super Island"
        "zh" -> "通知栏与超级岛"
        else -> "Notification shade & Super Island"
    }

    private fun activeLabel(lang: String): String = when (lang) {
        "tr" -> "Çalışıyor"
        "ru" -> "Работает"
        "es" -> "Funcionando"
        "zh" -> "工作中"
        else -> "Working"
    }

    private fun inactiveLabel(lang: String): String = when (lang) {
        "tr" -> "Etkin değil"
        "ru" -> "Не активен"
        "es" -> "No activo"
        "zh" -> "未激活"
        else -> "Not active"
    }

    private fun onCountLabel(lang: String, on: Int, all: Int): String = when (lang) {
        "tr" -> "$on / $all açık"
        "ru" -> "Включено $on из $all"
        "es" -> "$on de $all activados"
        "zh" -> "已开启 $on / $all"
        else -> "$on of $all on"
    }

    private fun versionLabel(lang: String, version: String): String = when (lang) {
        "tr" -> "Sürüm $version"
        "ru" -> "Версия $version"
        "es" -> "Versión $version"
        "zh" -> "版本 $version"
        else -> "Version $version"
    }

    private fun rootLabel(lang: String): String = when (lang) {
        "tr" -> "Root izni gerekli"
        "ru" -> "Нужен root-доступ"
        "es" -> "Se necesita acceso root"
        "zh" -> "需要 root 权限"
        else -> "Root access required"
    }

    private fun restartLabel(lang: String): String = when (lang) {
        "tr" -> "Sistem Arayüzünü yeniden başlat"
        "ru" -> "Перезапустить System UI"
        "es" -> "Reiniciar System UI"
        "zh" -> "重启系统界面"
        else -> "Restart System UI"
    }

    private fun okLabel(lang: String): String = when (lang) {
        "tr" -> "Tamam"
        "ru" -> "ОК"
        "es" -> "Aceptar"
        "zh" -> "确定"
        else -> "OK"
    }

    private fun cancelLabel(lang: String): String = when (lang) {
        "tr" -> "İptal"
        "ru" -> "Отмена"
        "es" -> "Cancelar"
        "zh" -> "取消"
        else -> "Cancel"
    }

    private fun runRootRestart(): Boolean = try {
        RootShell.run(RESTART_SYSTEMUI_CMD, 15)
        true
    } catch (_: Throwable) {
        false
    }
}
