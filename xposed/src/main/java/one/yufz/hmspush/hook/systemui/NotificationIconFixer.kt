package one.yufz.hmspush.hook.systemui

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import one.yufz.hmspush.common.noticefix.NoticeIconFunc
import one.yufz.hmspush.hook.XLog
import one.yufz.xposed.getField
import one.yufz.xposed.setField
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * SystemUI-side notification icon pipeline, applied to every notification
 * at row inflation time. It is a functional reimplementation of NoticeFix
 * (https://github.com/xudazhu1/NoticeFix, AGPL-3.0; reimplemented from
 * scratch, no code or assets copied):
 *
 * - Apps flagged "do not handle" are skipped, except for proxy (push)
 *   notifications, which are always processed: those are posted by a
 *   push framework (opPkg differs from the target package), which
 *   includes notifications delivered through MiPush. Proxy
 *   notifications go through the exact same strategy pipeline as
 *   notifications an app posts itself, so the icon library takes
 *   over globally, QQ push included.
 * - When "skip grayscale" is on, only the automatic conversion is
 *   skipped for notifications whose icon already follows the grayscale
 *   specification. Explicit per-app assignments (custom icon, icon
 *   library) always win: most apps' small icons are already monochrome
 *   silhouettes, so vetoing the whole pipeline on grayscale would make
 *   custom and library icons unusable for exactly those apps.
 * - Otherwise the enabled strategies are tried in the user's order:
 *   the per-app custom icon, the icon library entry for the package,
 *   and the automatic conversion of a non-grayscale icon into a
 *   monochrome silhouette.
 *
 * Data comes from the framework app through its content provider (see
 * [NoticeFixData]); when it is unavailable the notification is left
 * exactly as it was. Everything is best-effort: any failure is logged
 * and must never break SystemUI.
 */
object NotificationIconFixer {
    private const val TAG = "NotificationIconFixer"

    /**
     * Packages whose replacement icon must be shown with its original
     * colours instead of the system's silhouette treatment.
     *
     * Android renders every notification small icon as a tinted
     * silhouette: the shade header applies an SRC_ATOP colour filter
     * (Notification.Builder.processSmallIconColor) and the status bar
     * applies a colour-matrix filter (StatusBarIconView), both of
     * which keep only the icon's alpha channel. A replacement bitmap
     * that is multicoloured or has an opaque background (a typical
     * picked app icon) degenerates into a solid blob under that
     * treatment, so replacing mSmallIcon alone is invisible. This is
     * the display half of NoticeFix's "show coloured icons" feature;
     * [HookSystemUI] consults this set to enable coloured display for
     * exactly the packages listed here (header tint skipped, status-bar
     * icon views tagged `icon_is_pre_L`). Single-colour silhouettes on
     * a transparent background are NOT listed: the native tinted
     * rendering is what they are designed for.
     */
    private val coloredDisplayPackages: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Last seen state of the Custom Notification Icon master switch,
     * refreshed from every snapshot [fix] loads. The display hooks
     * consult it through [isColoredDisplay], so turning the master
     * switch off stops the coloured-display treatment as well.
     */
    @Volatile
    private var masterEnabled = true

    fun isColoredDisplay(packageName: String?): Boolean =
        masterEnabled && packageName != null && coloredDisplayPackages.contains(packageName)

    private fun registerDisplayMode(packageName: String, bitmap: Bitmap) {
        val colored = needsColoredDisplay(bitmap)
        if (colored) {
            coloredDisplayPackages.add(packageName)
        } else {
            coloredDisplayPackages.remove(packageName)
        }
        XLog.d(TAG, "display mode for $packageName: ${if (colored) "colored" else "silhouette"}")
    }

