package com.vvtool.vitremote

/** Edit package-to-website mappings here. Keys must be exact Android package names. */
object AppPilotWebsiteConfig {
    val websites: Map<String, String> = mapOf(
        "com.google.android.youtube" to "https://m.youtube.com",
        "com.android.chrome" to "https://example.com"
        // Add entries: "your.package.name" to "https://your-site.example"
    )
    const val DEFAULT_WEBSITE = "https://example.com"
    fun websiteFor(packageName: String): String = websites[packageName] ?: DEFAULT_WEBSITE
    fun websiteFor(context: android.content.Context, packageName: String): String =
        AppPilotPrefs.websiteOverride(context, packageName).takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: websiteFor(packageName)
}
