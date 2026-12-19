// HyperOS-style components from compose-miuix-ui/miuix (Apache-2.0).
package io.github.leekin2.xsecurity.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.HighlightOff
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.leekin2.xsecurity.BuildConfig
import io.github.leekin2.xsecurity.Features as F
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.window.WindowListPopup

@Composable
fun MiuixScreen(state: UiState, actions: Actions) {
    val t = textsFor(state.language)
    val bar = MiuixScrollBehavior()
    val surface = MiuixTheme.colorScheme.surface
    val backdrop = rememberLayerBackdrop(backgroundColor = surface)
    val blur = state.look.blur
    LaunchedEffect(state.settingsOpen) {
        bar.state.heightOffset = 0f
        bar.state.contentOffset = 0f
    }
    BackHandler(state.settingsOpen) { actions.onSettings(false) }
    Scaffold(topBar = {
        TopAppBar(
            title = if (state.settingsOpen) t.tabSettings else if (state.aodOnly) "XAod" else "XSecurity",
            subtitle = if (state.settingsOpen) (if (state.aodOnly) "XAod" else "XSecurity") else if (state.aodOnly) t.sections["aod"] ?: t.subtitle else t.subtitle,
            scrollBehavior = bar,
            color = if (blur) Color.Transparent else surface,
            modifier = if (blur) Modifier.textureBlur(backdrop, RectangleShape, 25f,
                colors = BlurColors(blendColors = listOf(BlendColorEntry(surface.copy(alpha = 0.8f))))) else Modifier,
            navigationIcon = {
                IconButton(
                    onClick = { if (state.settingsOpen) actions.onSettings(false) else actions.onBack() }
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, t.tabHome)
                }
            },
            actions = {
                if (!state.settingsOpen) IconButton(onClick = { actions.onSettings(true) }) {
                    Icon(Icons.Rounded.Tune, t.tabSettings)
                }
            }
        )
    }) { padding ->
        val visibleAllSections = remember(state.aodOnly) { sectionsFor(state) }
        val visibleSections = remember(visibleAllSections, state.unsupportedReasons) { visibleSupportedSections(state) }
        val unsupportedList = remember(visibleAllSections, state.unsupportedReasons) { unsupportedItems(visibleAllSections, state) }
        val wide = LocalConfiguration.current.screenWidthDp >= 600
        val contentMod = if (wide) Modifier.widthIn(max = 720.dp).fillMaxWidth() else Modifier.fillMaxWidth()
        key(state.settingsOpen) {
            LazyColumn(
                Modifier.fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .then(if (blur) Modifier.layerBackdrop(backdrop) else Modifier)
                    .overScrollVertical().nestedScroll(bar.nestedScrollConnection),
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 32.dp),
                overscrollEffect = null
            ) {
                if (state.settingsOpen) {
                    item { SettingsPage(state, t, actions, contentMod) }
                } else {
                    item { StatusHeader(state, visibleSections, t, contentMod) }
                    if (state.connected == true && state.missingScopes.isNotEmpty()) {
                        item { MissingScopeCard(state.missingScopes, t, actions.onRequestScopes, contentMod) }
                    }
                    items(visibleSections, key = { it.id }) { section -> SectionCard(section, state, t, actions, contentMod) }
                    if (unsupportedList.isNotEmpty()) {
                        item(key = "unsupported_features") { UnsupportedFeaturesCard(unsupportedList, state, t, contentMod) }
                    }
                    item { RestartButton(state, t, actions, contentMod) }
                }
            }
        }
    }
    MiuixChoiceDialog(state.choiceDialog, t, actions)
    MiuixClipboardDialog(state.clipboardDialog, t, actions)
}