    /**
     * A replacement bitmap needs coloured display when the silhouette
     * treatment would destroy it: either it is (nearly) fully opaque,
     * so tinting fills the whole square, or its opaque pixels use more
     * than one colour. A single-colour glyph on transparency renders
     * correctly as a tinted silhouette and returns false.
     */
    private fun needsColoredDisplay(bitmap: Bitmap): Boolean {
        val sample = if (bitmap.width > 64 || bitmap.height > 64) {
            Bitmap.createScaledBitmap(bitmap, 64, 64, true)
        } else {
            bitmap
        }
        val pixels = IntArray(sample.width * sample.height)
        sample.getPixels(pixels, 0, sample.width, 0, 0, sample.width, sample.height)
        var opaque = 0
        val colors = HashSet<Int>()
        for (pixel in pixels) {
            if (Color.alpha(pixel) > 128) {
                opaque++
                colors.add(
                    (Color.red(pixel) shr 4 shl 8) or (Color.green(pixel) shr 4 shl 4) or
                        (Color.blue(pixel) shr 4),
                )
                if (colors.size > 1) return true
            }
        }
        if (opaque == 0) return false
        return opaque.toDouble() / pixels.size > 0.98
    }

    fun fix(context: Context, sbn: StatusBarNotification) {
        try {
            fixInternal(context, sbn)
        } catch (t: Throwable) {
            XLog.e(TAG, "fix failed for ${sbn.packageName}", t)
        }
    }

