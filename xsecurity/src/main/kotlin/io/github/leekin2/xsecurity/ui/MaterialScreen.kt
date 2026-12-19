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
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.HighlightOff
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import io.github.leekin2.xsecurity.Features as F
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.rememberTopAppBarState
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.leekin2.xsecurity.BuildConfig

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MaterialScreen(state: UiState, actions: Actions) {
    val t = textsFor(state.language)
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    LaunchedEffect(state.settingsOpen) {
        scroll.state.heightOffset = 0f
        scroll.state.contentOffset = 0f
    }
    BackHandler(state.settingsOpen) { actions.onSettings(false) }
    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            LargeTopAppBar(
                title = { Text(if (state.settingsOpen) t.tabSettings else if (state.aodOnly) "XAod" else "XSecurity") },
                navigationIcon = {
                    IconButton(onClick = { if (state.settingsOpen) actions.onSettings(false) else actions.onBack() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, t.tabHome)
                    }
                },
                actions = {
                    if (!state.settingsOpen) IconButton(onClick = { actions.onSettings(true) }) { Icon(Icons.Rounded.Tune, t.tabSettings) }
                },
                windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                scrollBehavior = scroll
            )
        }
    ) { padding ->
        val visibleAllSections = remember(state.aodOnly) { sectionsFor(state) }
        val visibleSections = remember(visibleAllSections, state.unsupportedReasons) { visibleSupportedSections(state) }
        val unsupportedList = remember(visibleAllSections, state.unsupportedReasons) { unsupportedItems(visibleAllSections, state) }
        val wide = LocalConfiguration.current.screenWidthDp >= 600
        val layoutDirection = LocalLayoutDirection.current
        val contentMod = if (wide) Modifier.widthIn(max = 720.dp).fillMaxWidth() else Modifier.fillMaxWidth()
        key(state.settingsOpen) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(
                    start = padding.calculateStartPadding(layoutDirection),
                    top = padding.calculateTopPadding(),
                    end = padding.calculateEndPadding(layoutDirection),
                    bottom = padding.calculateBottomPadding() + 32.dp,
                )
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
                    item {
                        Column(contentMod) {
                            Button(onClick = actions.onRestart, enabled = state.connected == true && !state.restarting,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 16.dp)) {
                                Icon(Icons.Rounded.RestartAlt, null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (state.aodOnly) aodRestart(state.language) else t.restart)
                            }
                            Text(if (state.aodOnly) aodRestartSummary(state.language) else t.restartSummary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
                        }
                    }
                }
            }
        }
    }
    MaterialChoiceDialog(state.choiceDialog, t, actions)
    MaterialClipboardDialog(state.clipboardDialog, t, actions)
}

