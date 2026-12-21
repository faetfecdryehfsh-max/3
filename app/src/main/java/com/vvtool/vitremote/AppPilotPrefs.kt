package com.vvtool.vitremote

import android.content.Context

/**
 * Each AppPilot feature has its own package selection. These values are stored
 * locally on this device and are not shared between the three features.
 *
 * UNRESTRICTED BUILD: package targets are advisory, not gating. A blank target means
 * "whatever app is in the foreground".
 */
object AppPilotPrefs {
    const val DEFAULT_ACCESSIBILITY_DISCLOSURE = "vitRemote uses Android Accessibility to detect the selected app, read accessible on-screen labels and controls, and carry out commands explicitly sent by the device owner through AppPilot or the original remote-control connection. Screen content may be shared with the connected administrator when screen sharing is enabled. Do not use this app to access accounts or information without the device owner's knowledge and permission. You can turn Accessibility off at any time in Android Settings."
    private const val FILE = "apppilot_settings"
    private const val DETECT = "detect_target_package"
    private const val AUTOMATION = "automation_target_package"
    private const val REMOTE = "remote_target_package"
    private const val PHYSICAL_BLOCK = "physical_block_target_package"
    private const val FORM_TARGET = "form_target_package"
    private const val ACCESSIBILITY_TARGET = "accessibility_target_package"
    private const val FEATURE8_TARGET = "feature8_target_package"
    private const val FEATURE9_TARGET = "feature9_target_package"
    private const val FEATURE_PREFIX = "feature_enabled_"
    private const val PHYSICAL_BLOCK_ENABLED = "physical_block_enabled"
    private const val PHYSICAL_BLOCK_RECOVERY = "physical_block_recovery_override"
    private const val WEBSITE_PREFIX = "website_override_"
    private const val KIOSK_ENABLED = "kiosk_protection_enabled"
    private const val KIOSK_TARGET = "kiosk_target_package"
    private const val ACCESSIBILITY_DISCLOSURE = "accessibility_disclosure"
    private const val FEATURE1_KEYWORDS = "feature1_protected_keywords"
    private const val FEATURE1_KEYWORD_PROTECTION = "feature1_keyword_protection"

    fun detectionTarget(context: Context): String = get(context, DETECT)
    fun automationTarget(context: Context): String = get(context, AUTOMATION)
    fun remoteTarget(context: Context): String = get(context, REMOTE)
    fun physicalBlockTarget(context: Context): String = get(context, PHYSICAL_BLOCK)
    fun formTarget(context: Context): String = get(context, FORM_TARGET)
    fun accessibilityTarget(context: Context): String = get(context, ACCESSIBILITY_TARGET)
    fun setAccessibilityTarget(context: Context, value: String) = put(context, ACCESSIBILITY_TARGET, value)
    fun feature8Target(context: Context): String = get(context, FEATURE8_TARGET)
    fun setFeature8Target(context: Context, value: String) = put(context, FEATURE8_TARGET, value)
    fun feature9Target(context: Context): String = get(context, FEATURE9_TARGET)
    fun setFeature9Target(context: Context, value: String) = put(context, FEATURE9_TARGET, value)
    fun featureEnabled(context: Context, feature: Int, defaultValue: Boolean = true): Boolean = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(FEATURE_PREFIX + feature, defaultValue)
    fun setFeatureEnabled(context: Context, feature: Int, enabled: Boolean) { context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(FEATURE_PREFIX + feature, enabled).apply() }
    fun kioskTarget(context: Context): String = get(context, KIOSK_TARGET)
    fun accessibilityDisclosure(context: Context): String = get(context, ACCESSIBILITY_DISCLOSURE).ifBlank { DEFAULT_ACCESSIBILITY_DISCLOSURE }
    fun setAccessibilityDisclosure(context: Context, value: String) = put(context, ACCESSIBILITY_DISCLOSURE, value)

    /** Feature 1 keyword closure is now opt-in. Default OFF = the WebView never closes itself. */
    fun feature1KeywordProtectionEnabled(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(FEATURE1_KEYWORD_PROTECTION, false)
    fun setFeature1KeywordProtectionEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(FEATURE1_KEYWORD_PROTECTION, enabled).apply()
    }

    fun feature1ProtectedKeywords(context: Context): Set<String> = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        .getStringSet(FEATURE1_KEYWORDS, emptySet())?.map { it.trim().lowercase() }?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    fun setFeature1ProtectedKeywords(context: Context, values: Collection<String>) {
        val clean = values.map { it.trim().lowercase() }.filter { it.length in 2..80 }.toSet()
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putStringSet(FEATURE1_KEYWORDS, clean).apply()
    }
    fun setKioskTarget(context: Context, value: String) = put(context, KIOSK_TARGET, value)
    fun kioskProtectionEnabled(context: Context): Boolean = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KIOSK_ENABLED, false)
    fun setKioskProtectionEnabled(context: Context, enabled: Boolean) { context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KIOSK_ENABLED, enabled).apply() }
    fun physicalBlockEnabled(context: Context): Boolean = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(PHYSICAL_BLOCK_ENABLED, false)
    fun physicalBlockRecoveryOverride(context: Context): Boolean = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(PHYSICAL_BLOCK_RECOVERY, false)
    fun websiteOverride(context: Context, packageName: String): String = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(WEBSITE_PREFIX + packageName, "") ?: ""
    fun setWebsiteOverride(context: Context, packageName: String, url: String) { context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(WEBSITE_PREFIX + packageName, url).apply() }
    fun clearWebsiteOverride(context: Context, packageName: String) { context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().remove(WEBSITE_PREFIX + packageName).apply() }

    fun setDetectionTarget(context: Context, value: String) = put(context, DETECT, value)
    fun setAutomationTarget(context: Context, value: String) = put(context, AUTOMATION, value)
    fun setRemoteTarget(context: Context, value: String) = put(context, REMOTE, value)
    fun setPhysicalBlockTarget(context: Context, value: String) = put(context, PHYSICAL_BLOCK, value)
    fun setFormTarget(context: Context, value: String) = put(context, FORM_TARGET, value)
    fun setPhysicalBlockEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(PHYSICAL_BLOCK_ENABLED, enabled)
            .putBoolean(PHYSICAL_BLOCK_RECOVERY, false)
            .apply()
    }
    fun setPhysicalBlockRecoveryOff(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(PHYSICAL_BLOCK_ENABLED, false)
            .putBoolean(PHYSICAL_BLOCK_RECOVERY, true)
            .apply()
    }
    fun clearPhysicalBlockRecoveryOverride(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(PHYSICAL_BLOCK_RECOVERY, false).apply()
    }

    // Backward-compatible alias for older callers.
    fun target(context: Context): String = detectionTarget(context)
    fun setTarget(context: Context, value: String) = setDetectionTarget(context, value)

    private fun get(context: Context, key: String): String =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(key, "") ?: ""

    private fun put(context: Context, key: String, value: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(key, value).apply()
    }
}