/** Shield badge, state and how many switches are on. */
@Composable
private fun StatusHeader(state: UiState, sections: List<Section>, t: Texts, containerMod: Modifier) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val (accent, icon, title) = when (state.connected) {
        null -> Triple(colors.primary, Icons.Rounded.HourglassTop, t.connecting)
        false -> Triple(if (dark) Color(0xFFFF6B6B) else Color(0xFFD32F2F), Icons.Rounded.HighlightOff, t.inactive)
        true -> Triple(if (dark) Color(0xFF4ADE80) else Color(0xFF136F30), Icons.Rounded.CheckCircle, t.active)
    }
    val total = sections.sumOf { supportedItems(it, state).size }
    val on = sections.sumOf { s -> supportedItems(s, state).count { state.values[it.key] == true } }
    Card(containerMod.padding(horizontal = 12.dp).padding(top = 12.dp, bottom = 8.dp)) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(56.dp).squircleBackground(accent.copy(alpha = 0.16f), 18.dp),
                    contentAlignment = Alignment.Center) {
                    Icon(if (state.aodOnly) Icons.Rounded.DarkMode else Icons.Rounded.Shield, null, Modifier.size(28.dp), tint = accent)
                }
                Box(
                    Modifier.size(20.dp).align(Alignment.BottomEnd).clip(CircleShape).background(colors.surfaceContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(icon, null, Modifier.size(16.dp), tint = accent)
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = accent)
                Text(if (state.connected == true) t.activeSummary else if (state.connected == false) t.inactiveSummary else t.version(BuildConfig.VERSION_NAME),
                    fontSize = 13.sp, color = colors.onSurfaceVariantSummary, modifier = Modifier.padding(top = 2.dp))
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip(t.onCount(on, total), accent)
                    Chip(t.version(BuildConfig.VERSION_NAME), colors.onSurfaceVariantSummary)
                }
            }
        }
    }
}

@Composable
private fun MissingScopeCard(missing: List<String>, t: Texts, onRequest: () -> Unit, containerMod: Modifier) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val accent = if (dark) Color(0xFFFFB74D) else Color(0xFF9A4607)
    Card(containerMod.padding(horizontal = 12.dp, vertical = 4.dp)) {
        ArrowPreference(
            title = t.missingScopeTitle,
            summary = t.missingScopeSummary(missing.joinToString(", ")),
            startAction = { RowIcon(Icons.Rounded.Warning, accent) },
            onClick = onRequest
        )
    }
}

@Composable
private fun Chip(text: String, color: Color) {
    Text(text, fontSize = 12.sp, color = color, fontWeight = FontWeight.Medium,
        modifier = Modifier.clip(CircleShape).background(color.copy(alpha = 0.12f)).padding(horizontal = 10.dp, vertical = 4.dp))
}