    private fun fixInternal(context: Context, sbn: StatusBarNotification) {
        val postingPackage = sbn.packageName ?: return
        val notification = sbn.notification ?: return

        // Proxy notifications are posted by the push framework
        // (com.xiaomi.xmsf) on behalf of the target app, which the
        // framework names in the target_package extra. Every match
        // below (custom, library, coloured display, do-not-handle)
        // must use the target app, never the posting framework:
        // keying on the posting package made QQ push show the
        // framework's own icon and skip the library entirely.
        val targetPackage = runCatching {
            notification.extras?.getString("target_package")
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        val packageName = targetPackage ?: postingPackage

        // The framework's own notifications (test notification,
        // foreground service) keep their redesigned bell icon; the
        // icon library must not replace it with a Xiaomi logo entry.
        // Only notifications whose target is the framework itself
        // (or that carry no target at all) are exempt — a proxy
        // notification for QQ is not.
        if (packageName == "com.xiaomi.xmsf") return

        val snapshot = NoticeFixData.load(context)
        if (snapshot == null) {
            XLog.d(TAG, "no NoticeFix data (provider unavailable?) for $packageName, leaving icon untouched")
            return
        }
        masterEnabled = snapshot.masterEnabled
        if (!snapshot.masterEnabled) {
            XLog.d(TAG, "skip $packageName: custom notification icon master switch is off")
            return
        }
        val config = snapshot.config
        val custom = snapshot.customs[packageName]
        XLog.d(
            TAG,
            "check $packageName opPkg=${sbn.opPkg} custom=${custom != null} " +
                "customIcon=${custom?.iconBase64 != null} noHandle=${custom?.noHandle} " +
                "skipGrayscale=${config.skipGrayscale} funcs=${snapshot.funcs}",
        )

        // Do-not-handle apps are skipped — except their push (proxy)
        // notifications, which are always processed with the same
        // strategies as any other notification: the exemption covers
        // only notifications the app posts itself.
        val isProxy = packageName != postingPackage ||
            (sbn.opPkg != null && sbn.opPkg != packageName) ||
            sbn.tag?.startsWith("mipush_") == true
        if (custom?.noHandle == true && !isProxy) {
            XLog.d(TAG, "skip $packageName: flagged do-not-handle, not a proxy notice")
            return
        }

        // The framework's bundled QQ icon is deleted and never
        // enters the library. QQ's icon order is the user's custom
        // icon, then the subscription library, then QQ's own
        // notification icon (set at post time by the framework).
        // The AUTO strategy is skipped for QQ below so its own
        // icon is never converted to a monochrome silhouette.
        // Clear any stale coloured-display registration first; a
        // custom/library hit re-registers it, and on a miss the
        // final icon (QQ's own) is registered after the loop.
        val isQq = packageName == "com.tencent.mobileqq"
        if (isQq) coloredDisplayPackages.remove(packageName)

        val smallIcon = notification.smallIcon
        if (smallIcon == null) {
            XLog.d(TAG, "skip $packageName: notification has no small icon")
            return
        }

        // Icon resources belong to the posting app; load them with its context.
        val iconContext = runCatching {
            context.createPackageContext(packageName, Context.CONTEXT_IGNORE_SECURITY)
        }.getOrNull() ?: context

        var decoded = false
        var currentBitmap: Bitmap? = null
        fun current(): Bitmap? {
            if (!decoded) {
                currentBitmap = bitmapFromIcon(smallIcon, iconContext)
                decoded = true
            }
            return currentBitmap
        }

        for (status in snapshot.funcs) {
            if (!status.active) continue
            when (NoticeIconFunc.fromId(status.funcId)) {
                NoticeIconFunc.CUSTOM -> {
                    if (custom == null) {
                        XLog.d(TAG, "custom miss for $packageName: no custom entry")
                    } else if (custom.iconBase64 == null) {
                        XLog.d(TAG, "custom miss for $packageName: entry has no icon bitmap")
                    } else {
                        val bitmap = custom.decodeBitmap()
                        if (bitmap != null) {
                            setSmallIcon(notification, Icon.createWithBitmap(bitmap))
                            registerDisplayMode(packageName, bitmap)
                            XLog.d(TAG, "applied custom icon for $packageName")
                            return
                        }
                        XLog.d(TAG, "custom miss for $packageName: bitmap decode failed")
                    }
                }

                NoticeIconFunc.LIB -> {
                    // The library served with the snapshot is the
                    // subscription icons merged over the framework's
                    // ANIP icon configurations (subscription wins).
                    val libIcon = snapshot.library[packageName]
                    val libBitmap = libIcon?.decodeBitmap()
                    if (libIcon != null && libBitmap != null) {
                        val scaled = scaleForNotification(libBitmap, iconContext)
                        setSmallIcon(notification, Icon.createWithBitmap(scaled))
                        registerDisplayMode(packageName, scaled)
                        // Never tint with the library entry's iconColor:
                        // library icons are shown exactly as authored
                        // (the app's own coloured icon), not recoloured
                        // into a coloured circle with a black glyph.
                        runCatching { notification.color = Notification.COLOR_DEFAULT }
                        XLog.d(TAG, "applied library icon for $packageName")
                        return
                    }
                    XLog.d(TAG, "library miss for $packageName: ${snapshot.library.size} icons loaded, none for this package")
                }

                NoticeIconFunc.AUTO -> {
                    if (isQq) {
                        // Never auto-convert QQ's icon: on a
                        // custom/library miss, QQ's own notification
                        // icon stays exactly as the app authored it.
                        XLog.d(TAG, "auto skip for $packageName: QQ keeps its own icon unconverted")
                        continue
                    }
                    val bitmap = current()
                    if (bitmap == null) {
                        XLog.d(TAG, "auto miss for $packageName: could not decode current small icon")
                    } else if (isGrayscale(bitmap)) {
                        // "Skip grayscale" applies here only: an already
                        // compliant icon needs no conversion, but that
                        // must not veto custom/library assignments above.
                        XLog.d(TAG, "auto skip for $packageName: small icon is already grayscale")
                    } else {
                        val fixed = toMonochrome(bitmap)
                        if (fixed != null) {
                            setSmallIcon(notification, Icon.createWithBitmap(fixed))
                            XLog.d(TAG, "converted non-grayscale small icon for $packageName")
                            return
                        }
                        XLog.d(TAG, "auto miss for $packageName: monochrome conversion failed")
                    }
                }

                null -> Unit
            }
        }
        if (isQq) {
            // No custom/library match: the small icon is QQ's own
            // notification icon. Register its display mode so a
            // coloured original renders in colour, not as a tinted
            // silhouette.
            current()?.let { registerDisplayMode(packageName, it) }
        }
        XLog.d(TAG, "no strategy applied for $packageName")
    }

    private fun setSmallIcon(notification: Notification, icon: Icon) {
        notification.setField("mSmallIcon", icon, Icon::class.java)
    }

    /** Upscales small library bitmaps to 24dp so they do not render tiny. */
    private fun scaleForNotification(bitmap: Bitmap, context: Context): Bitmap {
        val size = maxOf(bitmap.width, bitmap.height)
        val dp24 = (context.resources.displayMetrics.density * 24 + 0.5f).toInt()
        if (size >= dp24 || size <= 0) return bitmap
        val scale = dp24 / size.toFloat()
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            false,
        )
    }

