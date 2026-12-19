package com.jev.probe.capture

import android.content.Context
import android.provider.Settings

/**
 * Jev ships exactly one accessibility service
 * (`com.jev.probe.capture.ChatCaptureService`). 1.5.0 briefly installed a second,
 * disguised component under a Google system class name; 1.5.1 removed it — it
 * does not restore WeChat's node tree on current builds, and impersonating a
 * system component is the kind of declaration an app scanner is entitled to
 * distrust.
 *
 * This object reads `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` (a
 * colon-separated list of flattened ComponentNames) so the home screen can say
 * whether the service is really on. Pure string handling, unit-tested without
 * Android; the [isEnabled] overload just reads the system setting.
 */
object A11yServices {

    /** The service class as declared in the manifest; asserted against it in tests. */
    const val CLASS = "com.jev.probe.capture.ChatCaptureService"

    /** The flattened component name, as the platform stores it. */
    fun component(packageName: String): String = "$packageName/$CLASS"

    fun isEnabled(enabledServices: String?, packageName: String): Boolean =
        component(packageName).lowercase() in parse(enabledServices)

    /** Reads the live system setting; use from UI code. */
    fun isEnabled(context: Context): Boolean = isEnabled(
        Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
        context.packageName)

    /** One sentence about what that means, for the home screen. */
    fun summary(enabled: Boolean): String = if (enabled) {
        "无障碍服务已开启。如果微信仍提示「由于应用限制该页面无法截屏」，见下面的三步排查。"
    } else {
        "无障碍服务没开：Jev 读不到聊天文字，也不会影响微信截屏。"
    }

    internal fun parse(enabledServices: String?): Set<String> =
        enabledServices.orEmpty().split(':').mapNotNull { normalize(it) }.toSet()

    /** `pkg/.Cls` or `pkg/full.Cls`, any case → `pkg/full.cls` (lowercase). */
    internal fun normalize(entry: String): String? {
        val trimmed = entry.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash == trimmed.length - 1) return null
        val pkg = trimmed.substring(0, slash).lowercase()
        val rawClass = trimmed.substring(slash + 1)
        val cls = if (rawClass.startsWith(".")) pkg + rawClass else rawClass
        return "$pkg/${cls.lowercase()}"
    }
}
