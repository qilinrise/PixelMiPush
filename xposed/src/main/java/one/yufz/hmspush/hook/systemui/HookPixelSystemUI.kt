package one.yufz.hmspush.hook.systemui

import android.os.Build
import android.service.notification.StatusBarNotification
import com.neko7ina.pixelmipush.api.ModuleContract as Api
import one.yufz.hmspush.hook.XLog
import one.yufz.hmspush.hook.modern.ModuleControlRuntime
import one.yufz.xposed.findClass
import one.yufz.xposed.hookMethod
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pixel Android 16-specific QQ conversation badge adaptation.
 *
 * Conversation notifications natively show the contact avatar with the
 * app small icon as a badge; for MiPush proxy notifications SystemUI does
 * not pick the small-icon badge on its own, so force the icon type for
 * QQ push notifications only. Avatar size and layout stay at the system
 * default.
 */
class HookPixelSystemUI {
    companion object {
        private const val TAG = "HookPixelSystemUI"
        private const val ICON_TYPE_SMALL_ICON = 0
    }

    private val loggedQqBadgeOverride = AtomicBoolean(false)

    fun hook(classLoader: ClassLoader): Int {
        if (Build.VERSION.SDK_INT < 36) return 0
        var installed = 0
        try {
            val providerClass = classLoader.findClass(
                "com.android.systemui.statusbar.notification.row.icon." +
                    "NotificationRowIconViewInflaterFactory\$createIconProvider\$2"
            )
            providerClass.hookMethod("getIconType") {
                doBefore {
                    val sbn = findStatusBarNotification(thisObject)
                    // Proxy notifications may be posted by the push
                    // framework itself; the target app is then only
                    // in the target_package extra.
                    val targetPackage = runCatching {
                        sbn?.notification?.extras?.getString("target_package")
                    }.getOrNull()
                    if (ModuleControlRuntime.enabled(Api.QQ_BADGE) &&
                        (sbn?.packageName == Api.QQ_PACKAGE ||
                            targetPackage == Api.QQ_PACKAGE) &&
                        sbn?.tag == Api.QQ_NOTIFICATION_TAG
                    ) {
                        result = ICON_TYPE_SMALL_ICON
                        if (loggedQqBadgeOverride.compareAndSet(false, true)) {
                            XLog.d(
                                TAG,
                                "Using QQ small icon via Pixel NotificationIconProvider.getIconType"
                            )
                        }
                    }
                }
            }
            installed = installed or Api.BADGE_INSTALLED
            XLog.d(TAG, "Installed Pixel Android 16 NotificationIconProvider.getIconType hook")
        } catch (t: Throwable) {
            // This class is Pixel/SystemUI-build-specific. Never destabilize SystemUI on mismatch.
            XLog.e(TAG, "Unable to install Pixel Android 16 notification icon hook", t)
        }
        return installed
    }

    private fun findStatusBarNotification(provider: Any): StatusBarNotification? {
        return provider.javaClass.declaredFields.firstNotNullOfOrNull { field ->
            if (!StatusBarNotification::class.java.isAssignableFrom(field.type)) {
                null
            } else {
                try {
                    field.isAccessible = true
                    field.get(provider) as? StatusBarNotification
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }
}