    private fun bitmapFromIcon(icon: Icon, context: Context): Bitmap? {
        return when (icon.type) {
            Icon.TYPE_BITMAP, Icon.TYPE_ADAPTIVE_BITMAP ->
                icon.getField("mObj1", Bitmap::class.java)

            Icon.TYPE_DATA -> {
                val data = icon.getField("mObj1", ByteArray::class.java) ?: return null
                val length = icon.getField("mInt1", Int::class.java) ?: return null
                val offset = icon.getField("mInt2", Int::class.java) ?: 0
                BitmapFactory.decodeByteArray(data, offset, length)
            }

            else -> {
                // Resource and Uri icons: render through the framework loader.
                val drawable = runCatching { icon.loadDrawable(context) }.getOrNull() ?: return null
                drawableToBitmap(drawable)
            }
        }
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap? {
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: return null
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        return bitmap
    }

    /**
     * A grayscale icon only contains pixels whose RGB channels are (nearly)
     * equal; fully transparent pixels count as grayscale. Large icons are
     * sampled down to 64x64 first.
     */
    fun isGrayscale(bitmap: Bitmap): Boolean {
        val sample = if (bitmap.width > 64 || bitmap.height > 64) {
            Bitmap.createScaledBitmap(bitmap, 64, 64, true)
        } else {
            bitmap
        }
        val pixels = IntArray(sample.width * sample.height)
        sample.getPixels(pixels, 0, sample.width, 0, 0, sample.width, sample.height)
        return pixels.all { pixel ->
            if (Color.alpha(pixel) < 50) {
                true
            } else {
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                abs(r - g) < 20 && abs(r - b) < 20 && abs(g - b) < 20
            }
        }
    }

    /**
     * Converts a colored icon into a monochrome silhouette: foreground
     * pixels become white (keeping their alpha) and the background becomes
     * transparent. The split between foreground and background uses the
     * mean luminance as threshold; if the icon has a solid background pad
     * (all four edge midpoints opaque and on the same side of the
     * threshold), that side is treated as the background.
     */
    fun toMonochrome(bitmap: Bitmap): Bitmap? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null

        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        var sumTotal = 0L
        var opaqueCount = 0
        for (pixel in pixels) {
            if (Color.alpha(pixel) > 0) {
                sumTotal += Color.red(pixel) + Color.green(pixel) + Color.blue(pixel)
                opaqueCount++
            }
        }
        if (opaqueCount == 0) return null
        // Mean channel sum; equivalent to 3x the mean luminance.
        val threshold = sumTotal / opaqueCount

        val backgroundIsLight = detectSolidBackground(pixels, width, height, threshold)

        val result = IntArray(pixels.size)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val alpha = Color.alpha(pixel)
            if (alpha == 0) continue
            val channelSum = Color.red(pixel) + Color.green(pixel) + Color.blue(pixel)
            val isLight = channelSum > threshold
            val foreground = when (backgroundIsLight) {
                // Solid light pad: the darker glyph is the foreground.
                true -> !isLight
                // Solid dark pad: the lighter glyph is the foreground.
                false -> isLight
                // No solid pad: every opaque pixel belongs to the glyph.
                null -> true
            }
            if (foreground) {
                result[i] = Color.argb(alpha, 255, 255, 255)
            }
        }

        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(result, 0, width, 0, 0, width, height)
        }
    }

    /**
     * Returns true if the icon sits on a solid light background pad, false
     * for a solid dark pad, and null when the edges are transparent or
     * mixed (no pad).
     */
    private fun detectSolidBackground(pixels: IntArray, width: Int, height: Int, threshold: Long): Boolean? {
        if (width < 3 || height < 3) return null
        val midRow = height / 2 * width
        val edges = intArrayOf(
            pixels[(1.5 * width).toInt().coerceIn(0, pixels.size - 1)],
            pixels[(width * height - 1.5 * width).toInt().coerceIn(0, pixels.size - 1)],
            pixels[(midRow + 1).coerceIn(0, pixels.size - 1)],
            pixels[(midRow + width - 2).coerceIn(0, pixels.size - 1)],
        )
        if (edges.any { Color.alpha(it) == 0 }) return null
        val light = edges.map { Color.red(it) + Color.green(it) + Color.blue(it) > threshold }
        return when {
            light.all { it } -> true
            light.none { it } -> false
            else -> null
        }
    }
}
