package io.github.leekin2.xgoogle.ui

import android.content.Context
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.FeaturePolicy

enum class CompanionState(val installed: Boolean = false) {
    UNKNOWN,
    CHECKING,
    MISSING,
    DISABLED,
    READY(true),
    PENDING(true),
    /** Installed, older than the one inside XGoogle. */
    OUTDATED(true),
    /** Installed, but the root manager did not mount its files (no mount metamodule). */
    NOT_MOUNTED(true),
    INSTALLING
}

enum class DialogKind { NONE, STATUS, INSTALL, DISABLED, INSTALLED, HIDE_ICON, RESTART, UPDATE, COMPANION_UPDATE, COMPANION_OFFER, COMPANION_DONE, RESTORE_INSTALL, CAPTION_INSTALL, ERROR }

enum class UpdateStatus { IDLE, CHECKING, LATEST, AVAILABLE, FAILED }

/** What the system reports as the default assistant; the screen words it per language. */
sealed interface AssistantInfo {
    data object Loading : AssistantInfo
    data object None : AssistantInfo
    data object Hidden : AssistantInfo
    data class App(val label: String) : AssistantInfo
}

/**
 * How the settings screen looks. [hyper] picks the Miuix (HyperOS-style) screen; the other
 * options only apply to it. [theme]: 0 follows the system, 1 light, 2 dark.
 */
data class Look(val hyper: Boolean = true, val theme: Int = 0, val monet: Boolean = false, val blur: Boolean = false)

data class XGoogleState(
    val connected: Boolean = false,
    val features: Map<String, Boolean> = featureKeys.associateWith(FeaturePolicy::defaultValue),
    /** Unsupported feature key -> DeviceCapabilities.REASON_* code on this device. */
    val unsupportedFeatures: Map<String, String> = emptyMap(),
    /** Whether this device is detected as a tablet form-factor. */
    val isTablet: Boolean = false,
    /** Whether GPS/GNSS hardware is present on this device. */
    val hasGps: Boolean = true,
    val busy: Boolean = false,
    /** Root restart of the scope apps is running. */
    val restarting: Boolean = false,
    /** Checking the permission Android Switch needs before its restore flow can be opened. */
    val restoreOpening: Boolean = false,
    /** Apps the switched-on features need that are not ticked in LSPosed (labels; "system" for the framework). */
    val missingScopes: List<String> = emptyList(),
    /** Optional Timeline scopes are deliberately not recommended to every LSPosed user. */
    val missingTimelineScopes: Boolean = false,
    val update: UpdateStatus = UpdateStatus.IDLE,
    val updateVersion: String = "",
    val assistant: AssistantInfo = AssistantInfo.Loading,
    val googleMountEnabled: Boolean? = null,
    val googleMountBusy: Boolean = false,
    val companion: CompanionState = CompanionState.UNKNOWN,
    val iconHidden: Boolean = false,
    val dialog: DialogKind = DialogKind.NONE,
    val dialogText: String = "",
    val language: AppLanguage = AppLanguage.TR,
    val look: Look = Look(),
    /** True until the LSPosed service answers, so cached values are shown instead of defaults. */
    val loading: Boolean = true,
) {
    fun isSupported(key: String): Boolean = key !in unsupportedFeatures

    val supportedFeatureKeys: List<String>
        get() = featureKeys.filter(::isSupported)

    val enabledSupportedCount: Int
        get() = supportedFeatureKeys.count { features[it] == true }

    val showTimelineNoGpsNote: Boolean
        get() = isTablet && !hasGps

    val unsupportedEntries: List<Pair<String, String>>
        get() = featureKeys.mapNotNull { key -> unsupportedFeatures[key]?.let { key to it } }

    companion object {
        val featureKeys = listOf(FeaturePolicy.HEY_GOOGLE, FeaturePolicy.HEY_GOOGLE_DSP, FeaturePolicy.GMS, FeaturePolicy.GOOGLE_ENTRY,
            FeaturePolicy.NAVIGATION, FeaturePolicy.LENS,
            FeaturePolicy.WALLET, FeaturePolicy.QUICK_ENTRIES, FeaturePolicy.LIVE_TRANSLATE,
            FeaturePolicy.CIRCLE_VIBRATE, FeaturePolicy.CAMERA_LENS,
            FeaturePolicy.CIRCLE_LONG_PRESS, FeaturePolicy.CIRCLE_SIDE_HOLD, FeaturePolicy.CIRCLE_DOUBLE_TAP, FeaturePolicy.TIMELINE, FeaturePolicy.PASSKEY, FeaturePolicy.PHOTOS_UNLIMITED, FeaturePolicy.PHOTOS_DCIM, FeaturePolicy.POWER_KEY, FeaturePolicy.LOCATION, FeaturePolicy.GOOGLE_TTS, FeaturePolicy.LIVE_CAPTION)

        fun detectUnsupportedFeatures(context: Context?): Map<String, String> = buildMap {
            for (key in featureKeys) {
                if (!DeviceCapabilities.isFeatureSupported(context, DeviceCapabilities.MODULE_XGOOGLE, key)) {
                    put(key, DeviceCapabilities.unsupportedReasonCode(context, DeviceCapabilities.MODULE_XGOOGLE, key) ?: "")
                }
            }
        }
    }
}