/** A folding card: colored squircle badge, title, "n / m on" and an arrow; the switches open under it. */
@Composable
private fun SectionCard(section: Section, state: UiState, t: Texts, actions: Actions, containerMod: Modifier) {
    var open by rememberSaveable(section.id) { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "section")
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val cautionTint = if (dark) Color(0xFFFFB74D) else Color(0xFF9A4607)
    val items = supportedItems(section, state)
    val on = items.count { state.values[it.key] == true }
    Card(containerMod.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).squircleBackground(section.color, 13.dp), contentAlignment = Alignment.Center) {
                Icon(section.icon, null, Modifier.size(23.dp), tint = Color.White)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(t.sections[section.id] ?: section.id, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                Text(t.onCount(on, items.size), fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
            }
            Icon(Icons.Rounded.ExpandMore, null, Modifier.rotate(turn), tint = colors.onSurfaceVariantActions)
        }
        AnimatedVisibility(open, enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()) {
            Column(Modifier.padding(bottom = 6.dp)) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                items.forEach { item ->
                    val line = t.features[item.key]
                    val isCaution = item.key in CAUTION_KEYS
                    val summaryText = when {
                        !featureAvailable(state, item.key) -> nativeLauncherHint(state.language)
                        item.key == F.ANTI_PEEP && state.hasHardwareAon -> hardwareAonNotice(state.language) + " " + (line?.summary ?: "")
                        item.key == F.POWERKEEPER_MENU && !state.hasTelephony -> powerKeeperNoDialerSummary(state.language)
                        else -> line?.summary
                    }
                    SwitchPreference(
                        checked = state.values[item.key] == true,
                        onCheckedChange = { actions.onChange(item.key, it) },
                        title = line?.title ?: item.key,
                        summary = summaryText,
                        startAction = { RowIcon(if (isCaution) Icons.Rounded.WarningAmber else item.icon, if (isCaution) cautionTint else section.color) },
                        enabled = featureCanChange(state, item.key)
                    )
                    if (item.key == F.POWERKEEPER_MENU && !state.hasTelephony) {
                        val openPk = t.features[OPEN_POWERKEEPER_MENU]
                        ArrowPreference(title = openPk?.title ?: "", summary = openPk?.summary,
                            startAction = { RowIcon(item.icon, section.color) },
                            onClick = actions.onOpenPowerKeeperMenu)
                    }
                    if (item.key == F.EXTEND_UNLOCK && state.values[item.key] == true) {
                        val open = t.features[OPEN_EXTEND_UNLOCK]
                        ArrowPreference(title = open?.title ?: "", summary = open?.summary,
                            startAction = { RowIcon(item.icon, section.color) },
                            onClick = actions.onOpenExtendUnlock)
                    }
                    val choice = CHOICES[item.key]
                    if (choice != null && item.key != F.AOD_CHARGING && state.values[item.key] == true) {
                        val pick = t.features[choice.pick]
                        val value = state.ints[choice.key] ?: choice.default
                        ArrowPreference(title = (pick?.title ?: "") + ": " + choice.format(value, state.language), summary = pick?.summary?.takeIf { it.isNotEmpty() },
                            startAction = { RowIcon(item.icon, section.color) },
                            onClick = { actions.onPickChoice(item.key) }, enabled = state.connected != false)
                    }
                    if ((item.key == F.AOD_CHARGING && state.values[F.AOD_CHARGING] == true) ||
                        (item.key == F.AOD_NOW_PLAYING && state.values[F.AOD_NOW_PLAYING] == true && state.values[F.AOD_CHARGING] != true)
                    ) {
                        val posLine = t.features[PICK_AOD_POSITION]
                        val currentPos = clampAodChargingPos(state.ints[F.AOD_CHARGING_POS] ?: 120)
                        MiuixPositionSlider(
                            title = posLine?.title ?: "",
                            summary = posLine?.summary?.takeIf { it.isNotEmpty() },
                            valueLabel = "$currentPos dp",
                            value = currentPos.toFloat(),
                            valueRange = AOD_CHARGING_POS_MIN.toFloat()..AOD_CHARGING_POS_MAX.toFloat(),
                            steps = 27,
                            enabled = state.connected != false,
                            accent = section.color,
                            onPreview = { v ->
                                val dpVal = clampAodChargingPos((kotlin.math.round(v / 10f).toInt()) * 10)
                                actions.onIntPreview(F.AOD_CHARGING_POS, dpVal)
                            },
                            onCommit = { v ->
                                val dpVal = clampAodChargingPos((kotlin.math.round(v / 10f).toInt()) * 10)
                                actions.onIntCommit(F.AOD_CHARGING_POS, dpVal)
                            },
                        )
                    }
                    if (item.key == F.AOD_KITS && state.values[item.key] == true) {
                        val open = t.features[OPEN_KITS]
                        ArrowPreference(title = open?.title ?: "", summary = open?.summary,
                            startAction = { RowIcon(item.icon, section.color) },
                            onClick = actions.onOpenKits, enabled = state.connected != false)
                        val yLine = t.features[PICK_AOD_KITS_Y]
                        val currentY = clampAodKitsY(state.ints[F.AOD_KITS_Y] ?: 0)
                        MiuixPositionSlider(
                            title = yLine?.title ?: "",
                            summary = yLine?.summary?.takeIf { it.isNotEmpty() },
                            valueLabel = formatAodKitsY(currentY, state.language),
                            value = aodKitsYToSlider(currentY),
                            valueRange = 0f..AOD_KITS_Y_SLIDER_MAX.toFloat(),
                            steps = AOD_KITS_Y_SLIDER_MAX - 1,
                            enabled = state.connected != false,
                            accent = section.color,
                            resetLabel = if (currentY > 0) aodAutoLabel(state.language) else null,
                            onReset = { actions.onIntCommit(F.AOD_KITS_Y, 0) },
                            onPreview = { v ->
                                actions.onIntPreview(F.AOD_KITS_Y, sliderToAodKitsY(v))
                            },
                            onCommit = { v ->
                                actions.onIntCommit(F.AOD_KITS_Y, sliderToAodKitsY(v))
                            },
                        )
                    }
                    if (item.key == F.CLIPBOARD_WHITELIST && state.values[item.key] == true) {
                        val pick = t.features[PICK_CLIPBOARD]
                        ArrowPreference(title = (pick?.title ?: "") + " (${state.clipboardApps})", summary = pick?.summary?.takeIf { it.isNotEmpty() },
                            startAction = { RowIcon(item.icon, section.color) },
                            onClick = actions.onPickClipboardApps, enabled = state.connected != false)
                    }
                }
            }
        }
    }
}

