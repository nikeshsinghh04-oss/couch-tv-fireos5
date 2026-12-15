package dev.nik.tvupdater

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Presses Install (and then Done) on Android's install screen, only while this updater's own install
 * session is waiting (SystemInstall.confirmUntil, at most 5 minutes) and only in the system package
 * installer (accessibility_confirm.xml limits it to that app). Off unless switched on.
 */
class ConfirmService : AccessibilityService() {
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (System.currentTimeMillis() > SystemInstall.confirmUntil) return
        val root = rootInActiveWindow ?: return
        try {
            if (!INSTALLERS.contains(root.packageName?.toString())) return
            for (id in IDS) {
                val n = root.findAccessibilityNodeInfosByViewId("${root.packageName}:id/$id").firstOrNull { it.isEnabled && it.isVisibleToUser }
                if (n != null) { n.performAction(AccessibilityNodeInfo.ACTION_CLICK); return }
            }
        } finally { root.recycle() }
    }

    override fun onInterrupt() {}

    companion object {
        val INSTALLERS = setOf("com.android.packageinstaller", "com.google.android.packageinstaller")
        // "Next" on long permission lists, then "Install"/"Update" (both ok_button), then "Done"; never cancel_button
        val IDS = listOf("ok_button", "done_button")

        fun enabled(c: android.content.Context): Boolean =
            (android.provider.Settings.Secure.getString(c.contentResolver, "enabled_accessibility_services") ?: "")
                .contains("${c.packageName}/") && (android.provider.Settings.Secure.getString(c.contentResolver, "enabled_accessibility_services") ?: "").contains("ConfirmService")
    }
}
