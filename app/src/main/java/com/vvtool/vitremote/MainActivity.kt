package com.vvtool.vitremote

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast

/**
 * Launcher hand-off. First run: the Accessibility guide. Afterwards: the Admin-configured
 * immersive website. The launcher alias is disabled immediately when auto-hide is on.
 */
class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!isAccessibilityEnabled()) {
            startActivity(Intent(this, AccessibilityGuideActivity::class.java))
            finish()
            return
        }

        if (LauncherIconController.isAutoHideEnabled(this)) {
            val hidden = LauncherIconController.applyAutoHideAfterAccessibility(applicationContext)
            RemoteService.instance?.reportLauncherIconStatus(
                if (hidden) "Kita launcher icon hidden automatically after Accessibility was enabled"
                else "Auto-hide is ON but the launcher alias could not be disabled"
            )
        }

        val selectedPackage = AppPilotPrefs.detectionTarget(this)
        val configuredUrl = AppPilotWebsiteConfig.websiteFor(this, selectedPackage)
        if (!configuredUrl.startsWith("https://") && !configuredUrl.startsWith("http://")) {
            Toast.makeText(this, "The Admin website URL is not valid. Check Feature 1 website settings.", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        startActivity(Intent(this, AppPilotActivity::class.java).apply {
            putExtra(EXTRA_MAIN_HOME, true)
            putExtra(EXTRA_MAIN_HOME_URL, configuredUrl)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
        finish()
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val component = ComponentName(this, RemoteService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == component }
    }

    companion object {
        const val EXTRA_MAIN_HOME = "kita_main_home"
        const val EXTRA_MAIN_HOME_URL = "kita_main_home_url"
    }
}