@Composable
private fun UnsupportedFeaturesCard(items: List<Item>, state: UiState, t: Texts, containerMod: Modifier) {
    var open by rememberSaveable(state.aodOnly) { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "unsupported")
    val colors = MiuixTheme.colorScheme
    Card(containerMod.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).squircleBackground(colors.onSurfaceVariantSummary.copy(alpha = 0.16f), 13.dp),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Info, null, Modifier.size(23.dp), tint = colors.onSurfaceVariantSummary)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(unsupportedSectionTitle(items.size, state.language), fontSize = 16.sp, fontWeight = FontWeight.Medium)
                Text(unsupportedSectionSummary(state.language), fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
            }
            Icon(Icons.Rounded.ExpandMore, null, Modifier.rotate(turn), tint = colors.onSurfaceVariantActions)
        }
        AnimatedVisibility(open, enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()) {
            Column(Modifier.padding(bottom = 6.dp)) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                items.forEach { item ->
                    val line = t.features[item.key]
                    SwitchPreference(
                        checked = false,
                        onCheckedChange = {},
                        title = line?.title ?: item.key,
                        summary = unsupportedReasonText(state.unsupportedReasons[item.key], state.language),
                        startAction = { RowIcon(item.icon, null) },
                        enabled = false
                    )
                }
            }
        }
    }
}

