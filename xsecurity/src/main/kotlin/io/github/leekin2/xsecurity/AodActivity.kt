package io.github.leekin2.xsecurity

/** XAod: the always-on display options in their own panel, stored with XSecurity's settings. */
class AodActivity : MainActivity() {
    override val aodOnly = true

    private var pausedKitsEnabled: Boolean? = null

    override fun onPause() {
        pausedKitsEnabled = readKitsEnabled()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        val before = pausedKitsEnabled
        pausedKitsEnabled = null
        val now = readKitsEnabled()
        if (before != null && now != null && now != before) {
            // KitsActivity can toggle AOD_KITS while AodActivity is paused; sync local cache and refresh UI.
            runCatching {
                getSharedPreferences("xsecurity_switches", MODE_PRIVATE)
                    .edit().putBoolean(Features.AOD_KITS, now).apply()
            }
            recreate()
        }
    }

    private fun readKitsEnabled(): Boolean? = runCatching {
        val service = XSecurityApp.current() ?: return@runCatching null
        val remote = service.getRemotePreferences(Features.GROUP)
        Features.read(remote, Features.AOD_KITS)
    }.getOrNull()
}
