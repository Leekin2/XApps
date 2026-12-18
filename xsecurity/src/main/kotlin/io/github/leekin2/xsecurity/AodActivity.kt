package io.github.leekin2.xsecurity

/** XAod: the always-on display options in their own panel, stored with XSecurity's settings. */
class AodActivity : MainActivity() {
    override val aodOnly = true

    override fun refreshOnResume() {
        // KitsActivity can update AOD_KITS / AOD_KITS_Y while AodActivity is paused; sync
        // preferences first and recompute missing scopes against the fresh values.
        refreshAodState()
    }
}