@Composable
private fun StatusHeader(state: UiState, sections: List<Section>, t: Texts, containerMod: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val (accent, icon, title) = when (state.connected) {
        null -> Triple(scheme.primary, Icons.Rounded.HourglassTop, t.connecting)
        false -> Triple(scheme.error, Icons.Rounded.HighlightOff, t.inactive)
        true -> Triple(if (dark) Color(0xFF4ADE80) else Color(0xFF136F30), Icons.Rounded.CheckCircle, t.active)
    }
    val total = sections.sumOf { supportedItems(it, state).size }
    val on = sections.sumOf { s -> supportedItems(s, state).count { state.values[it.key] == true } }
    ElevatedCard(containerMod.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(56.dp).clip(RoundedCornerShape(18.dp)).background(accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(if (state.aodOnly) Icons.Rounded.DarkMode else Icons.Rounded.Shield, null, Modifier.size(30.dp), tint = accent)
                Icon(icon, null, Modifier.size(18.dp).align(Alignment.BottomEnd).padding(end = 4.dp, bottom = 4.dp), tint = accent)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleLarge, color = accent, fontWeight = FontWeight.SemiBold)
                Text(if (state.connected == true) t.activeSummary else if (state.connected == false) t.inactiveSummary else t.version(BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip(t.onCount(on, total), accent)
                    Chip(t.version(BuildConfig.VERSION_NAME), scheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun MissingScopeCard(missing: List<String>, t: Texts, onRequest: () -> Unit, containerMod: Modifier) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val warningTint = if (dark) Color(0xFFFFB74D) else Color(0xFF9A4607)
    ElevatedCard(containerMod.padding(horizontal = 16.dp, vertical = 4.dp)) {
        ListItem(
            onClick = onRequest,
            supportingContent = { Text(t.missingScopeSummary(missing.joinToString(", "))) },
            leadingContent = { Icon(Icons.Rounded.Warning, null, tint = warningTint) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            content = { Text(t.missingScopeTitle) }
        )
    }
}

@Composable
private fun Chip(text: String, color: Color) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = color,
        modifier = Modifier.clip(CircleShape).background(color.copy(alpha = 0.12f)).padding(horizontal = 10.dp, vertical = 4.dp))
}

@Composable
private fun SectionCard(section: Section, state: UiState, t: Texts, actions: Actions, containerMod: Modifier) {
    var open by rememberSaveable(section.id) { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "section")
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val cautionTint = if (dark) Color(0xFFFFB74D) else Color(0xFF9A4607)
    val items = supportedItems(section, state)
    val on = items.count { state.values[it.key] == true }
    ElevatedCard(containerMod.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(section.color), contentAlignment = Alignment.Center) {
                Icon(section.icon, null, Modifier.size(24.dp), tint = Color.White)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(t.sections[section.id] ?: section.id, style = MaterialTheme.typography.titleMedium)
                Text(t.onCount(on, items.size), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Rounded.ExpandMore, null, Modifier.rotate(turn))
        }
        AnimatedVisibility(open, enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()) {
            Column {
                items.forEach { item ->
                    val line = t.features[item.key]
                    val checked = state.values[item.key] == true
                    val isCaution = item.key in CAUTION_KEYS
                    val summaryText = when {
                        !featureAvailable(state, item.key) -> nativeLauncherHint(state.language)
                        item.key == F.ANTI_PEEP && state.hasHardwareAon -> hardwareAonNotice(state.language) + " " + (line?.summary ?: "")
                        item.key == F.POWERKEEPER_MENU && !state.hasTelephony -> powerKeeperNoDialerSummary(state.language)
                        else -> line?.summary ?: ""
                    }
                    ListItem(
                        onClick = { actions.onChange(item.key, !checked) },
                        enabled = featureCanChange(state, item.key),
                        supportingContent = { Text(summaryText) },
                        leadingContent = {
                            Icon(
                                if (isCaution) Icons.Rounded.WarningAmber else item.icon,
                                null,
                                tint = if (isCaution) cautionTint else section.color
                            )
                        },
                        trailingContent = { Switch(checked, { actions.onChange(item.key, it) }, enabled = featureCanChange(state, item.key)) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        content = { Text(line?.title ?: item.key) }
                    )
                    if (item.key == F.POWERKEEPER_MENU && !state.hasTelephony) {
                        val openPk = t.features[OPEN_POWERKEEPER_MENU]
                        ListItem(
                            onClick = actions.onOpenPowerKeeperMenu,
                            supportingContent = openPk?.summary?.let { { Text(it) } },
                            leadingContent = { Icon(item.icon, null, tint = section.color) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            content = { Text(openPk?.title ?: "") }
                        )
                    }
                    if (item.key == F.EXTEND_UNLOCK && checked) {
                        val open = t.features[OPEN_EXTEND_UNLOCK]
                        ListItem(
                            onClick = actions.onOpenExtendUnlock,
                            supportingContent = open?.summary?.let { { Text(it) } },
                            leadingContent = { Icon(item.icon, null, tint = section.color) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            content = { Text(open?.title ?: "") }
                        )
                    }
                    val choice = CHOICES[item.key]
                    if (choice != null && item.key != F.AOD_CHARGING && checked) {
                        val pick = t.features[choice.pick]
                        val value = state.ints[choice.key] ?: choice.default
                        ListItem(
                            onClick = { actions.onPickChoice(item.key) },
                            enabled = state.connected != false,
                            supportingContent = pick?.summary?.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
                            leadingContent = { Icon(item.icon, null, tint = section.color) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            content = { Text((pick?.title ?: "") + ": " + choice.format(value, state.language)) }
                        )
                    }
                    if ((item.key == F.AOD_CHARGING && checked) ||
                        (item.key == F.AOD_NOW_PLAYING && checked && state.values[F.AOD_CHARGING] != true)
                    ) {
                        val posLine = t.features[PICK_AOD_POSITION]
                        val currentPos = clampAodChargingPos(state.ints[F.AOD_CHARGING_POS] ?: 120)
                        MaterialPositionSlider(
                            title = posLine?.title ?: "",
                            summary = posLine?.summary?.takeIf { it.isNotEmpty() },
                            valueLabel = "$currentPos dp",
                            value = currentPos.toFloat(),
                            valueRange = AOD_CHARGING_POS_MIN.toFloat()..AOD_CHARGING_POS_MAX.toFloat(),
                            steps = 27,
                            enabled = state.connected != false,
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
                    if (item.key == F.AOD_KITS && checked) {
                        val open = t.features[OPEN_KITS]
                        ListItem(
                            onClick = { actions.onOpenKits() },
                            enabled = state.connected != false,
                            supportingContent = open?.summary?.let { { Text(it) } },
                            leadingContent = { Icon(item.icon, null, tint = section.color) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            content = { Text(open?.title ?: "") }
                        )
                        val yLine = t.features[PICK_AOD_KITS_Y]
                        val currentY = clampAodKitsY(state.ints[F.AOD_KITS_Y] ?: 0)
                        MaterialPositionSlider(
                            title = yLine?.title ?: "",
                            summary = yLine?.summary?.takeIf { it.isNotEmpty() },
                            valueLabel = formatAodKitsY(currentY, state.language),
                            value = aodKitsYToSlider(currentY),
                            valueRange = 0f..AOD_KITS_Y_SLIDER_MAX.toFloat(),
                            steps = AOD_KITS_Y_SLIDER_MAX - 1,
                            enabled = state.connected != false,
                            resetLabel = if (currentY > 0) aodAutoLabel(state.language) else null,
                            onReset = { actions.onIntCommit(F.AOD_KITS_Y, 0) },
                            onPreview = { v -> actions.onIntPreview(F.AOD_KITS_Y, sliderToAodKitsY(v)) },
                            onCommit = { v -> actions.onIntCommit(F.AOD_KITS_Y, sliderToAodKitsY(v)) },
                        )
                    }
                    if (item.key == F.CLIPBOARD_WHITELIST && checked) {
                        val pick = t.features[PICK_CLIPBOARD]
                        ListItem(
                            onClick = { actions.onPickClipboardApps() },
                            enabled = state.connected != false,
                            supportingContent = pick?.summary?.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
                            leadingContent = { Icon(item.icon, null, tint = section.color) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            content = { Text((pick?.title ?: "") + " (${state.clipboardApps})") }
                        )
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
    val scheme = MaterialTheme.colorScheme
    ElevatedCard(containerMod.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(scheme.onSurfaceVariant.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Info, null, Modifier.size(24.dp), tint = scheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(unsupportedSectionTitle(items.size, state.language), style = MaterialTheme.typography.titleMedium)
                Text(unsupportedSectionSummary(state.language), style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant)
            }
            Icon(Icons.Rounded.ExpandMore, null, Modifier.rotate(turn))
        }
        AnimatedVisibility(open, enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()) {
            Column {
                items.forEach { item ->
                    val line = t.features[item.key]
                    ListItem(
                        onClick = {},
                        enabled = false,
                        supportingContent = { Text(unsupportedReasonText(state.unsupportedReasons[item.key], state.language)) },
                        leadingContent = { Icon(item.icon, null, tint = scheme.onSurfaceVariant) },
                        trailingContent = { Switch(checked = false, onCheckedChange = null, enabled = false) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        content = { Text(line?.title ?: item.key) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsPage(state: UiState, t: Texts, actions: Actions, containerMod: Modifier) {
    Column(containerMod) {
        Title(t.groupLook)
        ElevatedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            MenuRow(Icons.Rounded.Language, t.language, state.language.label, AppLanguage.entries.map { it.label }) {
                actions.onLanguage(AppLanguage.entries[it])
            }
            val themes = listOf(t.themeSystem, t.themeLight, t.themeDark)
            val themeIdx = state.look.theme.coerceIn(0, themes.lastIndex)
            val themeIcon = when (themeIdx) { 1 -> Icons.Rounded.LightMode; 2 -> Icons.Rounded.DarkMode; else -> Icons.Rounded.BrightnessAuto }
            MenuRow(themeIcon, t.theme, themes[themeIdx], themes) { actions.onLook(state.look.copy(theme = it)) }
            SwitchRow(Icons.Rounded.Palette, t.hyperStyle, t.hyperStyleSummary, state.look.hyper) { actions.onLook(state.look.copy(hyper = it)) }
        }
        Title(t.groupApp)
        ElevatedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            ListItem(
                onClick = actions.onLsposed,
                supportingContent = { Text(t.openLsposedSummary) },
                leadingContent = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                content = { Text(t.openLsposed) }
            )
            // Enabling asks first; disabling takes effect at once.
            var confirmHide by remember { mutableStateOf(false) }
            SwitchRow(Icons.Rounded.VisibilityOff, t.hideIcon, t.hideIconSummary, state.iconHidden) {
                if (it) confirmHide = true else actions.onHideIcon(false)
            }
            if (confirmHide) {
                AlertDialog(onDismissRequest = { confirmHide = false },
                    title = { Text(t.hideIconTitle) }, text = { Text(t.hideIconMessage) },
                    confirmButton = { TextButton(onClick = { confirmHide = false; actions.onHideIcon(true) }) { Text(t.hide) } },
                    dismissButton = { TextButton(onClick = { confirmHide = false }) { Text(t.cancel) } })
            }
            ListItem(
                onClick = {},
                supportingContent = { Text(t.aboutSummary(BuildConfig.VERSION_NAME)) },
                leadingContent = { Icon(Icons.Rounded.Info, null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                content = { Text(t.about) }
            )
        }
    }
}

@Composable
private fun Title(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 28.dp, top = 16.dp, bottom = 4.dp))
}

@Composable
private fun SwitchRow(icon: ImageVector, title: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        onClick = { onChange(!checked) },
        supportingContent = { Text(summary) },
        leadingContent = { Icon(icon, null) },
        trailingContent = { Switch(checked, onChange) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        content = { Text(title) }
    )
}

@Composable
private fun MenuRow(icon: ImageVector, title: String, value: String, options: List<String>, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(
            onClick = { open = true },
            supportingContent = { Text(value) },
            leadingContent = { Icon(icon, null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            content = { Text(title) }
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { index, option ->
                DropdownMenuItem(text = { Text(option) }, onClick = { open = false; onSelect(index) })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MaterialPositionSlider(
    title: String,
    summary: String?,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    enabled: Boolean,
    resetLabel: String? = null,
    onReset: (() -> Unit)? = null,
    onPreview: (Float) -> Unit,
    onCommit: (Float) -> Unit,
) {
    val safeValue = value.coerceIn(valueRange.start, valueRange.endInclusive)
    val sliderState = rememberSliderState(safeValue, steps.coerceAtLeast(0), valueRange)
    val latestRef = remember { floatArrayOf(safeValue) }
    SideEffect { latestRef[0] = safeValue }
    LaunchedEffect(safeValue) {
        if (kotlin.math.abs(sliderState.value - safeValue) > 0.01f) {
            sliderState.value = safeValue
        }
    }
    Column(Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, top = 4.dp, bottom = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (summary != null) {
                    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (resetLabel != null && onReset != null) {
                TextButton(onClick = onReset, enabled = enabled) { Text(resetLabel) }
            }
            Text(valueLabel, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(
            state = sliderState,
            enabled = enabled,
            onValueChange = {
                if (enabled) {
                    val clamped = it.coerceIn(valueRange.start, valueRange.endInclusive)
                    sliderState.value = clamped
                    latestRef[0] = clamped
                    onPreview(clamped)
                }
            },
            onValueChangeFinished = { if (enabled) onCommit(latestRef[0]) },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MaterialChoiceDialog(dialog: ChoiceDialogState?, t: Texts, actions: Actions) {
    if (dialog == null) return
    val count = minOf(dialog.values.size, dialog.labels.size)
    AlertDialog(
        onDismissRequest = actions.onDismissChoice,
        title = { Text(dialog.title) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                items(count, key = { dialog.values[it] }) { index ->
                    val value = dialog.values[index]
                    Row(
                        Modifier.fillMaxWidth().clickable { actions.onSelectChoice(dialog.switchKey, value) }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = value == dialog.selectedValue, onClick = { actions.onSelectChoice(dialog.switchKey, value) })
                        Spacer(Modifier.width(8.dp))
                        Text(dialog.labels[index])
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = actions.onDismissChoice) { Text(t.cancel) } }
    )
}

@Composable
private fun MaterialClipboardDialog(dialog: ClipboardDialogState?, t: Texts, actions: Actions) {
    if (dialog == null) return
    val context = LocalContext.current
    var draft by remember(dialog) { mutableStateOf(dialog.selected) }
    AlertDialog(
        onDismissRequest = actions.onDismissClipboard,
        title = { Text(dialog.title) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                items(dialog.apps, key = { it.packageName }) { app ->
                    val checked = app.packageName in draft
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            draft = if (checked) draft - app.packageName else draft + app.packageName
                        }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { on ->
                            draft = if (on) draft + app.packageName else draft - app.packageName
                        })
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(app.label, style = MaterialTheme.typography.bodyLarge)
                            Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { actions.onSaveClipboardApps(draft) }) { Text(context.getString(android.R.string.ok)) } },
        dismissButton = { TextButton(onClick = actions.onDismissClipboard) { Text(t.cancel) } }
    )
}