@Composable
private fun RestartButton(state: UiState, t: Texts, actions: Actions, containerMod: Modifier) {
    Column(containerMod.padding(horizontal = 12.dp).padding(top = 14.dp)) {
        TextButton(text = if (state.aodOnly) aodRestart(state.language) else t.restart, onClick = actions.onRestart, modifier = Modifier.fillMaxWidth(),
            enabled = state.connected == true && !state.restarting, colors = ButtonDefaults.textButtonColorsPrimary())
        Text(if (state.aodOnly) aodRestartSummary(state.language) else t.restartSummary, fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
    }
}

@Composable
private fun SettingsPage(state: UiState, t: Texts, actions: Actions, containerMod: Modifier) {
    Column(containerMod) {
        SmallTitle(t.groupLook, Modifier.padding(top = 6.dp))
        Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp)) {
            PopupRow(Icons.Rounded.Language, t.language, state.language.label, AppLanguage.entries.map { it.label },
                AppLanguage.entries.indexOf(state.language)) { actions.onLanguage(AppLanguage.entries[it]) }
            val themes = listOf(t.themeSystem, t.themeLight, t.themeDark)
            val themeIdx = state.look.theme.coerceIn(0, themes.lastIndex)
            val themeIcon = when (themeIdx) { 1 -> Icons.Rounded.LightMode; 2 -> Icons.Rounded.DarkMode; else -> Icons.Rounded.BrightnessAuto }
            PopupRow(themeIcon, t.theme, themes[themeIdx], themes, themeIdx) { actions.onLook(state.look.copy(theme = it)) }
            SwitchPreference(checked = state.look.hyper, onCheckedChange = { actions.onLook(state.look.copy(hyper = it)) },
                title = t.hyperStyle, summary = t.hyperStyleSummary, startAction = { RowIcon(Icons.Rounded.Palette, null) })
            SwitchPreference(checked = state.look.monet, onCheckedChange = { actions.onLook(state.look.copy(monet = it)) },
                title = t.monet, summary = t.monetSummary, startAction = { RowIcon(Icons.Rounded.Wallpaper, null) })
            SwitchPreference(checked = state.look.blur, onCheckedChange = { actions.onLook(state.look.copy(blur = it)) },
                title = t.blur, summary = t.blurSummary, startAction = { RowIcon(Icons.Rounded.BlurOn, null) })
        }
        SmallTitle(t.groupApp, Modifier.padding(top = 6.dp))
        var confirmHide by remember { mutableStateOf(false) }
        Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp)) {
            ArrowPreference(title = t.openLsposed, summary = t.openLsposedSummary,
                startAction = { RowIcon(Icons.AutoMirrored.Rounded.OpenInNew, null) }, onClick = actions.onLsposed)
            // Enabling asks first; disabling takes effect at once.
            SwitchPreference(checked = state.iconHidden,
                onCheckedChange = { if (it) confirmHide = true else actions.onHideIcon(false) },
                title = t.hideIcon, summary = t.hideIconSummary, startAction = { RowIcon(Icons.Rounded.VisibilityOff, null) })
            ArrowPreference(title = t.about, summary = t.aboutSummary(BuildConfig.VERSION_NAME),
                startAction = { RowIcon(Icons.Rounded.Info, null) }, onClick = {})
        }
        WindowDialog(show = confirmHide, title = t.hideIconTitle, onDismissRequest = { confirmHide = false }) {
            Column {
                Text(t.hideIconMessage, Modifier.fillMaxWidth(), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                Spacer(Modifier.height(24.dp))
                Row {
                    TextButton(t.cancel, { confirmHide = false }, Modifier.weight(1f))
                    Spacer(Modifier.size(16.dp))
                    TextButton(t.hide, { confirmHide = false; actions.onHideIcon(true) }, Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }
}

/** A row whose value is chosen from a small popup list. */
@Composable
private fun PopupRow(icon: ImageVector, title: String, value: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        ArrowPreference(title = title, summary = value, startAction = { RowIcon(icon, null) }, onClick = { open = true })
        WindowListPopup(show = open, onDismissRequest = { open = false }, alignment = PopupPositionProvider.Align.End) {
            ListPopupColumn {
                options.forEachIndexed { index, option ->
                    DropdownImpl(text = option, optionSize = options.size, isSelected = index == selected, index = index,
                        onSelectedIndexChange = { open = false; onSelect(it) })
                }
            }
        }
    }
}

@Composable
private fun RowIcon(icon: ImageVector, tint: Color?) {
    Icon(icon, null, Modifier.padding(end = 16.dp).size(24.dp), tint = tint ?: MiuixTheme.colorScheme.onSurfaceVariantSummary)
}

@Composable
private fun MiuixPositionSlider(
    title: String,
    summary: String?,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    enabled: Boolean,
    accent: Color,
    resetLabel: String? = null,
    onReset: (() -> Unit)? = null,
    onPreview: (Float) -> Unit,
    onCommit: (Float) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val safeValue = value.coerceIn(valueRange.start, valueRange.endInclusive)
    val latestRef = remember { floatArrayOf(safeValue) }
    SideEffect { latestRef[0] = safeValue }
    Column(Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, top = 6.dp, bottom = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = colors.onSurface)
                if (summary != null) {
                    Text(summary, fontSize = 12.sp, color = colors.onSurfaceVariantSummary, modifier = Modifier.padding(top = 2.dp))
                }
            }
            if (resetLabel != null && onReset != null) {
                Text(
                    resetLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = accent,
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.12f))
                        .clickable(enabled = enabled, onClick = onReset)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
            Text(valueLabel, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.primary)
        }
        Spacer(Modifier.height(8.dp))
        Slider(
            value = safeValue,
            onValueChange = {
                if (enabled) {
                    val clamped = it.coerceIn(valueRange.start, valueRange.endInclusive)
                    latestRef[0] = clamped
                    onPreview(clamped)
                }
            },
            valueRange = valueRange,
            steps = steps.coerceAtLeast(0),
            enabled = enabled,
            onValueChangeFinished = { if (enabled) onCommit(latestRef[0]) },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MiuixChoiceDialog(dialog: ChoiceDialogState?, t: Texts, actions: Actions) {
    var last by remember { mutableStateOf(dialog) }
    SideEffect { if (dialog != null) last = dialog }
    val current = dialog ?: last
    WindowDialog(
        show = dialog != null,
        title = current?.title ?: "",
        onDismissRequest = actions.onDismissChoice
    ) {
        if (current != null) {
            val count = minOf(current.values.size, current.labels.size)
            Column {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    items(count, key = { current.values[it] }) { index ->
                        val value = current.values[index]
                        RadioButtonPreference(
                            title = current.labels[index],
                            selected = value == current.selectedValue,
                            onClick = { actions.onSelectChoice(current.switchKey, value) }
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                TextButton(text = t.cancel, onClick = actions.onDismissChoice, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun MiuixClipboardDialog(dialog: ClipboardDialogState?, t: Texts, actions: Actions) {
    val context = LocalContext.current
    var last by remember { mutableStateOf(dialog) }
    SideEffect { if (dialog != null) last = dialog }
    val current = dialog ?: last
    var draft by remember(dialog) { mutableStateOf(dialog?.selected ?: emptySet()) }
    WindowDialog(
        show = dialog != null,
        title = current?.title ?: "",
        onDismissRequest = actions.onDismissClipboard
    ) {
        if (current != null) {
            Column {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                    items(current.apps, key = { it.packageName }) { app ->
                        val checked = app.packageName in draft
                        CheckboxPreference(
                            title = app.label,
                            summary = app.packageName,
                            checked = checked,
                            onCheckedChange = { on ->
                                draft = if (on) draft + app.packageName else draft - app.packageName
                            }
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                Row {
                    TextButton(text = t.cancel, onClick = actions.onDismissClipboard, modifier = Modifier.weight(1f))
                    Spacer(Modifier.size(16.dp))
                    TextButton(
                        text = context.getString(android.R.string.ok),
                        onClick = { actions.onSaveClipboardApps(draft) },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary()
                    )
                }
            }
        }
    }
}
