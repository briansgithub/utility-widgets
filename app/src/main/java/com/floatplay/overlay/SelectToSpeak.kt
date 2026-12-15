package com.floatplay.overlay

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/** Where Select to Speak shortcut and service settings live. */
interface SelectToSpeakStore {
    fun secureString(key: String): String?
    fun putSecureString(key: String, value: String): Boolean
}

/**
 * Toggles Android's Select to Speak accessibility service and its Accessibility button shortcut
 * without disturbing any other enabled accessibility services or shortcut targets.
 */
class SelectToSpeakController(
    private val store: SelectToSpeakStore,
    private val targetComponent: String = SelectToSpeak.DEFAULT_COMPONENT,
) {
    fun isActive(): Boolean {
        val accessibilityOn = safeRead(SelectToSpeak.ACCESSIBILITY_ENABLED) == "1"
        if (!accessibilityOn) return false
        val serviceEnabled = parseEntries(safeRead(SelectToSpeak.ENABLED_SERVICES))
            .any { matchesComponent(it, targetComponent) }
        if (!serviceEnabled) return false
        return SelectToSpeak.SHORTCUT_KEYS.any { key ->
            parseEntries(safeRead(key)).any { matchesComponent(it, targetComponent) }
        }
    }

    fun toggle(): Boolean? {
        val next = !isActive()
        return if (setActive(next)) next else null
    }

    fun setActive(active: Boolean): Boolean = try {
        if (active) enableServiceAndShortcut() else disableAll()
    } catch (_: SecurityException) {
        false
    }

    private fun enableServiceAndShortcut(): Boolean {
        val services = parseEntries(store.secureString(SelectToSpeak.ENABLED_SERVICES))
        if (services.none { matchesComponent(it, targetComponent) }) {
            val updatedServices = (services + targetComponent).joinToString(":")
            if (!store.putSecureString(SelectToSpeak.ENABLED_SERVICES, updatedServices)) return false
        }
        if (store.secureString(SelectToSpeak.ACCESSIBILITY_ENABLED) != "1") {
            if (!store.putSecureString(SelectToSpeak.ACCESSIBILITY_ENABLED, "1")) return false
        }
        val buttons = parseEntries(store.secureString(SelectToSpeak.BUTTON_TARGETS))
        if (buttons.none { matchesComponent(it, targetComponent) }) {
            val updatedButtons = (buttons + targetComponent).joinToString(":")
            if (!store.putSecureString(SelectToSpeak.BUTTON_TARGETS, updatedButtons)) return false
        }
        return true
    }

    private fun disableAll(): Boolean {
        var success = true
        for (key in SelectToSpeak.STATE_KEYS) {
            val raw = try {
                store.secureString(key)
            } catch (_: SecurityException) {
                // Hidden shortcut keys such as accessibility_qs_targets are unreadable on Android S+.
                if (key in SelectToSpeak.REQUIRED_KEYS) return false
                continue
            }
            val current = parseEntries(raw)
            val filtered = current.filterNot { matchesComponent(it, targetComponent) }
            if (filtered.size != current.size) {
                val written = try {
                    store.putSecureString(key, filtered.joinToString(":"))
                } catch (_: SecurityException) {
                    if (key in SelectToSpeak.REQUIRED_KEYS) return false
                    continue
                }
                if (!written) success = false
            }
        }
        return success
    }

    private fun safeRead(key: String): String? = try {
        store.secureString(key)
    } catch (_: SecurityException) {
        null
    }

    companion object {
        fun parseEntries(raw: String?): List<String> =
            raw.orEmpty().split(':').map { it.trim() }.filter { it.isNotEmpty() }

        fun matchesComponent(entry: String, target: String): Boolean {
            val left = normalizeComponent(entry) ?: return false
            val right = normalizeComponent(target) ?: return false
            return left == right
        }

        private fun normalizeComponent(raw: String): Pair<String, String>? {
            val trimmed = raw.trim()
            val slash = trimmed.indexOf('/')
            if (slash <= 0 || slash == trimmed.lastIndex) return null
            val pkg = trimmed.substring(0, slash)
            val clsRaw = trimmed.substring(slash + 1)
            val cls = if (clsRaw.startsWith(".")) "$pkg$clsRaw" else clsRaw
            return pkg to cls
        }
    }
}

/** Access to Android's Select to Speak shortcut toggle (requires WRITE_SECURE_SETTINGS). */
object SelectToSpeak {
    const val DEFAULT_PACKAGE = "com.google.android.marvin.talkback"
    const val DEFAULT_CLASS = "com.google.android.accessibility.selecttospeak.SelectToSpeakService"
    const val DEFAULT_COMPONENT = "$DEFAULT_PACKAGE/$DEFAULT_CLASS"

    const val ACCESSIBILITY_ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED
    const val BUTTON_TARGETS = "accessibility_button_targets"
    const val SHORTCUT_TARGETS = "accessibility_shortcut_target_service"
    const val GESTURE_TARGETS = "accessibility_gesture_targets"
    const val QS_TARGETS = "accessibility_qs_targets"
    const val ENABLED_SERVICES = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES

    val REQUIRED_KEYS = setOf(ENABLED_SERVICES, BUTTON_TARGETS)

    val SHORTCUT_KEYS = listOf(
        BUTTON_TARGETS,
        SHORTCUT_TARGETS,
        GESTURE_TARGETS,
        QS_TARGETS,
    )

    val STATE_KEYS = listOf(
        BUTTON_TARGETS,
        ENABLED_SERVICES,
        SHORTCUT_TARGETS,
        GESTURE_TARGETS,
        QS_TARGETS,
    )

    val OBSERVED_KEYS = listOf(
        BUTTON_TARGETS,
        ENABLED_SERVICES,
        SHORTCUT_TARGETS,
        ACCESSIBILITY_ENABLED,
    )

    fun available(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun resolveComponent(context: Context): String? {
        val manager = context.getSystemService(AccessibilityManager::class.java)
        val installed = manager?.installedAccessibilityServiceList.orEmpty()
        val matched = installed.firstOrNull { info ->
            val serviceInfo = info.resolveInfo?.serviceInfo ?: return@firstOrNull false
            serviceInfo.name == DEFAULT_CLASS ||
                serviceInfo.name.endsWith(".SelectToSpeakService")
        }
        if (matched != null) {
            val serviceInfo = matched.resolveInfo.serviceInfo
            return ComponentName(serviceInfo.packageName, serviceInfo.name).flattenToString()
        }
        return if (isDefaultInstalled(context)) DEFAULT_COMPONENT else null
    }

    private fun isDefaultInstalled(context: Context): Boolean = try {
        context.packageManager.getServiceInfo(ComponentName(DEFAULT_PACKAGE, DEFAULT_CLASS), 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun isInstalled(context: Context): Boolean = resolveComponent(context) != null

    fun controller(context: Context): SelectToSpeakController? {
        val component = resolveComponent(context) ?: return null
        return SelectToSpeakController(SystemStore(context.applicationContext), component)
    }

    fun isActive(context: Context): Boolean = controller(context)?.isActive() ?: false

    fun toggle(context: Context): Boolean? {
        if (!available(context)) return null
        return controller(context)?.toggle()
    }

    private class SystemStore(private val context: Context) : SelectToSpeakStore {
        override fun secureString(key: String): String? =
            Settings.Secure.getString(context.contentResolver, key)

        override fun putSecureString(key: String, value: String): Boolean =
            Settings.Secure.putString(context.contentResolver, key, value)
    }
}
