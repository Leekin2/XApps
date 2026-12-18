package io.github.leekin2.xgoogle.migration
import android.content.Context
import io.github.leekin2.xgoogle.FeatureConfig
import io.github.leekin2.xgoogle.FeaturePolicy

/** Feature switches shared by the XGoogle settings and migrated hooks. */
internal object LspConfig {
    fun isEnabled(key: String): Boolean = runCatching { FeatureConfig.enabled(key) }.getOrDefault(false)
    fun isEnabled(context: Context?, key: String): Boolean =
        runCatching { FeatureConfig.enabled(context, key) }.getOrDefault(false)
    fun isAssistantNativeCircleEnabledXposed(): Boolean = isEnabled(FeaturePolicy.NAVIGATION)
    fun isOkGoogleHotwordCompatibilityEnabledXposed(): Boolean = isEnabled(FeaturePolicy.HEY_GOOGLE)
    fun isGmsRegionRestrictionBypassEnabledXposed(): Boolean = isEnabled(FeaturePolicy.GMS)
}
