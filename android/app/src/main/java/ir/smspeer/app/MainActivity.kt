package ir.smspeer.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Settings
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.*
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Ai Massages — رابط فارسی راست‌چین Clear Glass.
 * پالت: لاوندر، سفید و آلویی عمیق؛ نشانه‌های هندسی بازیگوشانه.
 * محتوا مات و خوانا، کنترل‌ها شیشه‌ای و شناور (سند docs/design-clear-glass-fa.md).
 * فهرست‌ها صفحه‌بندی و تنبل‌اند و کوئری‌ها روی نخ پس‌زمینه انجام می‌شوند.
 */

// ---------- پالت ----------

data class Palette(
    val dark: Boolean,
    val bgTop: Int, val bgBottom: Int,
    val surface: Int, val surfaceAlt: Int,
    val text: Int, val textSecondary: Int,
    val accent: Int, val accentDeep: Int, val onAccent: Int,
    val bubbleIn: Int, val bubbleOut: Int, val bubbleOutText: Int,
    val error: Int, val errorBg: Int,
    val glassFill: Int, val glassBorder: Int, val glassHighlight: Int,
    val divider: Int, val markA: Int, val markB: Int, val markC: Int,
)

/**
 * قالب uistyle Liquid Glass (CC BY 4.0) — توکن‌های دقیق:
 * --lg-fill ‏rgba(255,255,255,0.08)، --lg-rim ‏rgba(255,255,255,0.75)،
 * لبه ۱px سفید ۱۸٪، --lg-shade ‏rgba(10,12,40,0.28)، شعاع ویجت ۲۸،
 * کاغذدیواری تمام‌صفحه midnight ‏#0E1A4F ← violet ‏#3B1D6E با موج
 * orchid ‏#D946C8 و خورشید flare ‏#FF7A45. قالب ذاتاً تیره و رنگی است؛
 * روشن/تیره هر دو به همین کاغذدیواری می‌رسند تا متن سفید روی شیشه
 * کنتراست AA بگیرد (سفید روی شیشهٔ midnight/violet ‏> 10:1).
 * محتوا مات است: سطح #1B1440 و سطح دوم #2A1B52 (متن دوم #E9E4FF ‏> 12:1).
 */
fun paletteFor(dark: Boolean, background: String = "lavender"): Palette = Palette(
    dark = true,
    bgTop = Color.parseColor("#0E1A4F"), bgBottom = Color.parseColor("#3B1D6E"),
    surface = Color.parseColor("#1B1440"), surfaceAlt = Color.parseColor("#2A1B52"),
    text = Color.WHITE, textSecondary = Color.parseColor("#E9E4FF"),
    accent = Color.parseColor("#E879D6"), accentDeep = Color.parseColor("#9333EA"),
    onAccent = Color.parseColor("#241040"),
    bubbleIn = Color.parseColor("#241A4D"), bubbleOut = Color.parseColor("#9333EA"),
    bubbleOutText = Color.WHITE,
    error = Color.parseColor("#FF8FA3"), errorBg = Color.parseColor("#B91C1C"),
    glassFill = Color.argb(20, 255, 255, 255),
    glassBorder = Color.argb(46, 255, 255, 255),
    glassHighlight = Color.argb(191, 255, 255, 255),
    divider = Color.argb(31, 255, 255, 255),
    markA = Color.parseColor("#D946C8"), markB = Color.parseColor("#FF7A45"),
    markC = Color.argb(70, 147, 51, 234),
)

/** کاغذدیواری‌ها؛ پیش‌فرض و آلویی همان قالب دقیق‌اند، بقیه گونهٔ تیرهٔ همان ماده. */
fun paletteWithBackground(p: Palette, bg: String): Palette = when (bg) {
    "amoled" -> p.copy(bgTop = Color.BLACK, bgBottom = Color.BLACK,
        markA = Color.argb(70, 217, 70, 200), markB = Color.argb(55, 255, 122, 69))
    "ocean" -> p.copy(bgTop = Color.parseColor("#062A4A"),
        bgBottom = Color.parseColor("#0E1A4F"),
        markA = Color.parseColor("#38BDF8"), markB = Color.parseColor("#FF7A45"))
    "sunset" -> p.copy(bgTop = Color.parseColor("#2A0E3F"),
        bgBottom = Color.parseColor("#3B1D6E"),
        markA = Color.parseColor("#FB7185"), markB = Color.parseColor("#FF7A45"))
    // lavender (پیش‌فرض) و plum: کاغذدیواری دقیق قالب
    else -> p.copy(bgTop = Color.parseColor("#0E1A4F"),
        bgBottom = Color.parseColor("#3B1D6E"),
        markA = Color.parseColor("#D946C8"), markB = Color.parseColor("#FF7A45"))
}

/**
 * کاغذدیواری تمام‌صفحهٔ قالب: گرادیان midnight←violet، هاله‌های نرم،
 * خورشید flare بالا-راست و موج orchid پایین که به سمت لبهٔ پایین محو
 * می‌شود تا تب‌بار شناور روی violet بماند و برچسب‌هایش AA بگیرند.
 * همهٔ شیدرها فقط با تغییر اندازه ساخته می‌شوند؛ onDraw هیچ تخصیصی ندارد.
 */
class GeometricBackgroundView(context: Context, private val p: Palette) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var base: LinearGradient? = null
    private var glowA: RadialGradient? = null
    private var glowC: RadialGradient? = null
    private var sunHalo: RadialGradient? = null
    private var waveFill: LinearGradient? = null
    private var wavePath: Path? = null
    private var waveEdge: Path? = null
    private var sunX = 0f; private var sunY = 0f; private var sunR = 0f

    private fun withAlpha(c: Int, a: Int) =
        Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val wf = w.toFloat(); val hf = h.toFloat()
        base = LinearGradient(0f, 0f, wf * 0.35f, hf, p.bgTop, p.bgBottom,
            Shader.TileMode.CLAMP)
        glowA = RadialGradient(wf * 0.12f, hf * 0.80f, wf * 0.62f,
            withAlpha(p.markA, 96), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        glowC = RadialGradient(wf * 0.05f, hf * 0.04f, wf * 0.70f,
            p.markC, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        sunX = wf * 0.84f; sunY = hf * 0.20f; sunR = wf * 0.105f
        sunHalo = RadialGradient(sunX, sunY, wf * 0.30f,
            withAlpha(p.markB, 115), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        wavePath = Path().apply {
            moveTo(0f, hf * 0.76f)
            cubicTo(wf * 0.30f, hf * 0.64f, wf * 0.58f, hf * 0.86f, wf, hf * 0.68f)
            lineTo(wf, hf); lineTo(0f, hf); close()
        }
        waveEdge = Path().apply {
            moveTo(0f, hf * 0.76f)
            cubicTo(wf * 0.30f, hf * 0.64f, wf * 0.58f, hf * 0.86f, wf, hf * 0.68f)
        }
        // orchid در بالای موج پررنگ، در لبهٔ پایین (زیر تب‌بار) تقریباً محو
        waveFill = LinearGradient(0f, hf * 0.64f, 0f, hf,
            withAlpha(p.markA, 200), withAlpha(p.markA, 22), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        paint.style = Paint.Style.FILL
        paint.shader = base; canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = glowC; canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = glowA; canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = sunHalo; canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        paint.color = p.markB
        canvas.drawCircle(sunX, sunY, sunR, paint)
        wavePath?.let { paint.shader = waveFill; canvas.drawPath(it, paint) }
        paint.shader = null
        waveEdge?.let {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = Color.argb(150, 255, 255, 255)
            canvas.drawPath(it, paint)
            paint.style = Paint.Style.FILL
        }
    }
}

/**
 * مادهٔ شیشهٔ قالب، لایه‌به‌لایه مثل CSS:
 * shade ‏rgba(10,12,40,0.28) زیرین (لایهٔ تیره‌ساز شیشهٔ شفاف) ←
 * fill سفید ۸٪ (فعال ۲۲٪) ← sheen گرادیانی ۱۳۵° ← نور داخلی بالا ←
 * سایهٔ ضخامت پایین ← لبهٔ ۱px سفید ۱۸٪ ← ریم specular سفید ۷۵٪ که
 * بالا-چپ پرنور و پایین-راست کم‌نور است ← خط شکست داخلی.
 * شناوری (0 12px 40px rgba(10,12,40,0.35)) با elevation و رنگ سایهٔ
 * خود ویو ساخته می‌شود. حالت مات = سطح کاملاً مات (کاهش شفافیت) و
 * حالت ضخیم (منو/دیالوگ) shade عمیق دارد تا متن همیشه AA بماند.
 */
private class LiquidGlassDrawable(
    private val radiusPx: Float,
    private val density: Float,
    private val matte: Boolean,
    private val thick: Boolean,
    private val active: Boolean,
    private val surface: Int,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()
    private var sheen: LinearGradient? = null
    private var innerLight: LinearGradient? = null
    private var thickness: LinearGradient? = null
    private var rim: LinearGradient? = null
    private var alphaFactor = 255
    private var tint: ColorFilter? = null

    private fun a(alpha: Int) = alpha * alphaFactor / 255
    private fun white(alpha: Int) = Color.argb(a(alpha), 255, 255, 255)
    private fun shade(alpha: Int) = Color.argb(a(alpha), 10, 12, 40)

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        // sheen ‏۱۳۵ درجه: از بالا-چپ به پایین-راست
        sheen = LinearGradient(0f, 0f, w, h,
            intArrayOf(Color.argb(64, 255, 255, 255), Color.argb(13, 255, 255, 255),
                Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 0.75f), Shader.TileMode.CLAMP)
        innerLight = LinearGradient(0f, 0f, 0f, h * 0.55f,
            Color.argb(38, 255, 255, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        thickness = LinearGradient(0f, h, 0f, h - 14f * density,
            Color.argb(71, 10, 12, 40), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        rim = LinearGradient(0f, 0f, w, h,
            intArrayOf(Color.argb(191, 255, 255, 255), Color.argb(46, 255, 255, 255),
                Color.argb(102, 255, 255, 255)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val r = min(radiusPx, min(b.width(), b.height()) / 2f)
        rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        paint.colorFilter = tint
        canvas.save()
        clip.reset(); clip.addRoundRect(rect, r, r, Path.Direction.CW)
        canvas.clipPath(clip)
        paint.style = Paint.Style.FILL
        when {
            matte -> { paint.shader = null; paint.color = surface
                paint.alpha = a(255); canvas.drawRect(rect, paint) }
            thick -> { paint.shader = null; paint.color = Color.argb(a(242), 23, 18, 51)
                canvas.drawRect(rect, paint) }
            else -> { paint.shader = null; paint.color = shade(71)   // --lg-shade ‏۲۸٪
                canvas.drawRect(rect, paint) }
        }
        if (!matte) {
            paint.shader = null
            paint.color = white(if (active) 56 else 20)   // fill ‏۸٪ / فعال ۲۲٪
            canvas.drawRect(rect, paint)
            paint.shader = sheen; paint.alpha = a(255); canvas.drawRect(rect, paint)
            paint.shader = innerLight; canvas.drawRect(rect, paint)
            paint.shader = thickness; canvas.drawRect(rect, paint)
            paint.shader = null
        }
        canvas.restore()
        // لبهٔ ۱px سفید ۱۸٪ + ریم specular ‏۷۵٪ (ناهموار، مثل لبهٔ خمیده)
        val inset = 0.5f * density
        rect.inset(inset, inset)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density
        paint.shader = null; paint.color = white(46)
        canvas.drawRoundRect(rect, r, r, paint)
        if (!matte) {
            paint.shader = rim; paint.alpha = a(255)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null
            rect.inset(2f * density, 2f * density)        // خط شکست داخلی
            paint.color = white(26)
            canvas.drawRoundRect(rect, maxOf(0f, r - 2f * density),
                maxOf(0f, r - 2f * density), paint)
        }
        paint.colorFilter = null
    }

    override fun getOutline(outline: Outline) {
        val b = bounds
        val r = min(radiusPx, min(b.width(), b.height()) / 2f)
        outline.setRoundRect(b, r)
    }

    override fun setAlpha(alpha: Int) { alphaFactor = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { tint = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * فنر میرا (droplet قالب، ۳۰۰ms): خمیدگی فنر واقعی با جهش بسیار کم،
 * بدون تخصیص در هر فریم و قابل قطع وسط راه (انیمیشن تازه از همان‌جا
 * ادامه می‌دهد). فقط transform/alpha حرکت می‌کنند، نه چیدمان.
 */
private class SpringInterpolator(
    private val zeta: Float, private val omega: Float,
) : Interpolator {
    private val wd = omega * sqrt(1f - zeta * zeta)
    private val k = zeta / sqrt(1f - zeta * zeta)
    override fun getInterpolation(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        return 1f - exp(-zeta * omega * t) * (cos(wd * t) + k * sin(wd * t))
    }
}

/** آواتار هندسی قطعی بر اساس شماره + حرف اول نام. */

/** حباب پیام Liquid Glass: گوشه‌های گرد بدون دم. */
class BubbleDrawable : Drawable() {
    var color: Int = Color.GRAY
    var tailSide: Int = 0          // ‎-1 چپ (دریافتی)، ‎+1 راست (ارسالی)، 0 بدون دم
    var radii: FloatArray = FloatArray(8) { 54f }
    var strokeColor: Int = Color.TRANSPARENT
    var strokeWidthPx: Float = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas: Canvas) {
        val b = bounds
        val tail = if (tailSide != 0) b.height() * 0.16f else 0f
        val rect = RectF(b.left.toFloat(), b.top.toFloat(),
            b.right.toFloat(), b.bottom - tail * 0.55f)
        val path = Path().apply {
            addRoundRect(rect, radii, Path.Direction.CW)
            if (tailSide != 0) {
                val y = rect.bottom
                if (tailSide > 0) {
                    moveTo(rect.right - radii[4] * 0.4f, y - radii[5] * 0.6f)
                    quadTo(rect.right + tail * 0.55f, y + tail * 0.25f,
                        rect.right - tail * 0.15f, y + tail * 0.55f)
                    quadTo(rect.right - tail * 0.75f, y + tail * 0.1f,
                        rect.right - radii[4], y)
                } else {
                    moveTo(rect.left + radii[6] * 0.4f, y - radii[7] * 0.6f)
                    quadTo(rect.left - tail * 0.55f, y + tail * 0.25f,
                        rect.left + tail * 0.15f, y + tail * 0.55f)
                    quadTo(rect.left + tail * 0.75f, y + tail * 0.1f,
                        rect.left + radii[6], y)
                }
                close()
            }
        }
        paint.style = Paint.Style.FILL; paint.color = color
        canvas.drawPath(path, paint)
        if (strokeWidthPx > 0f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = strokeWidthPx; paint.color = strokeColor
            canvas.drawPath(path, paint)
        }
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("deprecated") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

class AvatarView(context: Context, private val p: Palette) : View(context) {
    var seed: String = ""
    var letter: String = "؟"
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val r = min(w, h) / 2f
        val hash = seed.hashCode()
        val colors = listOf(p.accentDeep, p.markA, Color.parseColor("#0EA5E9"),
            Color.parseColor("#F59E0B"), Color.parseColor("#10B981"))
        val c1 = colors[((hash % colors.size) + colors.size) % colors.size]
        val c2 = colors[(((hash / 7) % colors.size) + colors.size) % colors.size]
        paint.shader = LinearGradient(0f, 0f, w, h, c1, c2, Shader.TileMode.CLAMP)
        canvas.drawCircle(w / 2, h / 2, r, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f
        paint.color = Color.argb(120, 255, 255, 255)
        canvas.drawCircle(w / 2, h / 2, r - 1f, paint)
        paint.style = Paint.Style.FILL
        textPaint.textSize = r * 0.95f
        val fm = textPaint.fontMetrics
        canvas.drawText(letter.take(1), w / 2, h / 2 - (fm.ascent + fm.descent) / 2, textPaint)
    }
}

/**
 * زوم دو انگشتی (pinch) روی مکالمه: لمس تک‌انگشتی دست نمی‌خورد تا اسکرول و
 * کلیک مثل قبل کار کند؛ با آمدن انگشت دوم، لمس فرزندها لغو و رویدادها تا
 * برداشتن همه انگشت‌ها مصرف می‌شوند تا نه کلیک اشتباه شود نه پرش اسکرول.
 * onPinch ضریب نسبی هر حرکت و در پایان (finished=true) خبر می‌دهد.
 */
private class PinchGesture(
    context: Context,
    private val onPinch: (factor: Float, finished: Boolean) -> Unit,
) {
    private var suppressUntilUp = false
    private val detector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                onPinch(d.scaleFactor, false)
                return true
            }

            override fun onScaleEnd(d: ScaleGestureDetector) {
                onPinch(1f, true)
            }
        }
    )

    /** true یعنی رویداد مصرف شده و نباید به فرزند/اسکرول برسد. */
    fun handle(view: View, ev: MotionEvent, dispatchToChildren: (MotionEvent) -> Boolean): Boolean {
        detector.onTouchEvent(ev)
        val action = ev.actionMasked
        if (ev.pointerCount >= 2 || detector.isInProgress) {
            if (!suppressUntilUp) {
                suppressUntilUp = true
                // فشار/طولانی‌فشارِ در جریان روی حباب لغو شود
                val cancel = MotionEvent.obtain(ev)
                cancel.action = MotionEvent.ACTION_CANCEL
                dispatchToChildren(cancel)
                cancel.recycle()
            }
            view.parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        if (suppressUntilUp) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                suppressUntilUp = false
            }
            return true
        }
        return false
    }
}

class PinchListView(
    context: Context,
    onPinch: (factor: Float, finished: Boolean) -> Unit,
) : ListView(context) {
    private val pinch = PinchGesture(context, onPinch)
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean =
        if (pinch.handle(this, ev) { super.dispatchTouchEvent(it) }) true
        else super.dispatchTouchEvent(ev)
}

class PinchScrollView(
    context: Context,
    onPinch: (factor: Float, finished: Boolean) -> Unit,
) : ScrollView(context) {
    private val pinch = PinchGesture(context, onPinch)
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean =
        if (pinch.handle(this, ev) { super.dispatchTouchEvent(it) }) true
        else super.dispatchTouchEvent(ev)
}

enum class Section(val titleFa: String) {
    ALL("پیام‌ها"), ARCHIVE("بایگانی"), SPAM("اسپم و تبلیغاتی"), BLOCKED("بلاک‌شده‌ها")
}

data class ThreadInfo(
    val threadId: Long, val address: String, val name: String,
    val snippet: String, val date: Long, val unread: Int, val read: Boolean,
)

data class Msg(
    val id: Long, val body: String, val date: Long, val incoming: Boolean,
    val type: Int, val read: Boolean, val subId: Int, val status: Int = -1,
)

sealed class Screen {
    data class Home(val section: Section = Section.ALL) : Screen()
    data class Thread(val thread: ThreadInfo) : Screen()
    data class Compose(val to: String = "", val text: String = "") : Screen()
    object Settings : Screen()
    object Agent : Screen()
    object Messenger : Screen()
    object Bulk : Screen()
    object Queue : Screen()
    object About : Screen()
    object AgentChat : Screen()
    object SpamRules : Screen()
    object BlockedList : Screen()
    object Other : Screen()
    data class Forward(val body: String) : Screen()
}

private val EN = mapOf(
    "پیام‌ها" to "Messages", "ایجنت" to "Agent",
    "ارتباط با ایجنت" to "Talk to agent", "بایگانی" to "Archive", "اسپم و تبلیغاتی" to "Spam & Ads",
    "بلاک‌شده‌ها" to "Blocked", "انبوه" to "Bulk", "صف" to "Queue",
    "تنظیمات" to "Settings", "درباره من" to "About", "بازگشت" to "Back",
    "پیام تازه" to "New message", "منوی اصلی" to "Main menu",
    "جست‌وجو در پیام‌ها…" to "Search messages…",
    "ارسال انبوه" to "Bulk send", "وضعیت صف ارسال" to "Send queue",
    "شماره‌های بلاک‌شده" to "Blocked numbers",
    "قوانین اسپم و تبلیغاتی" to "Spam & ads rules",
    "ظاهر" to "Appearance", "حالت نمایش" to "Theme", "خودکار" to "Auto",
    "روشن" to "Light", "تیره" to "Dark", "شفافیت شیشه" to "Glass",
    "کلیر گلس" to "Clear Glass", "مات" to "Matte", "بخش‌ها" to "Sections",
    "تنظیمات ایجنت" to "Agent settings", "تنظیمات پیام‌رسان" to "Messenger settings",
    "زبان" to "Language", "فارسی" to "Persian", "انگلیسی" to "English",
    "پس‌زمینه" to "Background", "فونت" to "Font",
    "لغو" to "Cancel", "بستن" to "Close", "حذف" to "Delete",
    "فوروارد پیام" to "Forward message", "صف ارسال" to "Send queue",
    "تماس" to "Contact", "درباره اپ" to "About the app",
    "گفتگویی نیست." to "No conversations.",
)

class MainActivity : Activity() {

    private lateinit var p: Palette
    private lateinit var rootFrame: FrameLayout
    private lateinit var content: LinearLayout
    private val stack = mutableListOf<Screen>(Screen.Home())
    private var selectedSubId: Int = -1
    private var generation = 0
    private val io = Executors.newFixedThreadPool(4)
    private val peerIo = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val contactCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var pendingContactForBulk = false
    private var selectionMode = false
    /** مقیاس زنده فونت؛ زوم دو انگشتی اول این را عوض می‌کند و در پایان ذخیره می‌شود. */
    private var liveFontScale = 1f
    private var lastRenderedScreenKey: String? = null
    /** امضای ظاهری که واقعاً روی صفحه اعمال شده؛ برای تشخیص تغییر تم سیستم. */
    private var appliedAppearance: String = ""
    private val selectedMsgIds = mutableSetOf<Long>()
    /** جای اسکرول فهرست هر بخش؛ برگشت از گفتگو همان‌جا را نشان می‌دهد. */
    private val homeScroll = mutableMapOf<Section, Pair<Int, Int>>()
    private var homeList: ListView? = null
    private var homeListSection: Section? = null

    private val screen: Screen get() = stack.last()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection =
            if (AppStore.language(this) == "en") View.LAYOUT_DIRECTION_LTR
            else View.LAYOUT_DIRECTION_RTL
        selectedSubId = AppStore.defaultSim(this)
        liveFontScale = AppStore.fontScale(this)
        buildRoot()
        ensurePermissionsAndRole()
        PeerService.start(this)
        SendQueueService.resume(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        // تم سیستم (حالت خودکار) یا پس‌زمینه ممکن است وقتی اپ در پس‌زمینه
        // بود عوض شده باشد؛ manifest تغییر uiMode را خودش مدیریت می‌کند و
        // اکتیویتی از نو ساخته نمی‌شود، پس بدون این بررسی پالت کهنه می‌ماند
        // و بعد از کشتن اپ ناگهان عوض دیده می‌شد.
        if (appliedAppearance.isNotEmpty() &&
            appliedAppearance != appearanceSignature()
        ) {
            rebuildTheme()
            return
        }
        // بازگشت از نقش پیش‌فرض/مخاطبان: فهرست تازه شود، پیش‌نویس گفتگو حفظ است
        if (screen is Screen.Home) render()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (appliedAppearance != appearanceSignature()) rebuildTheme()
    }

    private fun appearanceSignature(): String =
        "${resolveDark()}|${AppStore.background(this)}|" +
            "${AppStore.glassMode(this)}|${AppStore.language(this)}|" +
            AppStore.fontFamily(this)

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        io.shutdownNow(); peerIo.shutdownNow()
        super.onDestroy()
    }

    /** دکمه عقب: اول انتخاب چندتایی، بعد صفحه قبلی؛ از گفتگو به صفحه اول، نه خروج. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selectionMode) {
            selectionMode = false
            selectedMsgIds.clear()
            render()
            return
        }
        if (stack.size > 1) {
            stack.removeAt(stack.lastIndex)
            render()
        } else {
            @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    private fun go(s: Screen) {
        if (s is Screen.Home) {
            stack.clear(); stack += s
        } else {
            stack += s
        }
        render()
    }

    private fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
        render()
    }

    private fun replaceTop(s: Screen) {
        stack[stack.lastIndex] = s
        render()
    }

    // ---------- ریشه، insets، کیبورد ----------

    private fun resolveDark(): Boolean = when (AppStore.themeMode(this)) {
        "dark" -> true
        "light" -> false
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun buildRoot() {
        p = paletteWithBackground(paletteFor(resolveDark()), AppStore.background(this))
        appliedAppearance = appearanceSignature()
        // پس‌زمینه پنجره همان رنگ انتخابی است؛ فلش سیاه windowBackground
        // تم هنگام ورود/بازگشت دیده نمی‌شود
        window.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(p.bgTop)
        )
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 23) {
            var flags = window.decorView.systemUiVisibility
            flags = if (p.dark) flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            else flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            window.decorView.systemUiVisibility = flags
        }
        rootFrame = FrameLayout(this).apply {
            layoutDirection = if (isEn()) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
        }
        val bg = GeometricBackgroundView(this, p)
        if (Build.VERSION.SDK_INT >= 31 && AppStore.glassMode(this) == "glass") {
            // backdrop قالب: blur(6px) saturate(180%) brightness(1.08) روی
            // کاغذدیواری زیر شیشه؛ محتوا مات است و روی آن می‌نشیند. در حالت
            // مات (کاهش شفافیت) هیچ بلوری نیست و کاغذدیواری تیز می‌ماند.
            val matrix = ColorMatrix().apply { setSaturation(1.8f) }
            matrix.postConcat(ColorMatrix(floatArrayOf(
                1.08f, 0f, 0f, 0f, 0f,
                0f, 1.08f, 0f, 0f, 0f,
                0f, 0f, 1.08f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f)))
            val blur = RenderEffect.createBlurEffect(
                dp(6).toFloat(), dp(6).toFloat(), Shader.TileMode.CLAMP)
            bg.setRenderEffect(RenderEffect.createChainEffect(
                blur, RenderEffect.createColorFilterEffect(
                    ColorMatrixColorFilter(matrix))))
        }
        rootFrame.addView(bg, FrameLayout.LayoutParams(-1, -1))
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = if (isEn()) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
        }
        rootFrame.addView(content, FrameLayout.LayoutParams(-1, -1))
        // هدر زیر نوار وضعیت نمی‌افتد و کیبورد قسمت نوشتن را بالا می‌آورد
        rootFrame.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                top = bars.top
                bottom = maxOf(bars.bottom, ime.bottom)
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            content.setPadding(0, top, 0, bottom)
            insets
        }
        setContentView(rootFrame)
    }

    private fun rebuildTheme() {
        val keep = stack.toList()
        buildRoot()
        stack.clear(); stack.addAll(keep)
        render()
    }

    private fun render() {
        generation++
        handler.removeCallbacksAndMessages(null)
        content.removeAllViews()
        when (val s = screen) {
            is Screen.Home -> showHome(s.section)
            is Screen.Thread -> showThread(s.thread)
            is Screen.Compose -> showCompose(s.to, s.text)
            Screen.Settings -> showSettings()
            Screen.Agent -> showAgentSettings()
            Screen.Messenger -> showMessengerSettings()
            Screen.Bulk -> showBulk()
            Screen.Queue -> showQueue()
            Screen.About -> showAbout()
            Screen.AgentChat -> showAgentChat()
            Screen.SpamRules -> showSpamRules()
            Screen.BlockedList -> showBlockedList()
            is Screen.Forward -> showForward(s.body)
            Screen.Other -> showOther()
        }
        // محو ورود فقط هنگام تعویض صفحه؛ تازه‌سازی همان صفحه (پاسخ ایجنت،
        // وضعیت صف و…) بدون انیمیشن و چشمک انجام می‌شود
        val screenKey = screen.toString()
        val screenChanged = screenKey != lastRenderedScreenKey
        lastRenderedScreenKey = screenKey
        if (screenChanged && animationsEnabled()) {
            // گذر صفحهٔ فنری droplet ‏۳۰۰ms: فقط alpha/transform روی یک لایه
            content.animate().cancel()
            content.alpha = 0f
            content.translationY = dp(14).toFloat()
            content.scaleX = 0.99f; content.scaleY = 0.99f
            content.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(300).setInterpolator(springDroplet).withLayer().start()
        } else {
            // کاهش حرکت یا تازه‌سازی همان صفحه: بدون انیمیشن و چشمک
            content.animate().cancel()
            content.alpha = 1f; content.translationY = 0f
            content.scaleX = 1f; content.scaleY = 1f
        }
    }

    private fun animationsEnabled(): Boolean {
        if (!AppStore.animationsOn(this)) return false
        val scale = runCatching {
            Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        return scale > 0f
    }

    private fun haptic(v: View, strong: Boolean = false) {
        if (!AppStore.hapticsOn(this)) return
        v.performHapticFeedback(
            when {
                strong -> HapticFeedbackConstants.LONG_PRESS
                Build.VERSION.SDK_INT >= 30 -> HapticFeedbackConstants.CONFIRM
                else -> HapticFeedbackConstants.KEYBOARD_TAP
            }
        )
    }

    /** تیک ظریف برای عبور از آستانه سوایپ/تعویض تب. */
    private fun hapticTick(v: View) {
        if (!AppStore.hapticsOn(this)) return
        v.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK
            else HapticFeedbackConstants.CLOCK_TICK
        )
    }

    // ---------- حرکت فنری سبک ----------
    // همهٔ انیمیشن‌ها فقط alpha/transform‌اند (بدون چیدمان و بدون بلور
    // متحرک)، قابل قطع‌اند و با کاهش حرکت سیستم/کلید اپ خاموش می‌شوند.
    // روی اسکرول هیچ انیمیشنی نیست تا فریم‌دراپ پیش نیاید.
    private val springDroplet = SpringInterpolator(0.75f, 11f)
    private val springPress = SpringInterpolator(0.62f, 13f)
    private val easeOutFast = DecelerateInterpolator(1.6f)

    /** فشردن دکمه/چیپ/تب: کوچک‌شدن فوری ۰٫۹۷ و برگشت فنری؛ لمس مصرف نمی‌شود. */
    private fun pressSpring(v: View) {
        v.setOnTouchListener { view, ev ->
            if (animationsEnabled()) when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    view.animate().scaleX(0.97f).scaleY(0.97f)
                        .setDuration(90).setInterpolator(easeOutFast).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().cancel()
                    view.animate().scaleX(1f).scaleY(1f)
                        .setDuration(280).setInterpolator(springPress).start()
                }
            }
            false
        }
    }

    /** ورود منو/دیالوگ: بزرگ‌شدن فنری از مرکز با محو؛ خروج فوری تا اقدام معطل نماند. */
    private fun showGlassDialog(dialog: AlertDialog, box: View) {
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.35f)
        val animate = animationsEnabled()
        if (animate) { box.alpha = 0f; box.scaleX = 0.92f; box.scaleY = 0.92f }
        dialog.show()
        if (animate) box.post {
            box.pivotX = box.width / 2f; box.pivotY = box.height / 2f
            box.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(300).setInterpolator(springDroplet).withLayer().start()
        }
    }

    // ---------- نقش پیش‌فرض و دسترسی‌ها ----------

    private fun isDefaultSmsApp(): Boolean =
        Telephony.Sms.getDefaultSmsPackage(this) == packageName

    private fun ensurePermissionsAndRole() {
        val needed = mutableListOf(
            Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS, Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    private fun requestDefaultRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS) && !rm.isRoleHeld(RoleManager.ROLE_SMS)) {
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_SMS), 2)
                return
            }
        }
        val intent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
            .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
        runCatching { startActivity(intent) }
    }

    // ---------- ابزارهای رابط شیشه‌ای ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun sp(v: Float): Float = v * liveFontScale

    /**
     * اعمال مقیاس تازه روی متن‌های دیده‌شونده همان مکالمه، بدون رندر کامل و
     * بدون از دست رفتن جای اسکرول/پیش‌نویس؛ اندازه پایه هر برچسب در tag آن است.
     */
    private fun applyFontScaleToTree(root: View) {
        if (root is TextView) {
            (root.tag as? Float)?.let { base -> root.textSize = base * liveFontScale }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) applyFontScaleToTree(root.getChildAt(i))
        }
    }

    /** هندلر pinch برای یک مکالمه؛ در پایان ژست اندازه پایدار ذخیره می‌شود. */
    private fun pinchHandler(root: () -> View): (Float, Boolean) -> Unit = { factor, finished ->
        if (finished) {
            AppStore.setFontScale(this, liveFontScale)
            haptic(root())
        } else {
            val next = (liveFontScale * factor)
                .coerceIn(AppStore.FONT_SCALE_MIN, AppStore.FONT_SCALE_MAX)
            if (abs(next - liveFontScale) > 0.002f) {
                liveFontScale = next
                applyFontScaleToTree(root())
            }
        }
    }

    private fun isEn(): Boolean = AppStore.language(this) == "en"

    /** ترجمه رشته‌های اصلی رابط؛ متن پیامک و نام مخاطب دست نمی‌خورد. */
    private fun tr(s: String): String {
        if (!isEn()) return s
        return EN[s] ?: s
    }

    private val fontCache = mutableMapOf<String, Typeface>()
    private fun assetFont(name: String): Typeface? = fontCache[name] ?: runCatching {
        Typeface.createFromAsset(assets, "fonts/$name.ttf")
    }.getOrNull()?.also { fontCache[name] = it }

    /** فونت‌های فارسی جاسازی‌شده (نازنین/اپل فارسی/زر)؛ نام‌ها فارسی‌اند. */
    private fun appTypeface(bold: Boolean = false): Typeface {
        val suffix = if (bold) "bold" else "regular"
        val asset = when (AppStore.fontFamily(this)) {
            "nazanin", "kufi", "rounded" -> "nazanin-$suffix"
            "apple", "yekan", "naskh", "serif" -> "apple-fa-$suffix"
            "zar", "sansfa", "mono" -> "zar-$suffix"
            else -> null
        }
        if (asset != null) assetFont(asset)?.let { return it }
        return if (bold) Typeface.DEFAULT_BOLD else Typeface.SANS_SERIF
    }

    /**
     * شیشهٔ قالب با شعاع ۲۸ (کپسول ۹۹۹ برای نوارها)؛ حالت فشرده/انتخاب‌شده
     * fill فعال ۲۲٪ می‌گیرد تا هر کنترل حالت فشردن داشته باشد.
     */
    private fun glassDrawable(radius: Int = 28, thick: Boolean = false): Drawable {
        val matte = AppStore.glassMode(this) == "matte"
        val density = resources.displayMetrics.density
        fun make(active: Boolean) = LiquidGlassDrawable(
            dp(radius).toFloat(), density, matte, thick, active, p.surface)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), make(true))
            addState(intArrayOf(android.R.attr.state_selected), make(true))
            addState(intArrayOf(), make(false))
        }
    }

    private fun cardDrawable(radius: Int = 22, color: Int = p.surface): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), p.divider)
        }

    private fun focusableBg(base: Drawable): Drawable {
        val focused = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(16).toFloat()
            setStroke(dp(2), p.accent)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), LayerDrawable(arrayOf(base, focused)))
            addState(intArrayOf(), base)
        }
    }

    private fun label(
        text: String, size: Float, color: Int = p.text, bold: Boolean = false,
    ): TextView = TextView(this).apply {
        this.text = tr(text)
        tag = size
        textSize = sp(size)
        setTextColor(color)
        typeface = appTypeface(bold)
        layoutDirection = if (isEn()) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
        includeFontPadding = true
    }

    private fun iconButton(
        res: Int, desc: String, tint: Int = p.text, bg: Drawable? = null,
        sizeDp: Int = 44, onClick: () -> Unit,
    ): ImageButton = ImageButton(this).apply {
        setImageResource(res)
        setColorFilter(tint)
        contentDescription = desc
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = focusableBg(bg ?: GradientDrawable().apply {
            setColor(Color.TRANSPARENT); cornerRadius = dp(sizeDp / 2).toFloat()
        })
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        isFocusable = true
        pressSpring(this)
        setOnClickListener { haptic(it); onClick() }
    }

    private fun primaryButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = sp(15f)
            setTextColor(p.onAccent)
            typeface = appTypeface(true)
            background = focusableBg(GradientDrawable().apply {
                setColor(p.accent); cornerRadius = dp(999).toFloat()
            })
            setPadding(dp(20), dp(12), dp(20), dp(12))
            elevation = dp(4).toFloat()
            isFocusable = true
            pressSpring(this)
            setOnClickListener { haptic(it); onClick() }
        }

    private fun ghostButton(text: String, danger: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = sp(15f)
            typeface = appTypeface()
            setTextColor(if (danger) p.error else p.text)
            background = focusableBg(glassDrawable(999))
            setPadding(dp(18), dp(11), dp(18), dp(11))
            isFocusable = true
            pressSpring(this)
            setOnClickListener { haptic(it); onClick() }
        }

    private fun chip(text: String, selected: Boolean, onClick: () -> Unit): TextView =
        label(text, 13.5f, if (selected) p.onAccent else p.text, selected).apply {
            background = focusableBg(
                if (selected) GradientDrawable().apply {
                    setColor(p.accent); cornerRadius = dp(999).toFloat()
                    setStroke(dp(1), p.glassBorder)
                } else glassDrawable(999))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            isFocusable = true
            contentDescription = text + if (selected) "، انتخاب‌شده" else ""
            val lp = LinearLayout.LayoutParams(-2, -2)
            lp.marginEnd = dp(8)
            layoutParams = lp
            pressSpring(this)
            setOnClickListener { haptic(it); onClick() }
        }

    private fun tagChip(text: String): TextView =
        label(text, 11f, p.textSecondary, true).apply {
            background = GradientDrawable().apply {
                setColor(p.surfaceAlt); cornerRadius = dp(999).toFloat()
            }
            setPadding(dp(8), dp(2), dp(8), dp(2))
            val lp = LinearLayout.LayoutParams(-2, -2)
            lp.marginEnd = dp(6)
            layoutParams = lp
        }

    private fun input(
        hint: String, initial: String = "", lines: Int = 1, ltr: Boolean = false,
        inputType: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
    ): EditText = EditText(this).apply {
        this.hint = hint
        setText(initial)
        typeface = appTypeface()
        textSize = sp(16f)
        setTextColor(p.text)
        setHintTextColor(p.textSecondary)
        background = focusableBg(glassDrawable(28))
        setPadding(dp(16), dp(12), dp(16), dp(12))
        if (lines > 1) minLines = lines
        this.inputType = inputType
        layoutDirection = if (ltr) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
        gravity = if (ltr) Gravity.START or Gravity.CENTER_VERTICAL
        else Gravity.START or Gravity.CENTER_VERTICAL
    }

    private fun margins(v: View, l: Int, t: Int, r: Int, b: Int): View {
        val lp = (v.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(dp(l), dp(t), dp(r), dp(b))
        v.layoutParams = lp
        return v
    }

    /** نوار بالای شیشه‌ای شناور با عنوان، زیرعنوان و اقدام‌ها. */
    private fun headerBar(
        title: String, subtitle: String? = null, showBack: Boolean = false,
        backAction: (() -> Unit)? = null,
        avatarSeed: String? = null, avatarLetter: String = "؟",
        actions: List<View> = emptyList(),
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = glassDrawable(999)
        elevation = dp(12).toFloat()   // شناوری قالب: 0 12px 40px
        if (Build.VERSION.SDK_INT >= 28) {
            outlineAmbientShadowColor = Color.argb(89, 10, 12, 40)
            outlineSpotShadowColor = Color.argb(89, 10, 12, 40)
        }
        setPadding(dp(10), dp(8), dp(14), dp(8))
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(dp(12), dp(8), dp(12), dp(6))
        layoutParams = lp
        if (showBack) addView(iconButton(R.drawable.ic_back, "بازگشت") { backAction?.invoke() ?: back() })
        if (avatarSeed != null) {
            addView(AvatarView(this@MainActivity, p).apply {
                seed = avatarSeed; letter = avatarLetter
                contentDescription = "نشانه گفتگو"
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                    marginEnd = dp(10)
                }
            })
        }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(label(title, 19f, p.text, true).apply {
                maxLines = 1
                if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
            })
            if (!subtitle.isNullOrBlank()) addView(label(subtitle, 12.5f, p.textSecondary).apply {
                maxLines = 1
            })
        })
        actions.forEach { addView(it) }
    }

    /** ناوبری پایین: کپسول شیشه‌ای شناور وسط صفحه. */
    private fun bottomNav(active: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        background = glassDrawable(999)
        elevation = dp(12).toFloat()   // شناوری قالب: 0 12px 40px
        if (Build.VERSION.SDK_INT >= 28) {
            outlineAmbientShadowColor = Color.argb(89, 10, 12, 40)
            outlineSpotShadowColor = Color.argb(89, 10, 12, 40)
        }
        setPadding(dp(8), dp(6), dp(8), dp(6))
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(dp(12), dp(6), dp(12), dp(10))
        layoutParams = lp
        data class Item(val key: String, val icon: Int, val text: String, val act: () -> Unit)
        listOf(
            Item("home", R.drawable.ic_chat, "پیام‌ها") { go(Screen.Home()) },
            Item("agent", R.drawable.ic_agent, "ایجنت") { go(Screen.AgentChat) },
            Item("bulk", R.drawable.ic_bulk, "انبوه") { go(Screen.Bulk) },
            Item("queue", R.drawable.ic_more, "صف") { go(Screen.Queue) },
            Item("settings", R.drawable.ic_settings, "تنظیمات") { go(Screen.Settings) },
        ).forEach { item ->
            val selected = item.key == active
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                setPadding(dp(4), dp(6), dp(4), dp(6))
                if (selected) background = GradientDrawable().apply {
                    setColor(p.surfaceAlt); cornerRadius = dp(999).toFloat()
                }
                isFocusable = true
                contentDescription = item.text + if (selected) "، صفحه فعلی" else ""
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(item.icon)
                    setColorFilter(if (selected) p.accent else p.textSecondary)
                    layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    }
                })
                addView(label(item.text, 10.5f, if (selected) p.text else p.textSecondary, selected).apply {
                    gravity = Gravity.CENTER
                    textAlignment = View.TEXT_ALIGNMENT_CENTER
                    layoutParams = LinearLayout.LayoutParams(-1, -2)
                })
                pressSpring(this)
                setOnClickListener {
                    hapticTick(it)
                    if (!selected) item.act()
                    else if (item.key == "home") onHomeTabReselected()
                }
                if (selected && animationsEnabled() &&
                    screen.toString() != lastRenderedScreenKey) {
                    // جهش فنری قرص انتخاب فقط هنگام تعویض صفحه، نه هر رندر
                    scaleX = 0.9f; scaleY = 0.9f
                    post {
                        animate().scaleX(1f).scaleY(1f).setDuration(320)
                            .setInterpolator(springPress).start()
                    }
                }
            })
        }
    }

    /** دوباره‌زدن تب پیام‌ها: از اسپم/بایگانی/بلاک به «همه پیام‌ها»، وگرنه بالای فهرست. */
    private fun onHomeTabReselected() {
        val s = screen
        if (s is Screen.Home && s.section != Section.ALL) {
            homeScroll[Section.ALL] = 0 to 0
            go(Screen.Home(Section.ALL))
            return
        }
        homeScroll[Section.ALL] = 0 to 0
        val list = homeList
        if (list != null && homeListSection == Section.ALL) {
            if (animationsEnabled()) list.smoothScrollToPosition(0)
            else list.setSelection(0)
        }
    }

    private fun toast(msg: String, long: Boolean = false) {
        Toast.makeText(this, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    data class MenuItem(
        val icon: Int, val text: String, val danger: Boolean = false,
        val action: () -> Unit,
    )

    /** منوی طولانی‌فشار: کارت شیشه‌ای ضخیم با آیکون و برچسب فارسی. */
    private fun showMenu(title: String, items: List<MenuItem>) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassDrawable(28, thick = true)
            setPadding(dp(10), dp(14), dp(10), dp(10))
        }
        box.addView(label(title, 15f, p.textSecondary, true).apply {
            setPadding(dp(14), dp(2), dp(14), dp(10)); maxLines = 2
        })
        val dialog = AlertDialog.Builder(this).setView(box).create()
        items.forEach { item ->
            box.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(13))
                isFocusable = true
                contentDescription = item.text
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(item.icon)
                    setColorFilter(if (item.danger) p.error else p.accent)
                    layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                        marginEnd = dp(14)
                    }
                })
                addView(label(item.text, 16f, if (item.danger) p.error else p.text))
                pressSpring(this)
                setOnClickListener {
                    haptic(it)
                    dialog.dismiss()
                    item.action()
                }
            })
        }
        showGlassDialog(dialog, box)
    }

    private fun confirm(
        title: String, message: String, actionLabel: String,
        danger: Boolean = false, action: () -> Unit,
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassDrawable(28, thick = true)
            setPadding(dp(22), dp(20), dp(22), dp(16))
        }
        box.addView(label(title, 18f, p.text, true))
        box.addView(label(message, 15f, p.textSecondary).apply {
            setPadding(0, dp(10), 0, dp(16))
        })
        val dialog = AlertDialog.Builder(this).setView(box).create()
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(ghostButton("لغو") { dialog.dismiss() })
            addView(Space(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10), 1)
            })
            addView(if (danger) ghostButton(actionLabel, danger = true) {
                dialog.dismiss(); action()
            } else primaryButton(actionLabel) {
                dialog.dismiss(); action()
            })
        })
        showGlassDialog(dialog, box)
    }

    private fun infoDialog(title: String, message: String) {
        confirm(title, message, "بستن") {}
    }

    private fun sectionTitle(text: String): TextView =
        label(text, 16f, p.text, true).apply { setPadding(dp(4), dp(18), dp(4), dp(8)) }

    private fun settingRow(
        title: String, desc: String, icon: Int? = null, onClick: (() -> Unit)? = null,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = focusableBg(cardDrawable(20))
        setPadding(dp(16), dp(14), dp(16), dp(14))
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(0, dp(4), 0, dp(4))
        layoutParams = lp
        if (icon != null) addView(ImageView(this@MainActivity).apply {
            setImageResource(icon)
            setColorFilter(p.accent)
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(14) }
        })
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(label(title, 16f, p.text, true))
            if (desc.isNotBlank()) addView(label(desc, 13f, p.textSecondary))
        })
        if (onClick != null) {
            isFocusable = true
            contentDescription = title
            pressSpring(this)
            setOnClickListener { haptic(it); onClick() }
        }
    }

    private fun toggleRow(
        title: String, desc: String, initial: Boolean, onChange: (Boolean) -> Unit,
    ): LinearLayout {
        val row = settingRow(title, desc)
        row.addView(Switch(this).apply {
            isChecked = initial
            contentDescription = title
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
        return row
    }

    private fun segmented(
        options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(4), 0, dp(4))
        options.forEach { (value, text) ->
            addView(chip(text, value == current) { onPick(value) })
        }
    }

    /** انتخاب فاصله ارسال انبوه؛ همان مقدار در صف و برآوردها اعمال می‌شود. */
    private fun bulkIntervalPicker(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(label(
            "فاصله بین ارسال‌های انبوه: " +
                "${Jalali.faNum(AppStore.bulkIntervalSecs(this@MainActivity))} ثانیه",
            14f, p.textSecondary, true
        ))
        addView(label(
            "فاصله کمتر یعنی ارسال تندتر؛ فاصله بیشتر برای سیم‌کارت امن‌تر است. " +
                "سقف ۳۰ در ساعت و ۲۰۰ در روز هر سیم سر جایش می‌ماند.",
            12.5f, p.textSecondary
        ).apply { setPadding(0, dp(2), 0, dp(4)) })
        val current = AppStore.bulkIntervalSecs(this@MainActivity)
        AppStore.bulkIntervalOptions.chunked(3).forEach { rowOptions ->
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(2), 0, dp(2))
                rowOptions.forEach { secs ->
                    addView(chip("${Jalali.faNum(secs)} ثانیه", secs == current) {
                        AppStore.setBulkIntervalSecs(this@MainActivity, secs)
                        toast("فاصله ارسال انبوه ${Jalali.faNum(secs)} ثانیه شد")
                        render()
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                            marginEnd = dp(8)
                        }
                        gravity = Gravity.CENTER
                    })
                }
            })
        }
    }

    private fun scrollBox(pinchZoom: Boolean = false): Pair<ScrollView, LinearLayout> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(16))
        }
        lateinit var scroll: ScrollView
        scroll = (if (pinchZoom) PinchScrollView(this, pinchHandler { scroll })
        else ScrollView(this)).apply {
            addView(box)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            isFillViewport = true
        }
        return scroll to box
    }

    private fun sims(): List<Pair<Int, String>> {
        val sm = getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        return runCatching {
            sm.activeSubscriptionInfoList?.map {
                it.subscriptionId to (it.carrierName?.toString()?.takeIf { n -> n.isNotBlank() }
                    ?: "سیم‌کارت ${Jalali.faNum(it.simSlotIndex + 1)}")
            } ?: emptyList()
        }.getOrDefault(emptyList())
    }

    /** انتخاب سیم؛ در تک‌سیمه چیزی نشان داده نمی‌شود. */
    private fun simPickerRow(onChanged: () -> Unit): View? {
        val list = sims()
        if (list.isEmpty()) {
            selectedSubId = -1
            return null
        }
        if (list.none { it.first == selectedSubId }) selectedSubId = list.first().first
        if (list.size < 2) return null
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
            addView(label("سیم‌کارت:", 13.5f, p.textSecondary, true).apply {
                setPadding(0, dp(8), dp(10), dp(8))
            })
            list.forEach { (subId, name) ->
                addView(chip(name, subId == selectedSubId) {
                    selectedSubId = subId
                    onChanged()
                })
            }
        }
    }

    private fun contactName(address: String): String {
        contactCache[address]?.let { return it }
        // فرستنده خدماتی/الفبایی و شماره کوتاه مخاطب ندارد؛ کوئری PhoneLookup
        // برای هر ردیف یکی از علت‌های کندی لود اولیه بود
        val digits = address.filter { it.isDigit() }
        if (digits.length < 7 || address.any { it.isLetter() }) {
            contactCache[address] = address
            return address
        }
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address)
        )
        val name = runCatching {
            contentResolver.query(
                uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) ?: address else address } ?: address
        }.getOrDefault(address)
        contactCache[address] = name
        return name
    }

    // ---------- داده: صفحه‌بندی تنبل روی نخ پس‌زمینه ----------

    private fun classify(section: Section, address: String, snippet: String): Boolean {
        val blocked = AppStore.isBlocked(this, address)
        val spam = AppStore.isSpam(this, address, snippet)
        val archived = AppStore.isArchived(this, address)
        return when (section) {
            Section.BLOCKED -> blocked
            Section.SPAM -> !blocked && spam
            Section.ARCHIVE -> !blocked && !spam && archived
            Section.ALL -> !blocked && !spam && !archived
        }
    }

    data class ThreadPage(val items: List<ThreadInfo>, val nextOffset: Int, val hasMore: Boolean)

    companion object {
        /** اندازه هر صفحه فهرست گفتگو و پیام‌های داخل گفتگو. */
        const val PAGE_SIZE = 30
    }

    /**
     * یک صفحه ۳۰تایی گفتگو. offset روی ردیف‌های خام ارائه‌دهنده حرکت
     * می‌کند (نه فقط ردیف‌های دسته‌بندی‌شده) تا هیچ گفتگویی جا نیفتد؛
     * hasMore فقط وقتی false است که ارائه‌دهنده واقعاً تمام شده باشد،
     * حتی اگر این صفحه به‌خاطر فیلتر دسته‌بندی کمتر از ۳۰ یا خالی باشد.
     */
    private fun loadThreadsPage(
        section: Section, query: String, offset: Int, limit: Int = PAGE_SIZE,
    ): ThreadPage {
        if (query.isNotBlank()) return searchThreads(section, query, offset, limit)
        val items = mutableListOf<ThreadInfo>()
        var cursorOffset = offset
        var exhausted = false
        // سقف اسکن یک صفحه تا هنگ نکند؛ اگر خورد، صفحه بعدی ادامه می‌دهد
        val maxScan = 900
        var scanned = 0
        while (items.size < limit && scanned < maxScan && !exhausted) {
            val batchSize = 60
            val batch = queryThreadRows(cursorOffset, batchSize)
            if (batch.rawCount == 0) {
                exhausted = true
                break
            }
            var consumed = 0
            for (row in batch.rows) {
                consumed++
                scanned++
                // ردیف خامِ بدون آدرس معتبر (null) هم مصرف‌شده حساب می‌شود
                // تا offset دقیقاً روی مرز بعدی بایستد؛ نه دوباره، نه جاافتاده
                if (row != null && classify(section, row.address, row.snippet)) {
                    items += row.copy(name = contactName(row.address))
                    if (items.size >= limit) break
                }
            }
            cursorOffset += consumed
            if (batch.rawCount < batchSize && consumed >= batch.rows.size) {
                // دسته آخر ارائه‌دهنده بود و همه‌اش مصرف شد
                exhausted = true
            }
        }
        val pinned = AppStore.pinned(this)
        val sorted = items.sortedWith(
            compareByDescending<ThreadInfo> { AppStore.norm(it.address) in pinned }
                .thenByDescending { it.date }
        )
        return ThreadPage(sorted, cursorOffset, hasMore = !exhausted)
    }

    private data class ThreadBatch(val rows: List<ThreadInfo?>, val rawCount: Int)

    private fun queryThreadRows(offset: Int, limit: Int): ThreadBatch {
        val rows = mutableListOf<ThreadInfo?>()
        var rawCount = 0
        val uri = Uri.parse("content://mms-sms/conversations?simple=true")
        val projection = arrayOf("_id", "date", "message_count", "recipient_ids", "snippet", "read")
        val cursor = runCatching {
            contentResolver.query(uri, projection, null, null, "date DESC LIMIT $limit OFFSET $offset")
        }.getOrNull() ?: runCatching {
            contentResolver.query(uri, projection, null, null, "date DESC")
        }.getOrNull()
        cursor?.use { c ->
            if (c.columnCount < 6) return@use
            // اگر LIMIT/OFFSET در sortOrder پشتیبانی نشده باشد، با
            // moveToPosition صفحه‌بندی می‌شود؛ تشخیص با شمارش ردیف‌هاست
            if (c.count > limit && offset > 0) {
                if (!runCatching { c.moveToPosition(offset - 1) }.getOrDefault(false)) {
                    return@use
                }
            }
            while (c.moveToNext()) {
                if (rawCount >= limit) break
                rawCount++
                val recipientIds = c.getString(3)
                val address = recipientIds?.let {
                    canonicalAddress(it.trim().split(" ").firstOrNull() ?: "")
                }
                if (address == null) {
                    rows += null
                    continue
                }
                val read = runCatching { c.getInt(5) != 0 }.getOrDefault(true)
                rows += ThreadInfo(
                    threadId = c.getLong(0), address = address, name = address,
                    snippet = c.getString(4) ?: "", date = c.getLong(1),
                    unread = if (read) 0 else 1, read = read,
                )
            }
        }
        if (rawCount > 0 || offset > 0) return ThreadBatch(rows, rawCount)
        // پشتیبان: اسکن پیامک‌ها و یکتاسازی نخ (سقف‌دار)
        return fallbackThreadRows(offset, limit)
    }

    private val canonicalCache = mutableMapOf<String, String?>()
    @Volatile private var canonicalLoaded = false

    /**
     * همه آدرس‌های canonical با یک کوئری خوانده و کش می‌شوند؛ قبلاً برای
     * هر ردیف فهرست یک کوئری جدا زده می‌شد و لود اولیه کند بود.
     */
    private fun ensureCanonicalCache() {
        if (canonicalLoaded) return
        synchronized(canonicalCache) {
            if (canonicalLoaded) return
            runCatching {
                contentResolver.query(
                    Uri.parse("content://mms-sms/canonical-addresses"),
                    arrayOf("_id", "address"), null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        canonicalCache[c.getLong(0).toString()] = c.getString(1)
                    }
                }
            }
            canonicalLoaded = true
        }
    }

    private fun canonicalAddress(id: String): String? {
        if (id.isBlank()) return null
        ensureCanonicalCache()
        synchronized(canonicalCache) {
            if (canonicalCache.containsKey(id)) return canonicalCache[id]
        }
        val addr = runCatching {
            contentResolver.query(
                Uri.parse("content://mms-sms/canonical-addresses/$id"),
                arrayOf("address"), null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        synchronized(canonicalCache) { canonicalCache[id] = addr }
        return addr
    }

    private fun fallbackThreadRows(offset: Int, limit: Int): ThreadBatch {
        val seen = mutableSetOf<Long>()
        val all = mutableListOf<ThreadInfo>()
        runCatching {
            contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
                    Telephony.Sms.DATE, Telephony.Sms.READ, Telephony.Sms.TYPE
                ),
                null, null, Telephony.Sms.DATE + " DESC"
            )?.use { c ->
                // سقف اسکن با عمق صفحه‌بندی رشد می‌کند تا صفحه‌های عمیق
                // بی‌دلیل خالی برنگردند
                val maxScan = maxOf(4000, (offset + limit) * 40).coerceAtMost(80_000)
                var scanned = 0
                while (c.moveToNext() && scanned < maxScan &&
                    all.size < offset + limit
                ) {
                    scanned++
                    val tid = c.getLong(0)
                    if (!seen.add(tid)) continue
                    val address = c.getString(1) ?: continue
                    val read = c.getInt(4) != 0
                    all += ThreadInfo(
                        tid, address, address, c.getString(2) ?: "", c.getLong(3),
                        if (read) 0 else 1, read
                    )
                }
            }
        }
        val page = all.drop(offset).take(limit)
        // rawCount = ردیف‌های خام همین صفحه؛ اگر صفحه پر است یعنی ادامه هست
        return ThreadBatch(page, page.size)
    }

    private fun searchThreads(
        section: Section, query: String, offset: Int, limit: Int,
    ): ThreadPage {
        val q = AppStore.normFa(query.trim())
        val seen = mutableSetOf<Long>()
        val matched = mutableListOf<ThreadInfo>()
        val like = "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        runCatching {
            contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
                    Telephony.Sms.DATE, Telephony.Sms.READ
                ),
                "(body LIKE ? ESCAPE '\\' OR address LIKE ? ESCAPE '\\')",
                arrayOf(like, like), Telephony.Sms.DATE + " DESC"
            )?.use { c ->
                var scanned = 0
                // سقف‌ها بالاتر از قبل‌اند و نام مخاطب فقط برای صفحه
                // برگشتی حل می‌شود، نه برای همه نتیجه‌ها
                while (c.moveToNext() && scanned < 20_000 && matched.size < 3_000) {
                    scanned++
                    val tid = c.getLong(0)
                    if (!seen.add(tid)) continue
                    val address = c.getString(1) ?: continue
                    val body = c.getString(2) ?: ""
                    if (q.isNotBlank() && q !in AppStore.normFa(body) &&
                        q !in AppStore.normFa(address) &&
                        q !in AppStore.normFa(contactName(address))
                    ) continue
                    if (!classify(section, address, body) &&
                        section != Section.ALL
                    ) continue
                    // جست‌وجو در «همه» شامل بایگانی/اسپم/بلاک با برچسب است
                    val read = c.getInt(4) != 0
                    matched += ThreadInfo(
                        tid, address, address, body, c.getLong(3),
                        if (read) 0 else 1, read
                    )
                }
            }
        }
        val page = matched.drop(offset).take(limit)
            .map { it.copy(name = contactName(it.address)) }
        return ThreadPage(page, offset + page.size, offset + page.size < matched.size)
    }

    data class MsgPage(
        val items: List<Msg>,
        val hasMore: Boolean,
        /** قدیمی‌ترین ردیف خام این صفحه؛ مرز کلیدی صفحه بعدی. */
        val oldestRawId: Long? = items.minOfOrNull { it.id },
    )

    /**
     * صفحه ۳۰تایی پیام‌های قدیمی‌تر با صفحه‌بندی کلیدی (_id < beforeId).
     * پیام‌های بلاک‌شده خاص صفحه را کوتاه نمی‌کنند: دسته‌های خام آن‌قدر
     * خوانده می‌شوند تا ۳۰ پیام دیدنی جمع شود یا نخ واقعاً تمام شود؛
     * قبلاً با چند پیام بلاک‌شده hasMore اشتباه false و بقیه گفتگو گم می‌شد.
     */
    private fun loadMessagesPage(
        threadId: Long, beforeId: Long?, limit: Int = PAGE_SIZE,
    ): MsgPage {
        val items = mutableListOf<Msg>()
        var cursorId = beforeId
        var hasMore = false
        var oldestRawId: Long? = null
        val baseProj = arrayOf(
            Telephony.Sms._ID, Telephony.Sms.BODY, Telephony.Sms.DATE,
            Telephony.Sms.TYPE, Telephony.Sms.READ, Telephony.Sms.STATUS
        )
        while (items.size < limit) {
            val want = (limit - items.size) + 1
            val where = if (cursorId != null)
                Telephony.Sms.THREAD_ID + "=? AND " + Telephony.Sms._ID + "<?"
            else Telephony.Sms.THREAD_ID + "=?"
            val args = if (cursorId != null)
                arrayOf(threadId.toString(), cursorId.toString())
            else arrayOf(threadId.toString())
            val sort = Telephony.Sms._ID + " DESC LIMIT $want"
            val cursor = runCatching {
                contentResolver.query(Telephony.Sms.CONTENT_URI, baseProj, where, args, sort)
            }.getOrNull() ?: runCatching {
                // بعضی OEMها LIMIT در sortOrder را رد می‌کنند؛ سقف با Bundle
                val bundle = android.os.Bundle().apply {
                    putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, where)
                    putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                    putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                        Telephony.Sms._ID + " DESC")
                    putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, want)
                }
                if (android.os.Build.VERSION.SDK_INT >= 26)
                    contentResolver.query(Telephony.Sms.CONTENT_URI, baseProj, bundle, null)
                else null
            }.getOrNull()
            var rawInBatch = 0
            var batchOldest: Long? = null
            var sawOlderRow = false
            cursor?.use { c ->
                while (c.moveToNext()) {
                    if (rawInBatch >= want) break
                    rawInBatch++
                    val id = c.getLong(0)
                    batchOldest = id
                    if (items.size >= limit) {
                        // ردیفی قدیمی‌تر از صفحه پر وجود دارد
                        sawOlderRow = true
                        continue
                    }
                    if (AppStore.isMessageBlocked(this, id)) continue
                    val type = c.getInt(3)
                    items += Msg(
                        id = id, body = c.getString(1) ?: "", date = c.getLong(2),
                        incoming = type == Telephony.Sms.MESSAGE_TYPE_INBOX,
                        type = type, read = c.getInt(4) != 0, subId = -1,
                        status = runCatching { c.getInt(5) }.getOrDefault(-1),
                    )
                }
            }
            if (rawInBatch == 0) {
                hasMore = false
                break
            }
            // ردیف اضافه (want = نیاز+۱) یعنی هنوز پیام قدیمی‌تر هست؛
            // مرز بعدی قدیمی‌ترین ردیفِ مصرف‌شده برای پیام دیدنی است،
            // نه ردیف اضافه، تا آن ردیف جا نیفتد
            oldestRawId = if (items.size >= limit) {
                // آخرین پیام دیدنیِ این صفحه مرز است؛ ردیف اضافه بعداً می‌آید
                items.minOfOrNull { it.id } ?: batchOldest
            } else batchOldest
            if (items.size >= limit) {
                hasMore = sawOlderRow
                break
            }
            // صفحه هنوز پر نشده: یا نخ تمام شده یا پیام بلاک‌شده زیاد بود
            if (rawInBatch < want) {
                hasMore = false
                break
            }
            cursorId = batchOldest
            hasMore = true
        }
        return MsgPage(items.sortedBy { it.id }, hasMore, oldestRawId)
    }

    private fun markThreadRead(threadId: Long, read: Boolean) {
        io.execute {
            runCatching {
                contentResolver.update(
                    Telephony.Sms.CONTENT_URI,
                    ContentValues().apply { put(Telephony.Sms.READ, if (read) 1 else 0) },
                    Telephony.Sms.THREAD_ID + "=? AND " + Telephony.Sms.READ + "=0",
                    arrayOf(threadId.toString())
                )
            }
        }
    }

    private fun deleteThread(thread: ThreadInfo, after: () -> Unit) {
        confirm(
            "حذف گفتگو",
            "همه پیامک‌های «${thread.name}» از گوشی پاک می‌شود و برگشتی ندارد. ادامه می‌دهی؟",
            "حذف گفتگو", danger = true
        ) {
            io.execute {
                val n = runCatching {
                    contentResolver.delete(
                        Telephony.Sms.CONTENT_URI,
                        Telephony.Sms.THREAD_ID + "=?", arrayOf(thread.threadId.toString())
                    )
                }.getOrDefault(0)
                if (n > 0) {
                    ListCache.invalidateThreads(this@MainActivity)
                    ListCache.invalidateMessages(this@MainActivity, thread.threadId)
                }
                runOnUiThread {
                    if (n > 0) toast("گفتگو حذف شد (${Jalali.faNum(n)} پیامک)")
                    else toast("حذف انجام نشد؛ شاید اپ اصلی پیامک نیست", long = true)
                    after()
                }
            }
        }
    }

    private fun deleteMessage(msg: Msg, after: () -> Unit) {
        confirm("حذف پیام", "این پیامک از گوشی پاک می‌شود. ادامه می‌دهی؟", "حذف", danger = true) {
            io.execute {
                val n = runCatching {
                    contentResolver.delete(
                        Telephony.Sms.CONTENT_URI,
                        Telephony.Sms._ID + "=?", arrayOf(msg.id.toString())
                    )
                }.getOrDefault(0)
                if (n > 0) {
                    ListCache.invalidateThreads(this@MainActivity)
                    ListCache.invalidateAllMessages(this@MainActivity)
                }
                runOnUiThread {
                    toast(if (n > 0) "پیام حذف شد" else "حذف انجام نشد")
                    after()
                }
            }
        }
    }

    private fun copyText(text: String, labelFa: String = "متن پیامک") {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(labelFa, text))
        toast("کپی شد")
    }

    // ---------- صفحه اول: فهرست گفتگو ----------

    private fun showHome(section: Section) {
        val gen = generation
        val agentChip = label("ایجنت: …", 11.5f, p.textSecondary, true).apply {
            background = GradientDrawable().apply {
                setColor(p.surfaceAlt); cornerRadius = dp(999).toFloat()
            }
            setPadding(dp(10), dp(5), dp(10), dp(5))
            contentDescription = "وضعیت اتصال ایجنت"
            setOnClickListener { go(Screen.Agent) }
        }
        // هدر شیشه‌ای شناور Liquid Glass
        content.addView(headerBar(
            section.titleFa, null,
            showBack = section != Section.ALL,
            backAction = { go(Screen.Home()) },
            actions = listOf(
                iconButton(R.drawable.ic_archive, "بایگانی") {
                    go(Screen.Home(Section.ARCHIVE)) },
                iconButton(R.drawable.ic_spam, "اسپم و تبلیغاتی") {
                    go(Screen.Home(Section.SPAM)) },
                iconButton(R.drawable.ic_block, "بلاک‌شده‌ها") {
                    go(Screen.BlockedList) },
                iconButton(R.drawable.ic_compose, "پیام تازه") { go(Screen.Compose()) },
                iconButton(R.drawable.ic_more, "سایر موارد") { go(Screen.Other) },
            )
        ))
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(2), dp(16), dp(4))
            addView(agentChip)
        })
        refreshAgentChip(agentChip, gen)

        if (!isDefaultSmsApp()) {
            content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = cardDrawable(28)   // محتوا مات، نه شیشه
                setPadding(dp(16), dp(14), dp(16), dp(14))
                val lp = LinearLayout.LayoutParams(-1, -2)
                lp.setMargins(dp(16), dp(6), dp(16), dp(6))
                layoutParams = lp
                addView(label(
                    "برای اینکه اپ اصلی پیامک گوشی شود، نقش پیش‌فرض را فعال کن.",
                    15f, p.text
                ))
                addView(margins(primaryButton("فعال‌کردن اپ اصلی پیامک") {
                    requestDefaultRole()
                }, 0, 10, 0, 0))
            })
        }

        // جست‌وجوی کپسولی شیشه‌ای
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(p.surfaceAlt); cornerRadius = dp(999).toFloat()
            }
            setPadding(dp(14), dp(2), dp(14), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        searchRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(p.textSecondary)
            contentDescription = null
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        })
        val search = EditText(this).apply {
            hint = "جست‌وجو در پیام‌ها…"
            typeface = appTypeface()
            textSize = sp(15.5f)
            setTextColor(p.text)
            setHintTextColor(p.textSecondary)
            background = null
            setPadding(dp(10), dp(12), dp(10), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            contentDescription = "جست‌وجو در پیام‌ها"
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        searchRow.addView(search)
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(4), dp(16), dp(6))
            addView(searchRow)
        })


        val emptyLabel = label("", 15f, p.textSecondary).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(36), dp(24), dp(24))
            visibility = View.GONE
        }
        val loading = ProgressBar(this).apply {
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(dp(36), dp(36))
            lp.gravity = Gravity.CENTER_HORIZONTAL
            lp.setMargins(0, dp(10), 0, dp(10))
            layoutParams = lp
            contentDescription = "در حال بارگذاری"
        }

        val threads = mutableListOf<ThreadInfo>()
        var nextOffset = 0
        var hasMore = true
        var loadingPage = false
        var pendingReset = false
        var query = ""
        var requestToken = 0
        // مرز هر صفحه (تعداد ردیف، offset بعدی، hasMore) برای ذخیره کش
        // بدون جاافتادگی وقتی فهرست از سقف کش بلندتر است
        val pageBoundaries = mutableListOf<Triple<Int, Int, Boolean>>()
        // جای اسکرول ذخیره‌شده این بخش؛ تا اعمالش اسکرول تازه ذخیره نمی‌شود
        // تا رندر اولیه (بالای فهرست) جایش را پاک نکند
        var pendingRestore: Pair<Int, Int>? = homeScroll[section]
            ?.takeIf { it.first > 0 || it.second != 0 }
        var restoreDone = pendingRestore == null

        val adapter = ThreadAdapter(section, threads) { t -> go(Screen.Thread(t)) }
        val list = ListView(this).apply {
            this.adapter = adapter
            divider = null
            dividerHeight = 0
            setPadding(dp(8), dp(4), dp(8), dp(8))
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            contentDescription = "فهرست گفتگوها"
            // اسکرول‌بار قابل گرفتن و رفتن سریع به ته فهرست
            isFastScrollEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY
            if (Build.VERSION.SDK_INT >= 29) {
                verticalScrollbarThumbDrawable =
                    resources.getDrawable(R.drawable.scrollbar_thumb, theme)
            }
        }
        content.addView(list)
        content.addView(loading)
        content.addView(emptyLabel)
        content.addView(bottomNav("home"))
        homeList = list
        homeListSection = section

        // برگشت به جای قبلی؛ اگر ردیف هنوز لود نشده، نزدیک ته می‌ایستد و
        // با رسیدن صفحه بعدی دوباره اعمال می‌شود
        fun applyRestore() {
            val target = pendingRestore ?: return
            if (threads.isEmpty()) return
            if (target.first < threads.size) {
                list.setSelectionFromTop(target.first, target.second)
                pendingRestore = null
                restoreDone = true
            } else if (!hasMore) {
                list.setSelectionFromTop(threads.size - 1, 0)
                pendingRestore = null
                restoreDone = true
            } else {
                list.setSelection(threads.size - 1)
            }
        }

        fun emptyText(): String = when {
            query.isNotBlank() -> "نتیجه‌ای برای «$query» نیست."
            section == Section.ARCHIVE -> "گفتگوی بایگانی‌شده‌ای نیست.\nبا سوایپ یا منوی طولانی‌فشار بایگانی کن."
            section == Section.SPAM -> "اسپم و تبلیغاتی نیست.\nقوانین تشخیص در تنظیمات قابل ویرایش است."
            section == Section.BLOCKED -> "شماره بلاک‌شده‌ای نیست."
            else -> "گفتگویی نیست."
        }

        fun saveCache() {
            if (query.isNotBlank()) return
            val boundary = pageBoundaries.lastOrNull { it.first <= 120 }
                ?: Triple(threads.size, nextOffset, hasMore)
            ListCache.saveThreads(
                this, section,
                ListCache.ThreadsEntry(
                    items = threads.take(boundary.first),
                    nextOffset = boundary.second,
                    hasMore = boundary.third,
                    ts = System.currentTimeMillis()
                )
            )
        }

        fun loadNext(reset: Boolean) {
            if (loadingPage) { if (reset) pendingReset = true; return }
            if (!reset && !hasMore) return
            loadingPage = true
            // اسپینر فقط وقتی چیزی روی صفحه نیست؛ با کش، تازه‌سازی بی‌صداست
            if (threads.isEmpty()) loading.visibility = View.VISIBLE
            val offset = if (reset) 0 else nextOffset
            val q = query
            val token = ++requestToken
            io.execute {
                val page = runCatching { loadThreadsPage(section, q, offset) }
                    .getOrDefault(ThreadPage(emptyList(), offset, false))
                runOnUiThread {
                    if (gen != generation || token != requestToken) return@runOnUiThread
                    loadingPage = false
                    loading.visibility = View.GONE
                    var keptDeepHasMore: Boolean? = null
                    if (reset) {
                        // تازه‌سازی صفحه اول جای کش را می‌گیرد. ردیف‌های
                        // عمیق‌تر کش فقط وقتی حفظ می‌شوند که سر فهرست
                        // عوض نشده باشد؛ وگرنه offset آن‌ها نامعتبر است و
                        // ممکن بود گفتگویی جا بیفتد، پس از نو صفحه‌بندی
                        // می‌شود (کاربر بالای فهرست است و چیزی نمی‌بیند).
                        val sameHead = threads.size > PAGE_SIZE &&
                            threads.take(page.items.size).map { it.threadId } ==
                            page.items.map { it.threadId }
                        val deep = if (sameHead) threads.drop(PAGE_SIZE)
                            else emptyList()
                        if (sameHead) keptDeepHasMore = hasMore
                        threads.clear()
                        threads += page.items
                        val known = threads.map { it.threadId }.toMutableSet()
                        threads += deep.filter { known.add(it.threadId) }
                        if (!sameHead) nextOffset = page.nextOffset
                    } else {
                        val known = threads.map { it.threadId }.toMutableSet()
                        threads += page.items.filter { known.add(it.threadId) }
                        nextOffset = page.nextOffset
                    }
                    hasMore = keptDeepHasMore ?: page.hasMore
                    if (reset && keptDeepHasMore == null) pageBoundaries.clear()
                    if (pageBoundaries.lastOrNull()?.first != threads.size) {
                        pageBoundaries += Triple(threads.size, nextOffset, hasMore)
                    }
                    adapter.notifyDataSetChanged()
                    emptyLabel.visibility =
                        if (threads.isEmpty()) View.VISIBLE else View.GONE
                    emptyLabel.text = emptyText()
                    saveCache()
                    if (query.isBlank()) applyRestore()
                    // جست‌وجویی که حین لود تایپ شد گم نمی‌شود
                    if (pendingReset) {
                        pendingReset = false
                        hasMore = true; nextOffset = 0
                        threads.clear(); adapter.notifyDataSetChanged()
                        handler.post { if (gen == generation) loadNext(true) }
                        return@runOnUiThread
                    }
                    // صفحه خالی/کوتاه به‌خاطر فیلتر دسته‌بندی پایان فهرست
                    // نیست؛ تا وقتی ارائه‌دهنده تمام نشده یا صفحه پر نشده
                    // و فهرست اسکرول‌پذیر نیست، خودکار ادامه بده
                    val notScrollable = threads.size <= 12
                    if (hasMore && page.nextOffset > offset &&
                        (page.items.isEmpty() || notScrollable)
                    ) {
                        handler.post { if (gen == generation) loadNext(false) }
                    }
                }
            }
        }

        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: AbsListView?, s: Int) {
                if (s == AbsListView.OnScrollListener.SCROLL_STATE_IDLE &&
                    list.lastVisiblePosition >= threads.size - 10
                ) loadNext(false)
            }
            override fun onScroll(
                v: AbsListView?, first: Int, visible: Int, total: Int,
            ) {
                // جای اسکرول برای برگشت از گفتگو حفظ می‌شود (نه در جست‌وجو)
                if (restoreDone && query.isBlank() && total > 0) {
                    val top = list.getChildAt(0)?.top ?: 0
                    homeScroll[section] = first to top
                }
                // نزدیک‌شدن به ته فهرست: صفحه ۳۰تایی بعدی
                if (total > 0 && first + visible >= total - 10) loadNext(false)
            }
        })

        var debounce: Runnable? = null
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                debounce?.let { handler.removeCallbacks(it) }
                val r = Runnable {
                    query = s?.toString()?.trim() ?: ""
                    hasMore = true
                    nextOffset = 0
                    threads.clear()
                    adapter.notifyDataSetChanged()
                    loadNext(true)
                }
                debounce = r
                handler.postDelayed(r, 350)
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        // نمایش فوری کش و تازه‌سازی پس‌زمینه (stale-while-revalidate)
        val cached = ListCache.loadThreads(this, section)
        if (cached != null && cached.items.isNotEmpty()) {
            threads += cached.items
            nextOffset = cached.nextOffset
            hasMore = cached.hasMore
            pageBoundaries += Triple(cached.items.size, cached.nextOffset, cached.hasMore)
            // نام‌های کش، کش مخاطب را هم گرم می‌کنند تا تازه‌سازی تند شود
            cached.items.forEach { contactCache[it.address] = it.name }
            adapter.notifyDataSetChanged()
            list.post { if (gen == generation) applyRestore() }
        }
        loadNext(true)
    }

    private fun refreshAgentChip(chipView: TextView, gen: Int) {
        // وضعیت زنده هر ۳ ثانیه تازه می‌شود؛ قبلاً فقط یک بار خوانده
        // می‌شد و بعد از وصل‌شدن خودکار نشست، برچسب روی «در انتظار
        // اتصال» می‌ماند و قطعی به نظر می‌رسید.
        val poll = object : Runnable {
            override fun run() {
                if (gen != generation) return
                peerIo.execute {
                    NativeCore.peerStartSafe(PeerService.peerDir(this@MainActivity))
                    val st = runCatching { JSONObject(NativeCore.peerStatusSafe()) }
                        .getOrDefault(JSONObject())
                    runOnUiThread {
                        if (gen != generation) return@runOnUiThread
                        chipView.text = when {
                            st.has("error") -> "ایجنت: خطا"
                            st.optBoolean("paired") && st.optBoolean("session_active") -> "● ایجنت وصل"
                            st.optBoolean("paired") -> "◐ ایجنت جفت، در حال اتصال"
                            else -> "○ ایجنت جفت نیست"
                        }
                        chipView.contentDescription = chipView.text.toString() +
                            "؛ برای جزئیات لمس کن"
                    }
                }
                handler.postDelayed(this, 3_000)
            }
        }
        poll.run()
    }

    // ---------- ردیف گفتگو با سوایپ حذف/بایگانی ----------

    inner class ThreadAdapter(
        private val section: Section,
        private val items: List<ThreadInfo>,
        private val onOpen: (ThreadInfo) -> Unit,
    ) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(pos: Int) = items[pos]
        override fun getItemId(pos: Int) = items[pos].threadId
        override fun hasStableIds() = true

        override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
            val t = items[pos]
            val holder: RowHolder
            val rootView: FrameLayout
            if (convertView?.tag is RowHolder) {
                holder = convertView.tag as RowHolder
                rootView = convertView as FrameLayout
            } else {
                holder = buildRow()
                rootView = holder.root
                rootView.tag = holder
            }
            bindRow(holder, t)
            return rootView
        }

        private inner class RowHolder(
            val root: FrameLayout, val row: LinearLayout, val avatar: AvatarView,
            val name: TextView, val time: TextView, val snippet: TextView,
            val tags: LinearLayout, val badge: TextView,
            val deleteHint: TextView, val archiveHint: TextView,
        )

        private fun buildRow(): RowHolder {
            val deleteHint = label("حذف", 14f, Color.WHITE, true).apply {
                // فقط هنگام سوایپ دیده شود؛ کارت شیشه‌ای شفاف است و
                // اگر همیشه Visible باشد از زیر همه ردیف‌ها دیده می‌شود
                visibility = View.INVISIBLE
                alpha = 0f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(p.errorBg); cornerRadius = dp(22).toFloat()
                }
                setPadding(dp(18), 0, dp(18), 0)
            }
            val archiveHint = label(
                if (section == Section.ARCHIVE) "خروج از بایگانی" else "بایگانی",
                14f, p.onAccent, true
            ).apply {
                visibility = View.INVISIBLE
                alpha = 0f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(p.accent); cornerRadius = dp(22).toFloat()
                }
                setPadding(dp(18), 0, dp(18), 0)
            }
            val behind = FrameLayout(this@MainActivity).apply {
                addView(deleteHint, FrameLayout.LayoutParams(-2, -1, Gravity.START))
                addView(archiveHint, FrameLayout.LayoutParams(-2, -1, Gravity.END))
            }
            val avatar = AvatarView(this@MainActivity, p).apply {
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                    marginEnd = dp(12)
                }
            }
            val name = label("", 17f, p.text, true).apply {
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            val time = label("", 12f, p.textSecondary)
            val snippet = label("", 15f, p.textSecondary).apply {
                maxLines = 2
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            val badge = label("", 11f, p.onAccent, true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(p.accent); shape = GradientDrawable.OVAL
                }
                setPadding(dp(8), dp(2), dp(8), dp(2))
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(8)
                }
            }
            val tags = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardDrawable(22)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                addView(avatar)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(name); addView(time)
                    })
                    addView(tags)
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(snippet); addView(badge)
                    })
                })
            }
            val root = FrameLayout(this@MainActivity).apply {
                val lp = AbsListView.LayoutParams(-1, -2)
                layoutParams = lp
                addView(behind, FrameLayout.LayoutParams(-1, -1))
                addView(row, FrameLayout.LayoutParams(-1, -2).apply {
                    setMargins(dp(12), dp(4), dp(12), dp(4))
                })
            }
            return RowHolder(root, row, avatar, name, time, snippet, tags, badge,
                deleteHint, archiveHint)
        }

        private fun bindRow(h: RowHolder, t: ThreadInfo) {
            h.row.animate().cancel()
            h.row.translationX = 0f; h.row.scaleX = 1f; h.row.scaleY = 1f
            h.deleteHint.visibility = View.INVISIBLE; h.deleteHint.alpha = 0f
            h.archiveHint.visibility = View.INVISIBLE; h.archiveHint.alpha = 0f
            h.avatar.seed = t.address
            h.avatar.letter = t.name.trim().firstOrNull()?.toString() ?: "؟"
            h.avatar.invalidate()
            h.name.text = t.name
            h.name.typeface = appTypeface(!t.read)
            val timeLabel = Jalali.listLabel(t.date)
            h.time.text = timeLabel
            h.snippet.text = t.snippet.replace("\n", " ").take(110)
            h.badge.visibility = if (!t.read && t.unread > 0) View.VISIBLE else View.GONE
            h.badge.text = Jalali.faNum(t.unread)
            h.badge.contentDescription = if (!t.read) "خوانده‌نشده" else null
            h.tags.removeAllViews()
            if (AppStore.isPinned(this@MainActivity, t.address)) h.tags.addView(tagChip("سنجاق"))
            if (AppStore.isMuted(this@MainActivity, t.address)) h.tags.addView(tagChip("بی‌صدا"))
            if (AppStore.isArchived(this@MainActivity, t.address)) h.tags.addView(tagChip("بایگانی"))
            if (AppStore.isSpam(this@MainActivity, t.address, t.snippet)) h.tags.addView(tagChip("اسپم/تبلیغاتی"))
            if (AppStore.isBlocked(this@MainActivity, t.address)) h.tags.addView(tagChip("بلاک‌شده"))
            h.tags.visibility = if (h.tags.childCount > 0) View.VISIBLE else View.GONE
            h.archiveHint.text =
                if (AppStore.isArchived(this@MainActivity, t.address)) "خروج از بایگانی" else "بایگانی"
            h.root.contentDescription =
                "${t.name}، $timeLabel، ${t.snippet.take(80)}" +
                    if (!t.read) "، خوانده‌نشده" else ""

            h.row.setOnClickListener { hapticTick(it); onOpen(t) }
            attachSwipe(h, t)
        }

        /**
         * سوایپ: کشیدن به چپ = حذف با تأیید کاربر؛ کشیدن به راست = بایگانی/خروج.
         * قبل از آستانه رها شود، ردیف فنری برمی‌گردد.
         */
        private fun attachSwipe(h: RowHolder, t: ThreadInfo) {
            var downX = 0f
            var downY = 0f
            var swiping = false
            var crossed = false
            var longPressed = false
            var longPressTask: Runnable? = null
            fun cancelLongPress() {
                longPressTask?.let { handler.removeCallbacks(it) }
                longPressTask = null
            }
            h.row.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()   // برگشت فنری قابل قطع است
                        downX = ev.rawX; downY = ev.rawY
                        swiping = false; crossed = false; longPressed = false
                        cancelLongPress()
                        // لمس طولانی کمی طولانی‌تر از پیش‌فرض اندروید (۶۵۰ms)
                        // تا منو با لمس عادی/اسکرول اشتباهی باز نشود
                        val task = Runnable {
                            if (!swiping) {
                                longPressed = true
                                haptic(v, strong = true)
                                showThreadMenu(t) { render() }
                            }
                        }
                        longPressTask = task
                        handler.postDelayed(task, 650)
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downX
                        val dy = ev.rawY - downY
                        if (abs(dx) > dp(10) || abs(dy) > dp(10)) cancelLongPress()
                        if (!swiping && abs(dx) > dp(14) && abs(dx) > abs(dy) * 1.6f) {
                            swiping = true
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        if (swiping) {
                            val max = v.width * 0.45f
                            val threshold = min(dp(112).toFloat(), v.width * 0.35f)
                            // کشسانی لاستیکی بعد از آستانه: مقاومت فنری، نه پرش
                            val resisted = if (abs(dx) <= threshold) dx
                                else sign(dx) * (threshold + (abs(dx) - threshold) * 0.38f)
                            v.translationX = resisted.coerceIn(-max, max)
                            val progress = (abs(dx) / threshold).coerceIn(0f, 1f)
                            // کشیدن به چپ حذف را آشکار می‌کند، به راست بایگانی را
                            h.deleteHint.alpha = if (dx < 0) progress else 0f
                            h.deleteHint.visibility =
                                if (dx < 0) View.VISIBLE else View.INVISIBLE
                            h.archiveHint.alpha = if (dx > 0) progress else 0f
                            h.archiveHint.visibility =
                                if (dx > 0) View.VISIBLE else View.INVISIBLE
                            val nowCrossed = abs(dx) > min(dp(112).toFloat(), v.width * 0.35f)
                            if (nowCrossed && !crossed) hapticTick(v)
                            crossed = nowCrossed
                            true
                        } else false
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        cancelLongPress()
                        h.deleteHint.visibility = View.INVISIBLE; h.deleteHint.alpha = 0f
                        h.archiveHint.visibility = View.INVISIBLE; h.archiveHint.alpha = 0f
                        if (longPressed) {
                            true   // کلیک بعد از منوی لمس طولانی اجرا نشود
                        } else if (!swiping) {
                            false
                        } else {
                            val dx = v.translationX
                            val threshold = min(dp(112).toFloat(), v.width * 0.35f)
                            val animate = animationsEnabled()
                            fun springBack() {
                                if (animate) {
                                    val distDp = abs(dx) / resources.displayMetrics.density
                                    v.animate().cancel()
                                    v.animate().translationX(0f)
                                        .setDuration((220 + distDp * 0.6f).toLong()
                                            .coerceIn(240, 380))
                                        .setInterpolator(springPress).start()
                                } else v.translationX = 0f
                            }
                            when {
                                dx < -threshold -> {
                                    springBack()
                                    deleteThread(t) { render() }
                                }
                                dx > threshold -> {
                                    val nowArchived = !AppStore.isArchived(this@MainActivity, t.address)
                                    haptic(v)
                                    AppStore.setArchived(this@MainActivity, t.address, nowArchived)
                                    toast(
                                        if (nowArchived) "بایگانی شد؛ پیامکی حذف نشد"
                                        else "از بایگانی بیرون آمد"
                                    )
                                    v.translationX = 0f
                                    // رندر وسط لمس ListView کرش می‌داد؛ بعد از لمس انجام شود
                                    v.post { runCatching { render() } }
                                }
                                else -> springBack()
                            }
                            true
                        }
                    }
                    else -> false
                }
            }
        }
    }

    private fun showThreadMenu(t: ThreadInfo, after: () -> Unit) {
        val blocked = AppStore.isBlocked(this, t.address)
        val spam = AppStore.isSpam(this, t.address, t.snippet)
        val archived = AppStore.isArchived(this, t.address)
        val pinned = AppStore.isPinned(this, t.address)
        val muted = AppStore.isMuted(this, t.address)
        showMenu(t.name, listOf(
            MenuItem(R.drawable.ic_pin, if (pinned) "برداشتن سنجاق" else "سنجاق کردن") {
                AppStore.setPinned(this, t.address, !pinned); after()
            },
            MenuItem(R.drawable.ic_mute, if (muted) "صدا دار کردن" else "بی‌صدا کردن") {
                AppStore.setMuted(this, t.address, !muted); after()
            },
            MenuItem(
                R.drawable.ic_archive,
                if (archived) "خروج از بایگانی" else "بایگانی"
            ) {
                AppStore.setArchived(this, t.address, !archived)
                toast(if (!archived) "بایگانی شد؛ پیامکی حذف نشد" else "از بایگانی بیرون آمد")
                after()
            },
            MenuItem(
                if (t.read) R.drawable.ic_unread else R.drawable.ic_eye,
                if (t.read) "علامت خوانده‌نشده" else "علامت خوانده‌شده"
            ) {
                markThreadRead(t.threadId, !t.read)
                handler.postDelayed({ after() }, 250)
            },
            MenuItem(
                R.drawable.ic_spam,
                if (spam) "اسپم نیست؛ برگردان به پیام‌ها" else "انتقال به اسپم و تبلیغاتی"
            ) {
                AppStore.setSpam(this, t.address, !spam)
                toast(if (!spam) "به اسپم و تبلیغاتی منتقل شد" else "به پیام‌ها برگشت")
                after()
            },
            MenuItem(
                R.drawable.ic_block,
                if (blocked) "رفع بلاک شماره" else "بلاک شماره",
                danger = !blocked
            ) {
                if (blocked) {
                    AppStore.setBlocked(this, t.address, false)
                    toast("بلاک برداشته شد")
                    after()
                } else confirm(
                    "بلاک شماره",
                    "پیامک‌های «${t.name}» دیگر اعلان نمی‌دهند و در بخش بلاک‌شده‌ها می‌نشینند؛ حذف نمی‌شوند. بلاک شود؟",
                    "بلاک", danger = true
                ) {
                    AppStore.setBlocked(this, t.address, true)
                    toast("شماره بلاک شد")
                    after()
                }
            },
            MenuItem(R.drawable.ic_copy, "کپی شماره") { copyText(t.address, "شماره") },
            MenuItem(R.drawable.ic_call, "تماس") {
                runCatching {
                    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${t.address}")))
                }
            },
            MenuItem(R.drawable.ic_delete, "حذف گفتگو", danger = true) {
                deleteThread(t, after)
            },
        ))
    }

    // ---------- صفحه گفتگو ----------

    private fun msgStatusFa(m: Msg): String = when (m.type) {
        Telephony.Sms.MESSAGE_TYPE_INBOX -> "دریافتی"
        Telephony.Sms.MESSAGE_TYPE_SENT -> when (m.status) {
            Telephony.Sms.STATUS_COMPLETE -> "تحویل شد ✓✓"
            Telephony.Sms.STATUS_FAILED -> "ارسال شد، تحویل نشد ✕"
            else -> "ارسال‌شده ✓"
        }
        Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "در صف ارسال…"
        Telephony.Sms.MESSAGE_TYPE_QUEUED -> "در صف ارسال…"
        Telephony.Sms.MESSAGE_TYPE_FAILED -> "ارسال نشد ✕"
        Telephony.Sms.MESSAGE_TYPE_DRAFT -> "پیش‌نویس"
        else -> ""
    }

    private fun showThread(thread: ThreadInfo) {
        val gen = generation
        markThreadRead(thread.threadId, true)
        val messages = mutableListOf<Msg>()
        var oldestRawId: Long? = null
        var hasMoreOlder = true
        var loadingPage = false
        var refreshPending = false
        var requestToken = 0

        lateinit var adapter: MsgAdapter
        lateinit var list: PinchListView
        lateinit var composeInput: EditText
        lateinit var sendBtn: ImageButton
        lateinit var counter: TextView
        val loadingTop = ProgressBar(this).apply {
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(dp(30), dp(30))
            lp.gravity = Gravity.CENTER_HORIZONTAL
            lp.setMargins(0, dp(6), 0, dp(6))
            layoutParams = lp
            contentDescription = "در حال بارگذاری پیام‌های قدیمی‌تر"
        }

        fun refreshHeader() {
            // سربرگ در هر render از نو ساخته می‌شود؛ این‌جا فقط انتخاب چندتایی
        }

        if (selectionMode) {
            content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = glassDrawable(999)
                elevation = dp(8).toFloat()
                setPadding(dp(12), dp(8), dp(12), dp(8))
                val lp = LinearLayout.LayoutParams(-1, -2)
                lp.setMargins(dp(12), dp(8), dp(12), dp(6))
                layoutParams = lp
                addView(iconButton(R.drawable.ic_back, "خروج از انتخاب") {
                    selectionMode = false; selectedMsgIds.clear(); render()
                })
                addView(label(
                    "${Jalali.faNum(selectedMsgIds.size)} پیام انتخاب شده",
                    16f, p.text, true
                ).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
                addView(iconButton(R.drawable.ic_copy, "کپی پیام‌های انتخاب‌شده") {
                    val text = messages.filter { it.id in selectedMsgIds }
                        .joinToString("\n") { it.body }
                    if (text.isNotBlank()) copyText(text)
                })
                addView(iconButton(R.drawable.ic_forward, "فوروارد انتخاب‌شده‌ها") {
                    val text = messages.filter { it.id in selectedMsgIds }
                        .joinToString("\n") { it.body }
                    if (text.isNotBlank()) go(Screen.Forward(text))
                })
                addView(iconButton(R.drawable.ic_delete, "حذف انتخاب‌شده‌ها", tint = p.error) {
                    if (selectedMsgIds.isEmpty()) return@iconButton
                    confirm(
                        "حذف پیام‌ها",
                        "${Jalali.faNum(selectedMsgIds.size)} پیامک از گوشی پاک می‌شود. ادامه می‌دهی؟",
                        "حذف", danger = true
                    ) {
                        val ids = selectedMsgIds.toList()
                        io.execute {
                            ids.forEach { id ->
                                runCatching {
                                    contentResolver.delete(
                                        Telephony.Sms.CONTENT_URI,
                                        Telephony.Sms._ID + "=?", arrayOf(id.toString())
                                    )
                                }
                            }
                            ListCache.invalidateThreads(this@MainActivity)
                            ListCache.invalidateAllMessages(this@MainActivity)
                            runOnUiThread {
                                selectionMode = false; selectedMsgIds.clear(); render()
                            }
                        }
                    }
                })
            })
        } else {
            content.addView(headerBar(
                thread.name,
                if (thread.address != thread.name) thread.address else null,
                showBack = true,
                avatarSeed = thread.address,
                avatarLetter = thread.name.trim().firstOrNull()?.toString() ?: "؟",
                actions = listOf(
                    iconButton(R.drawable.ic_call, "تماس با ${thread.name}") {
                        runCatching {
                            startActivity(Intent(Intent.ACTION_DIAL,
                                Uri.parse("tel:${thread.address}")))
                        }
                    },
                    iconButton(R.drawable.ic_more, "منوی گفتگو") {
                        showThreadMenu(thread) {
                            if (AppStore.isBlocked(this@MainActivity, thread.address) ||
                                AppStore.isSpam(this@MainActivity, thread.address, thread.snippet)
                            ) go(Screen.Home()) else render()
                        }
                    },
                )
            ))
        }

        simPickerRow { render() }?.let { content.addView(it) }
        content.addView(loadingTop)

        adapter = MsgAdapter(thread, messages,
            onLongPress = { m -> showMessageMenu(thread, m) { render() } },
            onTap = { m ->
                if (selectionMode) {
                    if (m.id in selectedMsgIds) selectedMsgIds -= m.id else selectedMsgIds += m.id
                    render()
                }
            },
            onQuote = { m ->
                composeInput.setText("«${m.body}»\n" + composeInput.text.toString())
                composeInput.setSelection(composeInput.text.length)
                composeInput.requestFocus()
            }
        )
        list = PinchListView(this, pinchHandler { list }).apply {
            this.adapter = adapter
            divider = null
            dividerHeight = 0
            setPadding(dp(10), dp(6), dp(10), dp(6))
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            contentDescription = "پیام‌های گفتگو با ${thread.name}"
            transcriptMode = AbsListView.TRANSCRIPT_MODE_DISABLED
        }
        content.addView(list)

        fun saveCache() {
            if (messages.isEmpty()) return
            ListCache.saveMessages(
                this, thread.threadId,
                ListCache.MessagesEntry(
                    items = messages.toList(), hasMoreOlder = hasMoreOlder,
                    oldestRawId = oldestRawId, ts = System.currentTimeMillis()
                )
            )
        }

        // ارجاع جلو برای فراخوانی متقابل تازه‌سازی/صفحه قدیمی‌تر
        var loadOlderAction: () -> Unit = {}

        /** تازه‌سازی تازه‌ترین صفحه و ادغام با پیام‌های قدیمی‌ترِ لودشده. */
        fun refreshNewest(first: Boolean) {
            if (loadingPage) {
                // تازه‌سازی بعد از پایان لود جاری دوباره خواسته می‌شود
                refreshPending = true
                return
            }
            loadingPage = true
            val token = ++requestToken
            io.execute {
                val page = runCatching { loadMessagesPage(thread.threadId, null) }
                    .getOrElse {
                        runOnUiThread {
                            if (gen == generation) toast("بارگذاری گفتگو نشد؛ دوباره تلاش کن")
                        }
                        MsgPage(emptyList(), false)
                    }
                runOnUiThread {
                    if (gen != generation || token != requestToken) return@runOnUiThread
                    loadingPage = false
                    loadingTop.visibility = View.GONE
                    val wasAtBottom = first || messages.isEmpty() ||
                        list.lastVisiblePosition >= messages.size - 3
                    if (page.items.isNotEmpty()) {
                        val freshIds = page.items.map { it.id }.toSet()
                        val freshOldest = page.items.minOf { it.id }
                        // پیام‌های قدیمی‌تر از مرز صفحه تازه حفظ می‌شوند؛
                        // بقیه با نسخه تازه جایگزین می‌شود (بدون تکرار)
                        val older = messages.filter {
                            it.id < freshOldest && it.id !in freshIds
                        }
                        messages.clear()
                        messages += older
                        messages += page.items
                        messages.sortBy { it.id }
                        if (older.isEmpty()) {
                            hasMoreOlder = page.hasMore
                            oldestRawId = page.oldestRawId
                        }
                    } else if (messages.isEmpty()) {
                        hasMoreOlder = false
                        oldestRawId = null
                    }
                    adapter.notifyDataSetChanged()
                    if (wasAtBottom && messages.isNotEmpty()) {
                        list.post { list.setSelection(messages.size - 1) }
                    }
                    if (messages.isEmpty()) toast("پیامی در این گفتگو نیست")
                    saveCache()
                    if (refreshPending) {
                        refreshPending = false
                        refreshNewest(false)
                    } else if (hasMoreOlder && messages.size <= 12) {
                        // صفحه پر نمی‌شود و اسکرول به بالا ممکن نیست
                        loadOlderAction()
                    }
                }
            }
        }

        /** صفحه ۳۰تایی بعدیِ پیام‌های قدیمی‌تر با مرز کلیدی. */
        fun loadOlder() {
            if (loadingPage || !hasMoreOlder) return
            val before = oldestRawId ?: messages.minOfOrNull { it.id } ?: return
            loadingPage = true
            loadingTop.visibility = View.VISIBLE
            val token = ++requestToken
            io.execute {
                val page = runCatching { loadMessagesPage(thread.threadId, before) }
                    .getOrDefault(MsgPage(emptyList(), false))
                runOnUiThread {
                    if (gen != generation || token != requestToken) return@runOnUiThread
                    loadingPage = false
                    loadingTop.visibility = View.GONE
                    hasMoreOlder = page.hasMore
                    if (page.oldestRawId != null) oldestRawId = page.oldestRawId
                    val known = messages.map { it.id }.toMutableSet()
                    val fresh = page.items.filter { known.add(it.id) }
                    if (fresh.isNotEmpty()) {
                        val firstVisible = list.firstVisiblePosition
                        val topOffset = list.getChildAt(0)?.top ?: 0
                        messages.addAll(0, fresh)
                        messages.sortBy { it.id }
                        adapter.notifyDataSetChanged()
                        // جای اسکرول حفظ می‌شود؛ پرش به بالا رخ نمی‌دهد
                        list.post {
                            list.setSelectionFromTop(
                                firstVisible + fresh.size, topOffset
                            )
                        }
                    } else {
                        adapter.notifyDataSetChanged()
                    }
                    saveCache()
                    if (refreshPending) {
                        refreshPending = false
                        refreshNewest(false)
                    } else if (hasMoreOlder && messages.size <= 12) {
                        loadOlder()
                    }
                }
            }
        }

        loadOlderAction = { loadOlder() }

        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: AbsListView?, s: Int) {
                if (s == AbsListView.OnScrollListener.SCROLL_STATE_IDLE &&
                    list.firstVisiblePosition <= 5
                ) loadOlder()
            }
            override fun onScroll(v: AbsListView?, first: Int, visible: Int, total: Int) {
                // نزدیک‌شدن به بالای گفتگو: صفحه قدیمی‌تر
                if (first <= 5 && total > visible) loadOlder()
            }
        })

        // نوار نوشتن شیشه‌ای شناور با آیکن ارسال
        counter = label("", 11.5f, p.textSecondary).apply {
            gravity = Gravity.END
            setPadding(dp(20), 0, dp(20), 0)
            visibility = View.GONE
        }
        content.addView(counter)
        val composeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(dp(12), dp(6), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        val plusBtn = iconButton(R.drawable.ic_plus, "گزینه‌های گفتگو", sizeDp = 40,
            bg = GradientDrawable().apply {
                setColor(p.surfaceAlt); shape = GradientDrawable.OVAL
            }) {
            showThreadMenu(thread) { render() }
        }
        val micBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(p.textSecondary)
            contentDescription = "گفتن پیام با صدا"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            background = null
            layoutParams = FrameLayout.LayoutParams(dp(40), dp(40),
                Gravity.END or Gravity.BOTTOM)
            isFocusable = true
            setOnClickListener { v ->
                hapticTick(v)
                runCatching {
                    val intent = Intent(
                        android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH
                    ).apply {
                        putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
                        putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT,
                            "پیامک را بگو")
                    }
                    startActivityForResult(intent, 41)
                }.onFailure { toast("تشخیص گفتار روی این گوشی در دسترس نیست") }
            }
        }
        composeInput = EditText(this).apply {
            hint = "پیامک"
            textSize = sp(16f)
            setTextColor(p.text)
            setHintTextColor(p.textSecondary)
            background = null
            setPadding(dp(16), dp(11), dp(48), dp(11))
            maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            contentDescription = "متن پیامک"
            setText(AppStore.draft(this@MainActivity, thread.address))
            setSelection(text.length)
        }
        sendBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_send)
            contentDescription = "ارسال پیامک"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = FrameLayout.LayoutParams(dp(34), dp(34),
                Gravity.END or Gravity.BOTTOM).apply {
                setMargins(0, 0, dp(4), dp(4))
            }
            isFocusable = true
        }
        fun refreshSendState() {
            val hasText = composeInput.text.toString().isNotBlank()
            sendBtn.isEnabled = hasText
            sendBtn.visibility = if (hasText) View.VISIBLE else View.GONE
            micBtn.visibility = if (hasText) View.GONE else View.VISIBLE
            sendBtn.setColorFilter(Color.WHITE)
            sendBtn.background = focusableBg(GradientDrawable().apply {
                setColor(p.accentDeep); shape = GradientDrawable.OVAL
            })
            val text = composeInput.text.toString()
            val segments = smsSegments(text)
            counter.visibility = if (segments > 1) View.VISIBLE else View.GONE
            if (segments > 1) {
                counter.text = "${Jalali.faNum(text.length)} نویسه، " +
                    "${Jalali.faNum(segments)} بخش پیامک"
            }
        }
        composeInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                AppStore.setDraft(this@MainActivity, thread.address, s?.toString() ?: "")
                refreshSendState()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        sendBtn.setOnClickListener { v ->
            val text = composeInput.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            haptic(v)
            if (AppStore.isBlocked(this, thread.address)) {
                toast("این شماره بلاک است؛ اول رفع بلاک کن", long = true)
                return@setOnClickListener
            }
            composeInput.setText("")
            AppStore.setDraft(this, thread.address, "")
            SmsSender.sendNow(this, selectedSubId, thread.address, text) { code ->
                runOnUiThread {
                    if (!SmsSender.isSuccess(code)) {
                        toast(SmsSender.failureMessageFa(code), long = true)
                    }
                    if (gen == generation) refreshNewest(false)
                }
            }
            handler.postDelayed({
                if (gen == generation) refreshNewest(false)
            }, 700)
        }
        composeBar.addView(plusBtn.apply {
            val lp = LinearLayout.LayoutParams(dp(40), dp(40))
            lp.marginEnd = dp(8); lp.bottomMargin = dp(2)
            layoutParams = lp
        })
        composeBar.addView(FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT); cornerRadius = dp(999).toFloat()
                setStroke(dp(1), p.surfaceAlt)
            }
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(composeInput.apply {
                layoutParams = FrameLayout.LayoutParams(-1, -2)
            })
            addView(micBtn)
            addView(sendBtn)
        })
        content.addView(composeBar)
        refreshSendState()
        refreshHeader()
        // نمایش فوری کش گفتگو و تازه‌سازی پس‌زمینه
        val cached = ListCache.loadMessages(this, thread.threadId)
        if (cached != null && cached.items.isNotEmpty()) {
            messages += cached.items
            hasMoreOlder = cached.hasMoreOlder
            oldestRawId = cached.oldestRawId
            adapter.notifyDataSetChanged()
            list.post { list.setSelection(messages.size - 1) }
        }
        refreshNewest(true)
    }

    private fun smsSegments(text: String): Int {
        if (text.isEmpty()) return 0
        return runCatching {
            SmsSender.manager(this, selectedSubId).divideMessage(text).size
        }.getOrDefault(ceil(text.length / 70.0).toInt().coerceAtLeast(1))
    }

    inner class MsgAdapter(
        private val thread: ThreadInfo,
        private val items: List<Msg>,
        private val onLongPress: (Msg) -> Unit,
        private val onTap: (Msg) -> Unit,
        private val onQuote: (Msg) -> Unit,
    ) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(pos: Int) = items[pos]
        override fun getItemId(pos: Int) = items[pos].id
        override fun hasStableIds() = true

        // نمای هر ردیف یک بار ساخته و در اسکرول دوباره استفاده می‌شود؛
        // قبلاً برای هر پیام در هر اسکرول کل درخت نما از نو ساخته می‌شد.
        private inner class MsgHolder(
            val wrap: LinearLayout, val day: TextView, val row: LinearLayout,
            val bubble: LinearLayout, val body: TextView, val meta: TextView,
            val bubbleBg: BubbleDrawable,
        )

        private fun buildHolder(): MsgHolder {
            val day = label("", 11.5f, p.textSecondary, true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(p.surfaceAlt); cornerRadius = dp(999).toFloat()
                }
                setPadding(dp(12), dp(4), dp(12), dp(4))
                val lp = LinearLayout.LayoutParams(-2, -2)
                lp.gravity = Gravity.CENTER_HORIZONTAL
                lp.setMargins(0, dp(12), 0, dp(8))
                layoutParams = lp
            }
            val body = label("", 16f, p.text).apply {
                // پیام خیلی بلند لی‌اوت را سنگین نکند؛ متن کامل با لمس طولانی
                maxLines = 14
                ellipsize = android.text.TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.35f)
                maxWidth = min(dp(320),
                    (resources.displayMetrics.widthPixels * 0.78f).toInt())
            }
            val meta = label("", 11f, p.textSecondary).apply { gravity = Gravity.END }
            val bubbleBg = BubbleDrawable()
            val bubble = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = bubbleBg
                if (!p.dark) elevation = dp(1).toFloat()
                setPadding(dp(14), dp(9), dp(14), dp(7))
                addView(body)
                addView(meta)
            }
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(bubble)
            }
            val wrap = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = AbsListView.LayoutParams(-1, -2)
                addView(day)
                addView(row)
            }
            return MsgHolder(wrap, day, row, bubble, body, meta, bubbleBg)
        }

        override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
            val m = items[pos]
            val prev = items.getOrNull(pos - 1)
            val next = items.getOrNull(pos + 1)
            val showDay = prev == null ||
                Jalali.dayKey(prev.date) != Jalali.dayKey(m.date) ||
                (m.date - prev.date) > 86_400_000L
            val groupedPrev = prev != null && prev.incoming == m.incoming &&
                m.date - prev.date < 5 * 60_000 && !showDay
            val groupedNext = next != null && next.incoming == m.incoming &&
                next.date - m.date < 5 * 60_000

            val holder = (convertView?.tag as? MsgHolder) ?: buildHolder().also {
                it.wrap.tag = it
            }
            holder.day.visibility = if (showDay) View.VISIBLE else View.GONE
            if (showDay) holder.day.text = Jalali.dayLabel(m.date)

            val selected = selectionMode && m.id in selectedMsgIds
            val bubbleColor = if (m.incoming) p.bubbleIn else p.bubbleOut
            val bubbleText = if (m.incoming) p.text else p.bubbleOutText
            val big = dp(18).toFloat()
            val small = dp(6).toFloat()
            // شعاع گروه‌بندی: سمت فرستنده بین پیام‌های هم‌گروه کوچک می‌شود
            holder.bubbleBg.apply {
                color = bubbleColor
                tailSide = 0
                radii = if (m.incoming) floatArrayOf(
                    big, big, big, big,
                    if (groupedNext) small else big, if (groupedNext) small else big,
                    if (groupedPrev) small else big, if (groupedPrev) small else big
                ) else floatArrayOf(
                    big, big,
                    if (groupedPrev) small else big, if (groupedPrev) small else big,
                    if (groupedNext) small else big, if (groupedNext) small else big,
                    big, big
                )
                when {
                    selected -> { strokeWidthPx = dp(3).toFloat(); strokeColor = p.accent }
                    else -> { strokeWidthPx = 0f; strokeColor = Color.TRANSPARENT }
                }
            }
            holder.body.text = m.body
            holder.body.setTextColor(bubbleText)
            holder.body.textSize = sp(16f)
            holder.meta.text = buildString {
                append(Jalali.time(m.date))
                if (!m.incoming) append("  ·  " + msgStatusFa(m))
                if (selected) append("  ·  انتخاب‌شده ✓")
            }
            holder.meta.setTextColor(
                if (m.incoming) p.textSecondary
                else Color.argb(190, Color.red(bubbleText), Color.green(bubbleText),
                    Color.blue(bubbleText))
            )
            holder.meta.textSize = sp(11f)
            holder.day.textSize = sp(11.5f)
            holder.row.gravity = if (m.incoming) Gravity.START else Gravity.END
            holder.row.setPadding(dp(6), if (groupedPrev) dp(1) else dp(5), dp(6), dp(1))
            holder.row.contentDescription =
                (if (m.incoming) "دریافتی از ${thread.name}" else "ارسالی") +
                    "، ${Jalali.time(m.date)}، ${m.body}" +
                    if (m.incoming) "" else "، ${msgStatusFa(m)}"
            holder.row.setOnClickListener { onTap(m) }
            // لمس طولانی پیام هم ۶۵۰ms، هماهنگ با فهرست مکالمه‌ها
            var lpTask: Runnable? = null
            var lpFired = false
            var lpDownX = 0f; var lpDownY = 0f
            holder.row.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lpFired = false; lpDownX = ev.rawX; lpDownY = ev.rawY
                        lpTask?.let { handler.removeCallbacks(it) }
                        val task = Runnable {
                            lpFired = true
                            haptic(v, strong = true)
                            onLongPress(m)
                        }
                        lpTask = task
                        handler.postDelayed(task, 650)
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(ev.rawX - lpDownX) > dp(10) ||
                            abs(ev.rawY - lpDownY) > dp(10)) {
                            lpTask?.let { handler.removeCallbacks(it) }; lpTask = null
                        }
                        false
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        lpTask?.let { handler.removeCallbacks(it) }; lpTask = null
                        lpFired
                    }
                    else -> false
                }
            }
            return holder.wrap
        }
    }

    private fun showMessageMenu(thread: ThreadInfo, m: Msg, after: () -> Unit) {
        val blocked = AppStore.isBlocked(this, thread.address)
        val spam = AppStore.isSpam(this, thread.address, m.body)
        showMenu(
            (if (m.incoming) "پیام دریافتی" else "پیام ارسالی") + " · " + Jalali.time(m.date),
            listOf(
                MenuItem(R.drawable.ic_copy, "کپی متن") { copyText(m.body) },
                MenuItem(R.drawable.ic_quote, "نقل‌قول در متن") {
                    AppStore.setDraft(this, thread.address, "«${m.body}»\n")
                    render()
                },
                MenuItem(R.drawable.ic_forward, "فوروارد به دیگری") {
                    go(Screen.Forward(m.body))
                },
                MenuItem(R.drawable.ic_share, "اشتراک‌گذاری") {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, m.body)
                    }
                    runCatching { startActivity(Intent.createChooser(send, "اشتراک‌گذاری پیامک")) }
                },
                MenuItem(R.drawable.ic_check, "انتخاب چندتایی") {
                    selectionMode = true
                    selectedMsgIds.clear()
                    selectedMsgIds += m.id
                    render()
                },
                MenuItem(R.drawable.ic_info, "اطلاعات پیام") {
                    infoDialog(
                        "اطلاعات پیام",
                        "فرستنده/گیرنده: ${thread.name} (${thread.address})\n" +
                            "جهت: ${if (m.incoming) "دریافتی" else "ارسالی"}\n" +
                            "زمان: ${Jalali.fullDate(m.date)}، ساعت ${Jalali.time(m.date)}\n" +
                            "وضعیت: ${msgStatusFa(m)}\n" +
                            "خوانده‌شده: ${if (m.read) "بله" else "نه"}\n" +
                            "سیم‌کارت: ${if (m.subId >= 0) Jalali.faNum(m.subId) else "نامشخص"}\n" +
                            "طول: ${Jalali.faNum(m.body.length)} نویسه، " +
                            "${Jalali.faNum(smsSegments(m.body))} بخش"
                    )
                },
                MenuItem(
                    R.drawable.ic_spam,
                    if (spam) "اسپم نیست؛ برگردان" else "انتقال فرستنده به اسپم و تبلیغاتی"
                ) {
                    AppStore.setSpam(this, thread.address, !spam)
                    toast(if (!spam) "به اسپم و تبلیغاتی منتقل شد" else "به پیام‌ها برگشت")
                    if (!spam) go(Screen.Home()) else after()
                },
                MenuItem(R.drawable.ic_block, "بلاک این پیام خاص") {
                    confirm(
                        "بلاک پیام",
                        "همین پیام از گفتگو پنهان می‌شود؛ بقیه گفتگو می‌ماند. از تنظیمات بلاک قابل برگشت است.",
                        "بلاک پیام", danger = true
                    ) {
                        AppStore.setMessageBlocked(this, m.id, true)
                        toast("پیام بلاک و پنهان شد")
                        after()
                    }
                },
                MenuItem(
                    R.drawable.ic_block,
                    if (blocked) "رفع بلاک شماره" else "بلاک شماره فرستنده",
                    danger = !blocked
                ) {
                    if (blocked) {
                        AppStore.setBlocked(this, thread.address, false)
                        toast("بلاک برداشته شد")
                        after()
                    } else confirm(
                        "بلاک شماره",
                        "پیامک‌های «${thread.name}» دیگر اعلان نمی‌دهند و در بخش بلاک‌شده‌ها می‌نشینند.",
                        "بلاک", danger = true
                    ) {
                        AppStore.setBlocked(this, thread.address, true)
                        toast("شماره بلاک شد")
                        go(Screen.Home())
                    }
                },
                MenuItem(R.drawable.ic_delete, "حذف پیام", danger = true) {
                    deleteMessage(m, after)
                },
            )
        )
    }

    // ---------- پیام تازه و فوروارد ----------

    private fun showCompose(prefillTo: String, prefillText: String) {
        content.addView(headerBar("پیام تازه", Jalali.fullDate(System.currentTimeMillis()),
            showBack = true))
        simPickerRow { render() }?.let { content.addView(it) }
        val (scroll, box) = scrollBox()
        content.addView(scroll)
        val to = input("شماره گیرنده", prefillTo, ltr = true,
            inputType = InputType.TYPE_CLASS_PHONE)
        box.addView(margins(to, 0, 8, 0, 8))
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(ghostButton("انتخاب از مخاطبان") {
                pendingContactForBulk = false
                runCatching {
                    startActivityForResult(
                        Intent(Intent.ACTION_PICK,
                            ContactsContract.CommonDataKinds.Phone.CONTENT_URI), 3
                    )
                }
            })
        })
        val body = input("متن پیامک", prefillText, lines = 4)
        box.addView(margins(body, 0, 10, 0, 8))
        val counter = label("", 12f, p.textSecondary)
        box.addView(counter)
        body.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString() ?: ""
                counter.text = if (text.isEmpty()) "" else
                    "${Jalali.faNum(text.length)} نویسه، ${Jalali.faNum(smsSegments(text))} بخش پیامک"
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        box.addView(margins(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(primaryButton("ارسال پیامک") {
                val number = to.text.toString().trim()
                val text = body.text.toString().trim()
                if (number.isEmpty() || text.isEmpty()) {
                    toast("شماره و متن را کامل کن")
                } else if (AppStore.isBlocked(this@MainActivity, number)) {
                    toast("این شماره بلاک است؛ اول رفع بلاک کن", long = true)
                } else {
                    SmsSender.sendNow(this@MainActivity, selectedSubId, number, text) { code ->
                        runOnUiThread {
                            toast(
                                if (SmsSender.isSuccess(code)) "پیامک ارسال شد"
                                else SmsSender.failureMessageFa(code),
                                long = !SmsSender.isSuccess(code)
                            )
                        }
                    }
                    go(Screen.Home())
                }
            })
            addView(Space(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10), 1)
            })
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_send)
                setColorFilter(p.accent)
                contentDescription = null
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            })
        }, 0, 10, 0, 0))
    }

    private fun showForward(body: String) {
        val gen = generation
        content.addView(headerBar("فوروارد پیام", "گیرنده را انتخاب کن", showBack = true))
        simPickerRow { render() }?.let { content.addView(it) }
        val (scroll, box) = scrollBox()
        content.addView(scroll)
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(label("متن فوروارد", 13f, p.textSecondary, true))
            addView(label(body, 16f, p.text).apply { setPadding(0, dp(6), 0, 0) })
        })
        val to = input("شماره گیرنده", ltr = true, inputType = InputType.TYPE_CLASS_PHONE)
        box.addView(margins(to, 0, 12, 0, 8))

        fun doForward(number: String, display: String) {
            if (number.isBlank()) {
                toast("شماره گیرنده را وارد کن")
                return
            }
            confirm(
                "پیش‌نمایش فوروارد",
                "به: $display ($number)\n\n$body\n\nارسال شود؟",
                "تأیید و ارسال"
            ) {
                SmsSender.sendNow(this, selectedSubId, number, body) { code ->
                    runOnUiThread {
                        toast(
                            if (SmsSender.isSuccess(code)) "فوروارد ارسال شد"
                            else SmsSender.failureMessageFa(code),
                            long = !SmsSender.isSuccess(code)
                        )
                    }
                }
                back()
            }
        }
        box.addView(primaryButton("پیش‌نمایش و فوروارد") {
            doForward(to.text.toString().trim(), to.text.toString().trim())
        })
        box.addView(sectionTitle("گفتگوهای اخیر"))
        val recentBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(recentBox)
        io.execute {
            val page = runCatching { loadThreadsPage(Section.ALL, "", 0, 20) }
                .getOrDefault(ThreadPage(emptyList(), 0, false))
            runOnUiThread {
                if (gen != generation) return@runOnUiThread
                page.items.forEach { t ->
                    recentBox.addView(settingRow(t.name, t.address, R.drawable.ic_forward) {
                        doForward(t.address, t.name)
                    })
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 3 && resultCode == RESULT_OK && data?.data != null) {
            runCatching {
                contentResolver.query(
                    data.data!!,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null
                )?.use {
                    if (it.moveToFirst()) {
                        val number = it.getString(0) ?: ""
                        if (pendingContactForBulk) {
                            val prev = bulkRecipientsDraft
                            bulkRecipientsDraft =
                                if (prev.isBlank()) number else "$prev\n$number"
                            replaceTop(Screen.Bulk)
                        } else {
                            replaceTop(Screen.Compose(number))
                        }
                    }
                }
            }
        }
        if (requestCode == 7 && resultCode == RESULT_OK && data?.data != null) {
            sendAgentAttachment(data.data!!)
        }
        if (requestCode == 41 && resultCode == RESULT_OK) {
            val spoken = data?.getStringArrayListExtra(
                android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            val scr = screen
            if (!spoken.isNullOrBlank() && scr is Screen.Thread) {
                val prev = AppStore.draft(this, scr.thread.address)
                AppStore.setDraft(this, scr.thread.address,
                    if (prev.isBlank()) spoken else "$prev $spoken")
                render()
            }
        }
        if (requestCode == 2) render()
    }

    private var bulkRecipientsDraft: String = ""
    private var bulkTextDraft: String = ""

    // ---------- تنظیمات ----------

    private fun showSettings() {
        content.addView(headerBar("تنظیمات", Jalali.fullDate(System.currentTimeMillis()),
            showBack = true))
        val (scroll, box) = scrollBox()
        content.addView(scroll)
        box.addView(sectionTitle("ظاهر"))
        box.addView(label("حالت نمایش", 14f, p.textSecondary, true))
        box.addView(segmented(
            listOf("auto" to "خودکار", "light" to "روشن", "dark" to "تیره"),
            AppStore.themeMode(this)
        ) { v ->
            AppStore.setThemeMode(this, v)
            rebuildTheme()
        })
        box.addView(label("شفافیت شیشه", 14f, p.textSecondary, true))
        box.addView(segmented(
            listOf("glass" to "کلیر گلس", "matte" to "مات"),
            AppStore.glassMode(this)
        ) { v ->
            AppStore.setGlassMode(this, v)
            rebuildTheme()
        })

        box.addView(label("زبان", 14f, p.textSecondary, true))
        box.addView(segmented(
            listOf("fa" to "فارسی", "en" to "English"),
            AppStore.language(this)
        ) { v -> AppStore.setLanguage(this, v); rebuildTheme() })
        box.addView(label("پس‌زمینه", 14f, p.textSecondary, true))
        box.addView(segmented(
            listOf("lavender" to "لاوندر", "plum" to "آلویی", "amoled" to "AMOLED",
                "ocean" to "اقیانوسی", "sunset" to "غروب"),
            AppStore.background(this)
        ) { v -> AppStore.setBackground(this, v); rebuildTheme() })
        box.addView(label("فونت", 14f, p.textSecondary, true))
        box.addView(segmented(
            listOf("nazanin" to "نازنین", "apple" to "اپل فارسی", "zar" to "زر",
                "system" to "سیستم"),
            AppStore.fontFamily(this)
        ) { v -> AppStore.setFontFamily(this, v); rebuildTheme() })

        box.addView(sectionTitle("بخش‌ها"))
        box.addView(settingRow("تنظیمات ایجنت",
            "دسترسی، جفت‌سازی، وضعیت اتصال و شماره‌های پنهان", R.drawable.ic_settings) {
            go(Screen.Agent)
        })
        box.addView(settingRow("تنظیمات پیام‌رسان",
            "اعلان، اندازه متن، سیم پیش‌فرض، حرکت و لرزش", R.drawable.ic_chat) {
            go(Screen.Messenger)
        })
        box.addView(settingRow("اسپم و تبلیغاتی",
            "قوانین تشخیص خودکار و شماره‌های اسپم", R.drawable.ic_spam) {
            go(Screen.SpamRules)
        })
        box.addView(settingRow("شماره‌های بلاک‌شده",
            "${Jalali.faNum(AppStore.blocked(this).size)} شماره، " +
                "${Jalali.faNum(AppStore.blockedMessages(this).size)} پیام خاص",
            R.drawable.ic_block) {
            go(Screen.BlockedList)
        })
        box.addView(sectionTitle("ارسال انبوه"))
        box.addView(bulkIntervalPicker())
        box.addView(settingRow("ارسال انبوه",
            "صف امن: فاصله ${Jalali.faNum(AppStore.bulkIntervalSecs(this))} ثانیه، " +
                "سقف ۳۰/ساعت و ۲۰۰/روز هر سیم", R.drawable.ic_bulk) {
            go(Screen.Bulk)
        })
        box.addView(settingRow("وضعیت صف ارسال",
            "${Jalali.faNum(SendQueueService.pendingCount(this))} پیام در انتظار",
            R.drawable.ic_send) {
            go(Screen.Queue)
        })
        box.addView(settingRow("بایگانی",
            "${Jalali.faNum(AppStore.archived(this).size)} گفتگو", R.drawable.ic_archive) {
            go(Screen.Home(Section.ARCHIVE))
        })
        box.addView(settingRow("درباره من", "",
            R.drawable.ic_info) {
            go(Screen.About)
        })
        content.addView(bottomNav("settings"))
    }

    private fun showMessengerSettings() {
        content.addView(headerBar("تنظیمات پیام‌رسان", null, showBack = true))
        val (scroll, box) = scrollBox()
        content.addView(scroll)

        box.addView(sectionTitle("ظاهر"))
        box.addView(label("حالت نمایش", 14f, p.textSecondary, true))
        box.addView(segmented(
            listOf("auto" to "خودکار", "light" to "روشن", "dark" to "تیره"),
            AppStore.themeMode(this)
        ) { v -> AppStore.setThemeMode(this, v); rebuildTheme() })
        box.addView(label("شفافیت شیشه", 14f, p.textSecondary, true))
        box.addView(segmented(
            listOf("glass" to "کلیر گلس", "matte" to "مات"),
            AppStore.glassMode(this)
        ) { v -> AppStore.setGlassMode(this, v); rebuildTheme() })
        box.addView(label(
            "اندازه متن پیام (٪${Jalali.faNum((liveFontScale * 100).toInt())})",
            14f, p.textSecondary, true
        ))
        box.addView(label(
            "داخل گفتگوی پیامک و تب ایجنت هم می‌توانی با دو انگشت زوم کنی؛ " +
                "اندازه همان‌جا ذخیره می‌شود.",
            12.5f, p.textSecondary
        ).apply { setPadding(0, dp(2), 0, dp(4)) })
        box.addView(segmented(
            listOf("0.9" to "کوچک", "1.0" to "معمولی", "1.15" to "بزرگ", "1.3" to "خیلی بزرگ"),
            liveFontScale.toString()
        ) { v ->
            liveFontScale = v.toFloat()
            AppStore.setFontScale(this, liveFontScale)
            render()
        })

        box.addView(sectionTitle("اعلان"))
        box.addView(toggleRow("اعلان پیامک ورودی",
            "بلاک، اسپم و گفتگوی بی‌صدا اعلان نمی‌دهند",
            AppStore.notificationsOn(this)) { AppStore.setNotificationsOn(this, it) })
        box.addView(toggleRow("اسپم و بلاک‌شده بدون نوتیف",
            "پیام اسپم، تبلیغاتی و بلاک‌شده هیچ نوتیفیکیشنی نمی‌فرستد",
            AppStore.quietSpamBlocked(this)) { AppStore.setQuietSpamBlocked(this, it) })
        box.addView(toggleRow("پیش‌نمایش متن در اعلان",
            "خاموش یعنی فقط «پیامک تازه دریافت شد» دیده می‌شود",
            AppStore.notifPreview(this)) { AppStore.setNotifPreview(this, it) })

        box.addView(sectionTitle("ارسال"))
        val list = sims()
        if (list.isNotEmpty()) {
            box.addView(label("سیم‌کارت پیش‌فرض ارسال", 14f, p.textSecondary, true))
            box.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, dp(4))
                list.forEach { (subId, name) ->
                    addView(chip(name, subId == selectedSubId) {
                        selectedSubId = subId
                        AppStore.setDefaultSim(this@MainActivity, subId)
                        render()
                    })
                }
            })
        }
        box.addView(bulkIntervalPicker())
        box.addView(settingRow("ارسال انبوه و صف امن",
            "فاصله ${Jalali.faNum(AppStore.bulkIntervalSecs(this))} ثانیه، " +
                "سقف ۳۰/ساعت و ۲۰۰/روز هر سیم", R.drawable.ic_bulk) {
            go(Screen.Bulk)
        })

        box.addView(sectionTitle("دسته‌بندی"))
        box.addView(toggleRow("تشخیص خودکار اسپم و تبلیغاتی",
            "قوانین در بخش اسپم قابل ویرایش است؛ پیام بانکی و کد تأیید امن می‌ماند",
            AppStore.spamAutoEnabled(this)) { AppStore.setSpamAutoEnabled(this, it) })
        box.addView(settingRow("قوانین اسپم و تبلیغاتی", "کلیدواژه و فرستنده خدماتی",
            R.drawable.ic_spam) { go(Screen.SpamRules) })
        box.addView(settingRow("شماره‌های بلاک‌شده", "", R.drawable.ic_block) {
            go(Screen.BlockedList)
        })

        box.addView(sectionTitle("دسترسی‌پذیری و حرکت"))
        box.addView(toggleRow("لرزش لمسی", "هنگام ارسال، سوایپ و طولانی‌فشار",
            AppStore.hapticsOn(this)) { AppStore.setHapticsOn(this, it) })
        box.addView(toggleRow("انیمیشن رابط",
            "کاهش حرکت سیستم همیشه محترم است",
            AppStore.animationsOn(this)) { AppStore.setAnimationsOn(this, it) })
        box.addView(settingRow("نقش اپ اصلی پیامک",
            if (isDefaultSmsApp()) "فعال است" else "فعال نیست؛ برای دریافت کامل لازم است",
            R.drawable.ic_check) {
            if (!isDefaultSmsApp()) requestDefaultRole()
        })
    }

    private fun showAgentSettings() {
        val gen = generation
        content.addView(headerBar("تنظیمات ایجنت", "دسترسی و اتصال همتا", showBack = true))
        val (scroll, box) = scrollBox()
        content.addView(scroll)

        box.addView(sectionTitle("دسترسی ایجنت"))
        box.addView(toggleRow("خواندن پیامک توسط ایجنت",
            "همه پیامک‌ها در دسترس ایجنت است، جز محدودیت‌های زیر",
            AgentBridge.canRead(this)) { AgentBridge.setLimits(this, canRead = it) })
        box.addView(toggleRow("ارسال پیامک توسط ایجنت",
            "ارسال فقط با تأیید تو از راه ایجنت",
            AgentBridge.canSend(this)) { AgentBridge.setLimits(this, canSend = it) })
        box.addView(toggleRow("ارسال انبوه توسط ایجنت",
            "صف امن: فاصله ${Jalali.faNum(AppStore.bulkIntervalSecs(this))} ثانیه، " +
                "سقف ${Jalali.faNum(NativeCore.perHour())}/ساعت و " +
                "${Jalali.faNum(NativeCore.perDay())}/روز هر سیم",
            AgentBridge.canBulkSend(this)) { AgentBridge.setLimits(this, canBulkSend = it) })
        box.addView(toggleRow("پنهان‌کردن بلاک و اسپم از ایجنت",
            "پیامک شماره بلاک‌شده و اسپم دستی به ایجنت نمی‌رسد",
            AppStore.hideBlockedSpamFromAgent(this)) {
            AppStore.setHideBlockedSpamFromAgent(this, it)
        })

        box.addView(sectionTitle("شماره‌های پنهان از ایجنت"))
        val hiddenBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(hiddenBox)
        fun renderHidden() {
            hiddenBox.removeAllViews()
            val hidden = AgentBridge.hiddenAddresses(this)
            if (hidden.isEmpty()) {
                hiddenBox.addView(label("شماره پنهانی نیست.", 14f, p.textSecondary)
                    .apply { setPadding(dp(4), dp(6), dp(4), dp(6)) })
            }
            hidden.sorted().forEach { addr ->
                val row = settingRow(addr, "از ایجنت پنهان است", R.drawable.ic_eye)
                row.addView(ghostButton("آشکار کن") {
                    AgentBridge.setLimits(this,
                        hidden = AgentBridge.hiddenAddresses(this) - addr)
                    renderHidden()
                })
                hiddenBox.addView(row)
            }
        }
        renderHidden()
        val hiddenInput = input("شماره برای پنهان‌کردن از ایجنت", ltr = true,
            inputType = InputType.TYPE_CLASS_PHONE)
        box.addView(margins(hiddenInput, 0, 8, 0, 8))
        box.addView(ghostButton("پنهان‌کردن شماره") {
            val n = hiddenInput.text.toString().trim()
            if (n.isBlank()) {
                toast("شماره را وارد کن")
            } else {
                AgentBridge.setLimits(this,
                    hidden = AgentBridge.hiddenAddresses(this) + n)
                hiddenInput.setText("")
                renderHidden()
            }
        })

        box.addView(sectionTitle("جفت‌سازی و وضعیت اتصال"))
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(28)   // محتوا مات، نه شیشه
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val statusTitle = label("در حال بررسی وضعیت جفت‌سازی…", 16f, p.text, true)
        val statusDetail = label("", 14f, p.textSecondary).apply {
            setPadding(0, dp(6), 0, 0)
        }
        val statusError = label("", 14f, p.error, true).apply {
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        statusCard.addView(statusTitle)
        statusCard.addView(statusDetail)
        statusCard.addView(statusError)
        box.addView(statusCard)

        fun showStatusError(msg: String) {
            statusError.text = "خطا: $msg"
            statusError.visibility = View.VISIBLE
        }

        var pairingInProgress = false
        fun refreshStatus() {
            if (pairingInProgress) return
            io.execute {
                NativeCore.peerStartSafe(PeerService.peerDir(this))
                val st = runCatching { JSONObject(NativeCore.peerStatusSafe()) }
                    .getOrDefault(JSONObject())
                runOnUiThread {
                    if (gen != generation) return@runOnUiThread
                    val err = st.optString("error").takeIf {
                        it.isNotBlank() && it != "null"
                    } ?: st.optString("last_error").takeIf {
                        it.isNotBlank() && it != "null"
                    }
                    when {
                        st.has("error") && !st.optBoolean("started") -> {
                            statusTitle.text = "○ لایه همتا در دسترس نیست"
                            statusDetail.text =
                                "کتابخانه بومی یا حلقه اتصال شروع نشده است."
                            showStatusError(err ?: "خطای نامشخص لایه همتا")
                        }
                        st.optBoolean("paired") -> {
                            val relays = st.optInt("connected_relays")
                            val session = st.optBoolean("session_active")
                            statusTitle.text = if (session) "● با ایجنت جفت و وصل است"
                            else "◐ با ایجنت جفت شده؛ نشست هنوز فعال نیست"
                            statusDetail.text = buildString {
                                append("رله‌های وصل: ${Jalali.faNum(relays)}")
                                append("\nنشست رمزنگاری‌شده: ")
                                append(if (session) "فعال" else "در انتظار اتصال ایجنت")
                                val pending = st.optInt("outbox_pending")
                                append("\nرویداد در انتظار تأیید ایجنت: ")
                                append(Jalali.faNum(pending))
                                append("\nصف ارسال پیامک: ")
                                append(Jalali.faNum(SendQueueService.pendingCount(this@MainActivity)))
                                append(" پیام در انتظار")
                            }
                            if (err != null) showStatusError(err)
                            else statusError.visibility = View.GONE
                        }
                        else -> {
                            statusTitle.text = "○ گوشی هنوز با ایجنت جفت نشده است"
                            statusDetail.text =
                                "کد جفت‌سازی را از ایجنت بگیر و این‌جا بچسبان. " +
                                    "اتصال سرتاسری رمزنگاری‌شده است و هیچ سرور واسطی " +
                                    "متن پیام‌ها را نمی‌بیند یا ذخیره نمی‌کند."
                            if (err != null) showStatusError(err)
                            else statusError.visibility = View.GONE
                        }
                    }
                }
            }
        }
        refreshStatus()
        // وضعیت زنده: هر ۵ ثانیه تا وقتی این صفحه باز است
        val poll = object : Runnable {
            override fun run() {
                if (gen != generation) return
                refreshStatus()
                handler.postDelayed(this, 5_000)
            }
        }
        handler.postDelayed(poll, 5_000)

        val offerInput = input("کد جفت‌سازی (aimassages-pair:…)", lines = 2, ltr = true)
        box.addView(margins(offerInput, 0, 14, 0, 8))
        val pairBtn = primaryButton("جفت‌سازی با ایجنت") {}
        val refreshBtn = ghostButton("بررسی دوباره وضعیت") { refreshStatus() }
        val unpairBtn = ghostButton("لغو جفت‌سازی", danger = true) {
            confirm(
                "لغو جفت‌سازی",
                "اتصال ایجنت قطع می‌شود و برای اتصال دوباره کد تازه لازم است. ادامه می‌دهی؟",
                "لغو جفت‌سازی", danger = true
            ) {
                io.execute {
                    NativeCore.peerStartSafe(PeerService.peerDir(this))
                    NativeCore.peerUnpairSafe()
                    runOnUiThread {
                        toast("جفت‌سازی لغو شد")
                        refreshStatus()
                    }
                }
            }
        }
        pairBtn.setOnClickListener {
            val offer = offerInput.text.toString().trim()
            when {
                offer.isEmpty() -> {
                    showStatusError("اول کد جفت‌سازی را بچسبان.")
                    toast("اول کد جفت‌سازی را بچسبان")
                }
                !offer.startsWith("aimassages-pair:") -> {
                    showStatusError(
                        "این کد قالب جفت‌سازی Ai Massages نیست؛ کد باید با " +
                            "aimassages-pair: شروع شود. کد تازه از ایجنت بگیر."
                    )
                }
                else -> {
                    pairingInProgress = true
                    pairBtn.isEnabled = false
                    pairBtn.text = "در حال جفت‌سازی…"
                    statusTitle.text = "◐ در حال جفت‌سازی با ایجنت…"
                    statusDetail.text = "دست‌دهی رمزنگاری‌شده از راه رله در جریان است؛ " +
                        "اینترنت گوشی را بررسی کن و صبر کن."
                    statusError.visibility = View.GONE
                    io.execute {
                        NativeCore.peerStartSafe(PeerService.peerDir(this))
                        val result = runCatching {
                            JSONObject(NativeCore.peerPairSafe(offer))
                        }.getOrDefault(JSONObject())
                        runOnUiThread {
                            pairingInProgress = false
                            pairBtn.isEnabled = true
                            pairBtn.text = "جفت‌سازی با ایجنت"
                            if (result.optBoolean("ok")) {
                                offerInput.setText("")
                                PeerService.start(this)
                                toast("جفت‌سازی انجام شد")
                                statusError.visibility = View.GONE
                            } else {
                                val err = result.optString("error")
                                    .takeIf { it.isNotBlank() && it != "null" }
                                    ?: "جفت‌سازی انجام نشد؛ کد شاید منقضی شده باشد. " +
                                    "کد تازه از ایجنت بگیر و دوباره تلاش کن."
                                showStatusError(err)
                                toast(err, long = true)
                            }
                            refreshStatus()
                        }
                    }
                }
            }
        }
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pairBtn)
            addView(Space(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10), 1)
            })
            addView(refreshBtn)
        })
        box.addView(margins(unpairBtn, 0, 10, 0, 0))
        box.addView(sectionTitle("رله سفارشی (Cloudflare خودت)"))
        box.addView(label(
            "آدرس Worker خودت را این‌جا بده تا همین نود کنار رله‌های عمومی " +
                "فعال شود؛ هیچ رله شخصی‌ای داخل اپ منتشرشونده نیست. " +
                "مثال: https://ai-massages-relay.example.workers.dev",
            14f, p.text
        ).apply {
            background = cardDrawable(20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        })
        val relayInput = input("https://…workers.dev", AppStore.customRelay(this),
            ltr = true, inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        box.addView(margins(relayInput, 0, 10, 0, 8))
        box.addView(primaryButton("فعال‌کردن رله سفارشی") {
            val url = relayInput.text.toString().trim()
            if (url.isBlank()) {
                toast("اول آدرس رله را وارد کن")
            } else io.execute {
                NativeCore.peerStartSafe(PeerService.peerDir(this))
                val res = runCatching { JSONObject(NativeCore.peerAddRelaySafe(url)) }
                    .getOrDefault(JSONObject())
                runOnUiThread {
                    if (res.optBoolean("ok")) {
                        AppStore.setCustomRelay(this, url)
                        PeerService.start(this)
                        toast("رله سفارشی فعال شد: ${res.optString("relay")}", long = true)
                        refreshStatus()
                    } else {
                        toast(res.optString("error").ifBlank { "فعال‌سازی رله نشد" }, long = true)
                    }
                }
            }
        })
        box.addView(margins(ghostButton("معافیت از بهینه‌سازی باتری (اتصال همیشه پیوسته)") {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:$packageName"))
                )
            }.onFailure {
                runCatching {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }, 0, 10, 0, 0))
        box.addView(margins(settingRow("وضعیت صف ارسال",
            "${Jalali.faNum(SendQueueService.pendingCount(this))} پیام در انتظار",
            R.drawable.ic_send) { go(Screen.Queue) }, 0, 14, 0, 0))
    }

    // ---------- اسپم و تبلیغاتی ----------

    private fun showSpamRules() {
        content.addView(headerBar("اسپم و تبلیغاتی", "قوانین تشخیص روی گوشی", showBack = true))
        val (scroll, box) = scrollBox()
        content.addView(scroll)
        box.addView(label(
            "پیام تبلیغاتی خودکار به بخش «اسپم و تبلیغاتی» می‌رود، اعلان نمی‌دهد " +
                "و حذف نمی‌شود. پیام بانکی و کد تأیید با کلیدواژه‌های امن هرگز " +
                "خودکار اسپم نمی‌شود. هر گفتگو را می‌توانی از منویش برگردانی؛ " +
                "برگردانده‌ها در فهرست سفید می‌مانند.",
            14f, p.textSecondary
        ).apply { setPadding(dp(4), dp(6), dp(4), dp(6)) })
        box.addView(toggleRow("تشخیص خودکار", "بر اساس قوانین زیر",
            AppStore.spamAutoEnabled(this)) { AppStore.setSpamAutoEnabled(this, it) })

        box.addView(sectionTitle("کلیدواژه‌های تبلیغاتی (هر خط یکی)"))
        val keywords = input("کلیدواژه‌ها", AppStore.spamKeywords(this).joinToString("\n"),
            lines = 5)
        box.addView(keywords)
        box.addView(sectionTitle("پیشوند/شماره فرستنده خدماتی (هر خط یکی)"))
        val senders = input("مثل 5000", AppStore.spamSenders(this).joinToString("\n"),
            lines = 3, ltr = true)
        box.addView(senders)
        box.addView(sectionTitle("کلیدواژه‌های امن بانکی/OTP (هرگز اسپم نشود)"))
        val safe = input("کلیدواژه‌های امن", AppStore.safeKeywords(this).joinToString("\n"),
            lines = 4)
        box.addView(safe)
        box.addView(margins(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(primaryButton("ذخیره قوانین") {
                fun linesOf(e: EditText) = e.text.toString().split('\n')
                    .map { it.trim() }.filter { it.isNotEmpty() }
                AppStore.setSpamRules(this@MainActivity,
                    linesOf(keywords), linesOf(senders), linesOf(safe))
                toast("قوانین اسپم ذخیره شد")
            })
            addView(Space(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10), 1)
            })
            addView(ghostButton("بازنشانی پیش‌فرض") {
                confirm("بازنشانی قوانین",
                    "قوانین به حالت پیش‌فرض برمی‌گردد. ادامه می‌دهی؟", "بازنشانی") {
                    AppStore.resetSpamRules(this@MainActivity)
                    render()
                }
            })
        }, 0, 14, 0, 0))

        box.addView(sectionTitle("شماره‌های اسپم دستی"))
        val manualBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(manualBox)
        fun renderManual() {
            manualBox.removeAllViews()
            val manual = AppStore.spamManual(this)
            if (manual.isEmpty()) manualBox.addView(
                label("شماره اسپم دستی نیست.", 14f, p.textSecondary)
                    .apply { setPadding(dp(4), dp(6), dp(4), dp(6)) })
            manual.sorted().forEach { addr ->
                val row = settingRow(addr, "در اسپم و تبلیغاتی است", R.drawable.ic_spam)
                row.addView(ghostButton("برگردان") {
                    AppStore.setSpam(this, addr, false)
                    toast("به پیام‌ها برگشت")
                    renderManual()
                })
                manualBox.addView(row)
            }
        }
        renderManual()
        val addInput = input("افزودن شماره به اسپم", ltr = true,
            inputType = InputType.TYPE_CLASS_PHONE)
        box.addView(margins(addInput, 0, 10, 0, 8))
        box.addView(ghostButton("افزودن به اسپم") {
            val n = addInput.text.toString().trim()
            if (n.isBlank()) toast("شماره را وارد کن")
            else {
                AppStore.setSpam(this, n, true)
                addInput.setText("")
                renderManual()
            }
        })

        box.addView(sectionTitle("فهرست سفید (برگردانده‌شده‌ها)"))
        val white = AppStore.spamWhitelist(this)
        if (white.isEmpty()) {
            box.addView(label("فهرست سفید خالی است.", 14f, p.textSecondary)
                .apply { setPadding(dp(4), dp(6), dp(4), dp(6)) })
        }
        white.sorted().forEach { addr ->
            val row = settingRow(addr, "هرگز خودکار اسپم نمی‌شود", R.drawable.ic_check)
            row.addView(ghostButton("حذف از سفید") {
                AppStore.setSpam(this, addr, true)
                toast("از فهرست سفید حذف و به اسپم منتقل شد")
                render()
            })
            box.addView(row)
        }
        box.addView(margins(primaryButton("دیدن بخش اسپم و تبلیغاتی") {
            go(Screen.Home(Section.SPAM))
        }, 0, 16, 0, 0))
    }

    // ---------- بلاک ----------

    private fun showBlockedList() {
        content.addView(headerBar("شماره‌های بلاک‌شده", "رفع بلاک از همین‌جا", showBack = true))
        val (scroll, box) = scrollBox()
        content.addView(scroll)
        box.addView(label(
            "پیامک شماره بلاک‌شده حذف نمی‌شود؛ خوانده‌شده علامت می‌خورد، " +
                "اعلان نمی‌دهد و در بخش بلاک‌شده‌ها می‌نشیند.",
            14f, p.textSecondary
        ).apply { setPadding(dp(4), dp(6), dp(4), dp(6)) })

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(listBox)
        fun renderList() {
            listBox.removeAllViews()
            val blocked = AppStore.blocked(this)
            if (blocked.isEmpty()) listBox.addView(
                label("شماره بلاک‌شده‌ای نیست.", 14f, p.textSecondary)
                    .apply { setPadding(dp(4), dp(8), dp(4), dp(8)) })
            blocked.sorted().forEach { addr ->
                val row = settingRow(contactName(addr), addr, R.drawable.ic_block)
                row.addView(ghostButton("رفع بلاک") {
                    AppStore.setBlocked(this, addr, false)
                    toast("بلاک $addr برداشته شد")
                    renderList()
                })
                listBox.addView(row)
            }
        }
        renderList()

        val addInput = input("افزودن شماره به بلاک", ltr = true,
            inputType = InputType.TYPE_CLASS_PHONE)
        box.addView(margins(addInput, 0, 12, 0, 8))
        box.addView(ghostButton("بلاک‌کردن شماره") {
            val n = addInput.text.toString().trim()
            if (n.isBlank()) toast("شماره را وارد کن")
            else confirm("بلاک شماره",
                "پیامک‌های $n دیگر اعلان نمی‌دهند. بلاک شود؟", "بلاک", danger = true) {
                AppStore.setBlocked(this, n, true)
                addInput.setText("")
                renderList()
            }
        })

        box.addView(sectionTitle("پیام‌های خاص بلاک‌شده"))
        val blockedMsgCount = AppStore.blockedMessages(this).size
        box.addView(settingRow(
            "${Jalali.faNum(blockedMsgCount)} پیام خاص پنهان است",
            "از منوی طولانی‌فشار پیام بلاک شده‌اند", R.drawable.ic_block
        ))
        if (blockedMsgCount > 0) {
            box.addView(margins(ghostButton("رفع بلاک همه پیام‌های خاص") {
                confirm("رفع بلاک پیام‌ها",
                    "همه پیام‌های خاص بلاک‌شده دوباره در گفتگو دیده می‌شوند. ادامه می‌دهی؟",
                    "رفع بلاک") {
                    AppStore.blockedMessages(this).toList().forEach { id ->
                        id.toLongOrNull()?.let { AppStore.setMessageBlocked(this, it, false) }
                    }
                    toast("بلاک پیام‌های خاص برداشته شد")
                    render()
                }
            }, 0, 10, 0, 0))
        }
        box.addView(margins(primaryButton("دیدن بخش بلاک‌شده‌ها") {
            go(Screen.Home(Section.BLOCKED))
        }, 0, 16, 0, 0))
    }

    // ---------- ارسال انبوه داخل اپ ----------

    private fun parseRecipients(raw: String): Triple<List<String>, List<String>, Int> {
        val parts = raw.split('\n', ',', '،', ';', ' ')
            .map { it.trim() }.filter { it.isNotEmpty() }
        val valid = mutableListOf<String>()
        val invalid = mutableListOf<String>()
        var duplicates = 0
        val seen = mutableSetOf<String>()
        parts.forEach { part ->
            val n = AppStore.norm(part)
            val ok = n.matches(Regex("""\+?\d{10,15}""")) ||
                n.matches(Regex("""0\d{10}"""))
            if (!ok) invalid += part
            else if (!seen.add(n)) duplicates++
            else valid += part
        }
        return Triple(valid, invalid, duplicates)
    }

    /** برآورد دقیقه صف با فاصله تنظیم‌شده کاربر و سقف ۳۰/ساعت و ۲۰۰/روز. */
    private fun bulkEstimateMinutes(count: Int, alreadyPending: Int): Long {
        val total = count + alreadyPending
        if (total == 0) return 0
        var minutes = 0.0
        var remaining = total
        var sentToday = 0
        while (remaining > 0) {
            val batchHour = min(remaining, min(NativeCore.perHour(), NativeCore.perDay() - sentToday))
            if (batchHour <= 0) {
                // سقف روز پر شد؛ ادامه فردا
                minutes += 24 * 60
                sentToday = 0
                continue
            }
            minutes += batchHour * AppStore.bulkIntervalSecs(this) / 60.0
            remaining -= batchHour
            sentToday += batchHour
            if (remaining > 0) {
                // تا ساعت بعد برای سقف ساعتی
                minutes += maxOf(0.0, 60 - batchHour * AppStore.bulkIntervalSecs(this) / 60.0)
            }
        }
        return ceil(minutes).toLong().coerceAtLeast(1)
    }

    private data class ContactChoice(val name: String, val number: String)

    /**
     * انتخاب چند مخاطب هم‌زمان برای ارسال انبوه: فهرست مخاطبان گوشی با
     * جست‌وجو و چک‌باکس، «انتخاب همه» (روی نتیجه جست‌وجو) و افزودن همه
     * انتخاب‌شده‌ها یکجا به گیرنده‌ها. انتخاب با جست‌وجو گم نمی‌شود.
     */
    private fun showBulkContactPicker(onAdd: (List<String>) -> Unit) {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 1)
            toast("اول دسترسی مخاطبان را بده", long = true)
            return
        }
        val gen = generation
        val selectedByNorm = mutableMapOf<String, String>()
        var all = listOf<ContactChoice>()
        var filtered = listOf<ContactChoice>()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassDrawable(28, thick = true)
            setPadding(dp(18), dp(16), dp(18), dp(14))
        }
        box.addView(label("انتخاب چند مخاطب", 18f, p.text, true))
        val countLabel = label("در حال خواندن مخاطبان…", 13.5f, p.textSecondary)
            .apply { setPadding(0, dp(4), 0, dp(8)) }
        box.addView(countLabel)
        val search = input("جست‌وجو در مخاطبان…")
        box.addView(search)
        val list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
            divider = null
            dividerHeight = 0
            layoutParams = LinearLayout.LayoutParams(-1, dp(320))
            contentDescription = "فهرست مخاطبان برای انتخاب چندتایی"
        }
        box.addView(list)
        val dialog = AlertDialog.Builder(this).setView(box).create()

        lateinit var addBtn: Button
        fun refreshCount() {
            countLabel.text = if (all.isEmpty()) "مخاطبی پیدا نشد."
            else "${Jalali.faNum(selectedByNorm.size)} مخاطب انتخاب شده از " +
                "${Jalali.faNum(all.size)} مخاطب"
            addBtn.text = "افزودن ${Jalali.faNum(selectedByNorm.size)} مخاطب به گیرنده‌ها"
            addBtn.isEnabled = selectedByNorm.isNotEmpty()
            addBtn.alpha = if (selectedByNorm.isNotEmpty()) 1f else 0.45f
        }
        fun applyFilter(q: String) {
            val nq = AppStore.normFa(q.trim())
            filtered = if (nq.isBlank()) all else all.filter {
                nq in AppStore.normFa(it.name) || nq in AppStore.norm(it.number)
            }
            list.adapter = ArrayAdapter(
                this, android.R.layout.simple_list_item_multiple_choice,
                filtered.map { "${it.name}\n${it.number}" }
            )
            filtered.forEachIndexed { i, c ->
                list.setItemChecked(i, AppStore.norm(c.number) in selectedByNorm)
            }
            refreshCount()
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            val c = filtered.getOrNull(pos) ?: return@setOnItemClickListener
            val n = AppStore.norm(c.number)
            if (list.isItemChecked(pos)) selectedByNorm[n] = c.number
            else selectedByNorm.remove(n)
            refreshCount()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) =
                applyFilter(s?.toString() ?: "")
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        box.addView(margins(ghostButton("انتخاب همه") {
            val allFilteredSelected = filtered.isNotEmpty() && filtered.all {
                AppStore.norm(it.number) in selectedByNorm
            }
            filtered.forEach { c ->
                val n = AppStore.norm(c.number)
                if (allFilteredSelected) selectedByNorm.remove(n)
                else selectedByNorm[n] = c.number
            }
            applyFilter(search.text.toString())
        }, 0, 8, 0, 0))
        addBtn = primaryButton("افزودن به گیرنده‌ها") {
            val numbers = selectedByNorm.values.toList()
            dialog.dismiss()
            if (numbers.isNotEmpty()) onAdd(numbers)
        }
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
            addView(ghostButton("لغو") { dialog.dismiss() })
            addView(Space(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10), 1)
            })
            addView(addBtn)
        })
        refreshCount()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()

        io.execute {
            val seen = mutableSetOf<String>()
            val loaded = mutableListOf<ContactChoice>()
            runCatching {
                contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER
                    ),
                    null, null,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val number = c.getString(1)?.trim().orEmpty()
                        if (number.isBlank()) continue
                        if (!seen.add(AppStore.norm(number))) continue
                        val name = c.getString(0)?.trim().orEmpty()
                            .ifBlank { number }
                        loaded += ContactChoice(name, number)
                    }
                }
            }
            runOnUiThread {
                if (gen != generation || !dialog.isShowing) return@runOnUiThread
                all = loaded
                applyFilter(search.text.toString())
            }
        }
    }

    private fun showBulk() {
        content.addView(headerBar("ارسال انبوه", "صف امن روی همین گوشی", showBack = true))
        simPickerRow { render() }?.let { content.addView(it) }
        val (scroll, box) = scrollBox()
        content.addView(scroll)
        box.addView(label(
            "همان صف امن ایجنت: فاصله ${Jalali.faNum(AppStore.bulkIntervalSecs(this))} ثانیه، " +
                "سقف ${Jalali.faNum(NativeCore.perHour())} در ساعت و " +
                "${Jalali.faNum(NativeCore.perDay())} در روز برای هر سیم؛ " +
                "توقف خودکار هنگام خطای اپراتور، cooldown و ادامه خودکار.",
            14.5f, p.text
        ).apply {
            background = cardDrawable(20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        })

        box.addView(sectionTitle("گیرنده‌ها (هر خط یک شماره)"))
        val recipients = input("09…\n09…", bulkRecipientsDraft, lines = 5, ltr = true,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        box.addView(recipients)
        box.addView(margins(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(primaryButton("انتخاب چند مخاطب") {
                showBulkContactPicker { numbers ->
                    val existing = parseRecipients(recipients.text.toString())
                        .first.map { AppStore.norm(it) }.toMutableSet()
                    val fresh = numbers.filter { existing.add(AppStore.norm(it)) }
                    val dup = numbers.size - fresh.size
                    if (fresh.isNotEmpty()) {
                        val prev = recipients.text.toString().trim()
                        recipients.setText(
                            if (prev.isBlank()) fresh.joinToString("\n")
                            else prev + "\n" + fresh.joinToString("\n")
                        )
                        recipients.setSelection(recipients.text.length)
                    }
                    toast(
                        "${Jalali.faNum(fresh.size)} مخاطب به گیرنده‌ها اضافه شد" +
                            if (dup > 0) "؛ ${Jalali.faNum(dup)} تکراری بود" else "",
                        long = true
                    )
                }
            })
            addView(Space(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10), 1)
            })
            addView(ghostButton("افزودن تکی از مخاطبان") {
                bulkRecipientsDraft = recipients.text.toString()
                pendingContactForBulk = true
                runCatching {
                    startActivityForResult(
                        Intent(Intent.ACTION_PICK,
                            ContactsContract.CommonDataKinds.Phone.CONTENT_URI), 3
                    )
                }
            })
        }, 0, 8, 0, 0))

        box.addView(sectionTitle("متن پیامک"))
        val body = input("متن پیامک انبوه", bulkTextDraft, lines = 4)
        box.addView(body)
        val summary = label("", 13.5f, p.textSecondary).apply {
            setPadding(dp(4), dp(10), dp(4), dp(4))
        }
        box.addView(summary)

        fun refreshSummary() {
            bulkRecipientsDraft = recipients.text.toString()
            bulkTextDraft = body.text.toString()
            val (valid, invalid, dup) = parseRecipients(recipients.text.toString())
            val blockedCount = valid.count { AppStore.isBlocked(this, it) }
            val text = body.text.toString()
            summary.text = buildString {
                append("گیرنده معتبر یکتا: ${Jalali.faNum(valid.size)}")
                if (dup > 0) append("، تکراری حذف‌شده: ${Jalali.faNum(dup)}")
                if (invalid.isNotEmpty()) append("، نامعتبر: ${Jalali.faNum(invalid.size)}")
                if (blockedCount > 0) append("، بلاک‌شده (ارسال نمی‌شود): ${Jalali.faNum(blockedCount)}")
                if (text.isNotBlank()) {
                    append("\nمتن: ${Jalali.faNum(text.length)} نویسه، ")
                    append("${Jalali.faNum(smsSegments(text))} بخش برای هر گیرنده")
                }
                val pending = SendQueueService.pendingCount(this@MainActivity)
                if (pending > 0) append("\nدر صف فعلی: ${Jalali.faNum(pending)} پیام")
            }
        }
        val watcher = object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refreshSummary()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        }
        recipients.addTextChangedListener(watcher)
        body.addTextChangedListener(watcher)
        refreshSummary()

        box.addView(margins(primaryButton("پیش‌نمایش و تأیید") {
            val (valid, invalid, dup) = parseRecipients(recipients.text.toString())
            val text = body.text.toString().trim()
            val targets = valid.filter { !AppStore.isBlocked(this, it) }
            when {
                valid.isEmpty() -> toast("گیرنده معتبری نیست؛ شماره‌ها را بررسی کن", long = true)
                text.isEmpty() -> toast("متن پیامک را وارد کن")
                targets.isEmpty() -> toast("همه گیرنده‌ها بلاک‌شده‌اند", long = true)
                else -> {
                    val pending = SendQueueService.pendingCount(this)
                    val estimate = bulkEstimateMinutes(targets.size, pending)
                    val simName = sims().firstOrNull { it.first == selectedSubId }?.second
                        ?: "سیم پیش‌فرض"
                    confirm(
                        "پیش‌نمایش ارسال انبوه",
                        buildString {
                            append("گیرنده: ${Jalali.faNum(targets.size)} شماره یکتا")
                            append("\nسیم‌کارت: $simName")
                            append("\nبخش پیامک هر گیرنده: ${Jalali.faNum(smsSegments(text))}")
                            if (dup > 0) append("\nتکراری حذف‌شده: ${Jalali.faNum(dup)}")
                            if (invalid.isNotEmpty()) {
                                append("\nنامعتبر (ارسال نمی‌شود): ${Jalali.faNum(invalid.size)}")
                                append("\n${invalid.take(5).joinToString("، ")}")
                            }
                            val blockedCount = valid.size - targets.size
                            if (blockedCount > 0) {
                                append("\nبلاک‌شده (ارسال نمی‌شود): ${Jalali.faNum(blockedCount)}")
                            }
                            if (pending > 0) append("\nپیام در صف فعلی: ${Jalali.faNum(pending)}")
                            append("\nبرآورد پایان صف: حدود ${Jalali.faNum(estimate.toInt())} دقیقه")
                            append("\nفاصله ${Jalali.faNum(AppStore.bulkIntervalSecs(this@MainActivity))} ثانیه، ")
                            append("سقف ${Jalali.faNum(NativeCore.perHour())}/ساعت و ")
                            append("${Jalali.faNum(NativeCore.perDay())}/روز هر سیم")
                            append("\n\nمتن:\n$text")
                            append("\n\nنمونه گیرنده‌ها: ${targets.take(5).joinToString("، ")}")
                            if (targets.size > 5) append(" و ${Jalali.faNum(targets.size - 5)} شماره دیگر")
                        },
                        "تأیید و شروع صف"
                    ) {
                        val queued = SendQueueService.enqueueBulk(
                            this, selectedSubId, targets, text
                        )
                        bulkRecipientsDraft = ""
                        bulkTextDraft = ""
                        toast("${Jalali.faNum(queued)} پیامک وارد صف امن شد", long = true)
                        go(Screen.Queue)
                    }
                }
            }
        }, 0, 14, 0, 0))
        box.addView(margins(ghostButton("وضعیت صف ارسال") { go(Screen.Queue) }, 0, 10, 0, 0))
        content.addView(bottomNav("bulk"))
    }

    // ---------- وضعیت صف ----------

    private fun showQueue() {
        val gen = generation
        content.addView(headerBar("صف ارسال", "صف امن انبوه", showBack = true))
        val (scroll, box) = scrollBox()
        content.addView(scroll)
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(28)   // محتوا مات، نه شیشه
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        val statusTitle = label("در حال خواندن وضعیت صف…", 17f, p.text, true)
        val statusDetail = label("", 14.5f, p.textSecondary).apply {
            setPadding(0, dp(8), 0, 0)
        }
        statusCard.addView(statusTitle)
        statusCard.addView(statusDetail)
        box.addView(statusCard)

        val pauseBtn = ghostButton("توقف صف") {}
        val resumeBtn = primaryButton("ادامه صف") {}
        val cancelBtn = ghostButton("لغو همه پیام‌های صف", danger = true) {
            confirm(
                "لغو صف",
                "همه پیام‌های منتظر از صف حذف می‌شوند؛ پیام در حال ارسال به اپراتور برنمی‌گردد. ادامه می‌دهی؟",
                "لغو صف", danger = true
            ) {
                val n = SendQueueService.cancelAll(this)
                toast("${Jalali.faNum(n)} پیام از صف حذف شد")
            }
        }
        pauseBtn.setOnClickListener {
            SendQueueService.pause(this)
            toast("صف متوقف شد؛ پیام‌ها در صف می‌مانند")
        }
        resumeBtn.setOnClickListener {
            SendQueueService.unpause(this)
            toast("صف ادامه یافت")
        }
        box.addView(margins(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pauseBtn)
            addView(Space(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10), 1)
            })
            addView(resumeBtn)
        }, 0, 14, 0, 0))
        box.addView(margins(cancelBtn, 0, 10, 0, 0))
        box.addView(margins(primaryButton("ارسال انبوه تازه") { go(Screen.Bulk) },
            0, 14, 0, 0))
        box.addView(label(
            "سیاست صف: فاصله ${Jalali.faNum(AppStore.bulkIntervalSecs(this))} ثانیه بین " +
                "ارسال‌های هر سیم، سقف ${Jalali.faNum(NativeCore.perHour())} در ساعت و " +
                "${Jalali.faNum(NativeCore.perDay())} در روز هر سیم. هنگام خطای اپراتور " +
                "صف خودکار متوقف می‌شود، پس از cooldown " +
                "(${Jalali.faNum((NativeCore.cooldown() / 60).toInt())} دقیقه) خودش ادامه می‌یابد " +
                "و پس از سه توقف پیاپی به تو خبر می‌دهد.",
            14f, p.text
        ).apply {
            background = cardDrawable(20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            val lp = LinearLayout.LayoutParams(-1, -2)
            lp.setMargins(0, dp(16), 0, dp(6))
            layoutParams = lp
        })

        fun refresh() {
            val st = SendQueueService.status(this)
            val now = System.currentTimeMillis()
            statusTitle.text = when {
                st.pending == 0 -> "✓ صف خالی است"
                st.paused -> "⏸ صف متوقف است"
                st.cooldownUntil > now -> "◐ صف در استراحت (cooldown) است"
                st.running -> "● صف در حال ارسال است"
                else -> "◐ صف منتظر شروع است"
            }
            statusDetail.text = buildString {
                append("پیام در انتظار: ${Jalali.faNum(st.pending)}")
                st.nextTo?.let { append("\nگیرنده بعدی: $it") }
                append("\nارسال‌شده ساعت اخیر (مجموع سیم‌ها): ${Jalali.faNum(st.sentLastHour)} از ")
                append(Jalali.faNum(NativeCore.perHour()))
                append("\nارسال‌شده امروز (مجموع سیم‌ها): ${Jalali.faNum(st.sentToday)} از ")
                append(Jalali.faNum(NativeCore.perDay()))
                if (st.cooldownUntil > now) {
                    val mins = ceil((st.cooldownUntil - now) / 60_000.0).toInt()
                    append("\nادامه خودکار تا حدود ${Jalali.faNum(mins)} دقیقه دیگر")
                }
                if (st.consecutiveStops > 0) {
                    append("\nتوقف پیاپی: ${Jalali.faNum(st.consecutiveStops)} از ۳")
                }
                if (st.lastErrorFa.isNotBlank()) {
                    append("\nآخرین وضعیت/خطا: ${st.lastErrorFa}")
                }
                if (st.pending > 0) {
                    append("\nبرآورد پایان: حدود ")
                    append(Jalali.faNum(bulkEstimateMinutes(st.pending, 0).toInt()))
                    append(" دقیقه")
                }
            }
            pauseBtn.isEnabled = st.pending > 0 && !st.paused
            resumeBtn.isEnabled = st.pending > 0 && st.paused
            cancelBtn.isEnabled = st.pending > 0
        }
        refresh()
        val poll = object : Runnable {
            override fun run() {
                if (gen != generation) return
                refresh()
                handler.postDelayed(this, 2_000)
            }
        }
        handler.postDelayed(poll, 2_000)
        content.addView(bottomNav("queue"))
    }

    // ---------- ارتباط مستقیم با ایجنت ----------

    private var voiceRecorder: android.media.MediaRecorder? = null
    private var voiceFile: java.io.File? = null
    private var voicePlayer: android.media.MediaPlayer? = null

    private fun agentChatSend(text: String, attName: String = "", attMime: String = "",
                              attBase64: String = "", attPath: String = "") {
        val id = "user-${System.currentTimeMillis()}"
        val msg = JSONObject().apply {
            put("id", id); put("from", "user"); put("text", text)
            put("ts", System.currentTimeMillis()); put("status", "queued")
            if (attName.isNotBlank()) {
                put("attachment_name", attName); put("attachment_mime", attMime)
                if (attPath.isNotBlank()) put("attachment_path", attPath)
            }
        }
        AppStore.addAgentChat(this, msg)
        io.execute {
            val event = JSONObject().apply {
                put("id", id); put("type", "agent_chat"); put("text", text)
                put("ts", System.currentTimeMillis())
                if (attName.isNotBlank()) put("attachment", JSONObject().apply {
                    put("name", attName); put("mime", attMime)
                    put("data_base64", attBase64)
                })
            }
            NativeCore.peerStartSafe(PeerService.peerDir(this))
            val ok = NativeCore.peerQueueEventSafe(event.toString())
            PeerService.start(this)
            runOnUiThread {
                // بدون float notification: وضعیت تحویل زیر خود پیام دیده می‌شود.
                if (screen is Screen.AgentChat) render()
            }
        }
    }

    /**
     * کلیر کل چت ایجنت: با تأیید کاربر، تاریخچه و پیوست‌های محلی پاک
     * می‌شود و از راه پروتکل peer به ایجنت اطلاع داده می‌شود پیام‌های
     * داده‌شده به او را هم پاک کند. پیامک‌های گوشی دست نمی‌خورند.
     */
    private fun clearAgentChat() {
        val count = AppStore.agentChat(this).length()
        if (count == 0) {
            toast("چت ایجنت خالی است")
            return
        }
        confirm(
            "پاک‌کردن کل چت ایجنت",
            "${Jalali.faNum(count)} پیام این گفتگو و پیوست‌هایش از گوشی پاک " +
                "می‌شود و به ایجنت هم اطلاع داده می‌شود پیام‌هایی را که به او " +
                "داده‌ای پاک کند. پیامک‌های گوشی پاک نمی‌شوند. ادامه می‌دهی؟",
            "پاک‌کردن همه", danger = true
        ) {
            io.execute {
                val cleared = AppStore.clearAgentChat(this@MainActivity)
                // پیوست‌های محلی چت ایجنت (عکس/ویس/فایل) هم پاک می‌شوند
                cleared.attachmentPaths.forEach { path ->
                    runCatching { java.io.File(path).delete() }
                }
                runCatching {
                    java.io.File(filesDir, "agent_chat").listFiles()
                        ?.forEach { it.delete() }
                }
                // اطلاع به ایجنت از راه outbox رمزنگاری‌شده peer؛ در صف
                // بعد از پیام‌های قبلی می‌نشیند تا ترتیب حفظ شود
                PeerLink.deliverAgentChatClear(
                    this@MainActivity, cleared.userMessageIds
                )
                runOnUiThread {
                    toast(
                        "چت ایجنت پاک شد؛ به ایجنت هم اطلاع داده شد",
                        long = true
                    )
                    if (screen is Screen.AgentChat) render()
                }
            }
        }
    }

    private fun sendAgentAttachment(uri: Uri) {
        io.execute {
            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
            var name = "file"
            runCatching {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
                }
            }
            val bytes = runCatching {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            runOnUiThread {
                when {
                    bytes == null -> toast("فایل خوانده نشد", long = true)
                    bytes.size > 100_000_000 ->
                        toast("پیوست بزرگ‌تر از سقف عملی ۱۰۰ مگابایت است", long = true)
                    else -> {
                        val dir = java.io.File(filesDir, "agent_chat").apply { mkdirs() }
                        val f = java.io.File(dir,
                            "${System.currentTimeMillis()}_" +
                                name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                        f.writeBytes(bytes)
                        agentChatSend("", name, mime,
                            android.util.Base64.encodeToString(
                                bytes, android.util.Base64.NO_WRAP),
                            f.absolutePath)
                    }
                }
            }
        }
    }

    /**
     * ضبط ویس تب ایجنت: بار اول شروع، بار دوم پایان و ارسال.
     * onRecordingChanged وضعیت واقعی ضبط را برای ظاهر دکمه میکروفون خبر می‌دهد.
     */
    private fun toggleVoiceRecord(onRecordingChanged: (Boolean) -> Unit) {
        if (voiceRecorder != null) {
            val f = voiceFile
            runCatching { voiceRecorder?.stop() }
            runCatching { voiceRecorder?.release() }
            voiceRecorder = null
            onRecordingChanged(false)
            if (f != null && f.exists() && f.length() in 1..100_000_000) {
                val bytes = f.readBytes()
                agentChatSend("", f.name, "audio/mp4",
                    android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
                    f.absolutePath)
            } else toast("ضبط ویس انجام نشد", long = true)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 8)
            toast("اول دسترسی میکروفون را بده")
            onRecordingChanged(false)
            return
        }
        val dir = java.io.File(filesDir, "agent_chat").apply { mkdirs() }
        val f = java.io.File(dir, "voice-${System.currentTimeMillis()}.m4a")
        voiceFile = f
        val rec = if (Build.VERSION.SDK_INT >= 31) android.media.MediaRecorder(this)
            else @Suppress("DEPRECATION") android.media.MediaRecorder()
        runCatching {
            rec.setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC)
            rec.setOutputFile(f.absolutePath)
            rec.prepare(); rec.start()
            voiceRecorder = rec
            onRecordingChanged(true)
        }.onFailure {
            runCatching { rec.release() }
            onRecordingChanged(false)
            toast("ضبط ویس شروع نشد", long = true)
        }
    }

    private fun openAgentAttachment(path: String, mime: String) {
        val f = java.io.File(path)
        if (!f.exists()) { toast("فایل روی گوشی نیست"); return }
        if (mime.startsWith("audio/")) {
            runCatching {
                voicePlayer?.release()
                voicePlayer = android.media.MediaPlayer().apply {
                    setDataSource(path); prepare(); start()
                }
                toast("در حال پخش ویس")
            }.onFailure { toast("پخش ویس نشد", long = true) }
            return
        }
        val uri = Uri.parse("content://ir.smspeer.app.files/${f.name}")
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        }.onFailure { toast("اپی برای بازکردن این فایل نیست", long = true) }
    }

    private fun showAgentChat() {
        val gen = generation
        content.addView(headerBar(
            "ارتباط با ایجنت", "مکالمه مستقیم، بدون ربات و واتس‌اپ", showBack = true,
            actions = listOf(
                iconButton(
                    R.drawable.ic_delete, "پاک‌کردن کل چت ایجنت", tint = p.error
                ) { clearAgentChat() },
                iconButton(R.drawable.ic_info, "وضعیت اتصال") {
                    go(Screen.Agent)
                },
                iconButton(R.drawable.ic_more, "سایر موارد") { go(Screen.Other) }
            )
        ))
        val (scroll, box) = scrollBox(pinchZoom = true)
        content.addView(scroll)
        box.addView(label(
            "ببین، این‌جا خودمونی‌ترین جای اپه؛ مستقیم با ایجنتت حرف می‌زنی، " +
                "هرچی بگی همون‌جا برات انجام می‌ده! عکس و فیلم و ویس و موزیک و " +
                "فایل هم تا ۱۰۰ مگ می‌تونی بفرستی، همه‌اش رمزنگاری‌شده می‌ره و " +
                "هیچ‌کس وسط راه فضولی نمی‌کنه. اگه یه وقت نتت قطع بود هم غصه " +
                "نخور؛ پیامت تو صف می‌مونه و به محض وصل شدن می‌رسه و تیک " +
                "تحویلش رو همین‌جا می‌بینی. فقط مکالمه زنده تلفنی نداریم؛ " +
                "ویس بفرست، جواب صوتی بگیر، تقریباً همون حسه!",
            14f, p.text
        ).apply {
            background = cardDrawable(20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        })
        val arr = AppStore.agentChat(this)
        if (arr.length() == 0) {
            box.addView(label("هنوز پیامی نیست؛ اولین دستور را بفرست.", 15f, p.textSecondary)
                .apply { gravity = Gravity.CENTER; setPadding(dp(16), dp(28), dp(16), dp(28)) })
        }
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val mine = m.optString("from") == "user"
            val attName = m.optString("attachment_name")
            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(if (mine) p.bubbleOut else p.bubbleIn)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), p.divider)
                }
                setPadding(dp(14), dp(10), dp(14), dp(10))
                val lp = LinearLayout.LayoutParams(-2, -2)
                lp.gravity = if (mine) Gravity.START else Gravity.END
                lp.setMargins(dp(6), dp(4), dp(6), dp(4))
                layoutParams = lp
            }
            if (m.optString("text").isNotBlank()) {
                bubble.addView(label(m.optString("text"), 15.5f,
                    if (mine) p.bubbleOutText else p.text))
            }
            if (attName.isNotBlank()) {
                val mime = m.optString("attachment_mime")
                val icon = when {
                    mime.startsWith("image/") -> "🖼"
                    mime.startsWith("video/") -> "🎬"
                    mime.startsWith("audio/") -> "🎙"
                    else -> "📎"
                }
                bubble.addView(label("$icon $attName", 14f,
                    if (mine) p.bubbleOutText else p.accent, true).apply {
                    setPadding(0, dp(4), 0, dp(2))
                    isFocusable = true
                    contentDescription = "بازکردن پیوست $attName"
                    setOnClickListener {
                        openAgentAttachment(m.optString("attachment_path"), mime)
                    }
                })
            }
            bubble.addView(label(
                Jalali.time(m.optLong("ts")) +
                    if (mine) " · " + when (m.optString("status")) {
                        "delivered" -> "تحویل شد ✓"
                        else -> "در صف تحویل"
                    } else "",
                11f, if (mine) p.bubbleOutText else p.textSecondary
            ))
            box.addView(bubble)
        }
        // تازه‌سازی دوره‌ای برای پاسخ ایجنت و ack تحویل پیام خود کاربر
        val snapshot = arr.toString()
        val poll = object : Runnable {
            override fun run() {
                if (gen != generation) return
                io.execute {
                    val st = runCatching {
                        JSONObject(NativeCore.peerStatusSafe())
                    }.getOrDefault(JSONObject())
                    val acked = mutableSetOf<String>()
                    val ackArr = st.optJSONArray("acked_ids")
                    if (ackArr != null) {
                        for (i in 0 until ackArr.length()) acked += ackArr.optString(i)
                    }
                    AppStore.markAgentChatDelivered(this@MainActivity, acked)
                    runOnUiThread {
                        if (gen != generation) return@runOnUiThread
                        if (AppStore.agentChat(this@MainActivity).toString() != snapshot) {
                            render(); return@runOnUiThread
                        }
                        handler.postDelayed(this, 2_000)
                    }
                }
            }
        }
        handler.postDelayed(poll, 2_000)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

        // کادر تایپ مثل واتس‌اپ: ارسال سمت راست، به‌علاوه و ویس سمت چپ.
        // جهت ردیف صریح LTR است تا در فارسی و انگلیسی جای دکمه‌ها ثابت بماند.
        val composeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL
            background = glassDrawable(28)
            elevation = dp(8).toFloat()
            setPadding(dp(8), dp(6), dp(8), dp(6))
            val lp = LinearLayout.LayoutParams(-1, -2)
            lp.setMargins(dp(12), dp(6), dp(12), dp(4))
            layoutParams = lp
        }
        val inputBox = EditText(this).apply {
            hint = "به ایجنت بگو…"
            textSize = sp(15.5f)
            setTextColor(p.text); setHintTextColor(p.textSecondary)
            background = null
            setPadding(dp(10), dp(10), dp(10), dp(10))
            maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            contentDescription = "پیام به ایجنت"
        }
        val plusBtn = iconButton(R.drawable.ic_plus, "پیوست عکس فیلم ویس موزیک فایل") {
            runCatching {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                            "image/*", "video/*", "audio/*", "application/*", "text/*"))
                    }, 7
                )
            }
        }
        // دکمه ویس داخل کادر تایپ؛ با شروع تایپ نرم ناپدید می‌شود و با خالی
        // شدن متن برمی‌گردد. هنگام ضبط همیشه دیده می‌شود تا بشود تمامش کرد.
        var recording = voiceRecorder != null
        val micBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            contentDescription = "ضبط ویس"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(11), dp(11), dp(11), dp(11))
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            isFocusable = true
        }
        val sendBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_send)
            setColorFilter(p.onAccent)
            contentDescription = "ارسال به ایجنت"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = focusableBg(GradientDrawable().apply {
                setColor(p.accent); shape = GradientDrawable.OVAL
            })
            elevation = dp(4).toFloat()
            isFocusable = true
        }

        fun refreshMicState(animate: Boolean = true) {
            val showMic = recording || inputBox.text.toString().isEmpty()
            // حالت ضبط واضح: دایره قرمز، آیکن سفید و ضربان نرم
            micBtn.setColorFilter(if (recording) Color.WHITE else p.accent)
            micBtn.background = focusableBg(GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (recording) p.error else Color.TRANSPARENT)
            })
            micBtn.contentDescription =
                if (recording) "در حال ضبط ویس؛ برای پایان و ارسال بزن" else "ضبط ویس"
            inputBox.hint = if (recording) "در حال ضبط ویس…" else "به ایجنت بگو…"
            micBtn.animate().cancel()
            if (recording && animationsEnabled()) {
                micBtn.animate().scaleX(1.14f).scaleY(1.14f)
                    .setDuration(520)
                    .withEndAction {
                        if (recording) micBtn.animate().scaleX(1f).scaleY(1f)
                            .setDuration(520)
                            .withEndAction { if (recording) refreshMicState(false) }
                            .start()
                    }
                    .start()
            } else {
                micBtn.scaleX = 1f; micBtn.scaleY = 1f
            }
            if (showMic) {
                if (micBtn.visibility != View.VISIBLE) {
                    micBtn.visibility = View.VISIBLE
                    if (animate && animationsEnabled()) {
                        micBtn.alpha = 0f; micBtn.scaleX = 0.6f; micBtn.scaleY = 0.6f
                        micBtn.animate().alpha(1f).scaleX(1f).scaleY(1f)
                            .setDuration(170).start()
                    } else micBtn.alpha = 1f
                }
            } else if (micBtn.visibility == View.VISIBLE) {
                if (animate && animationsEnabled()) {
                    micBtn.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f)
                        .setDuration(150)
                        .withEndAction {
                            if (inputBox.text.toString().isNotEmpty() && !recording) {
                                micBtn.visibility = View.GONE
                            }
                            micBtn.alpha = 1f; micBtn.scaleX = 1f; micBtn.scaleY = 1f
                        }
                        .start()
                } else {
                    micBtn.visibility = View.GONE
                }
            }
            // ارسال با متن پررنگ و بدون متن کم‌رنگ است، مثل واتس‌اپ
            val hasText = inputBox.text.toString().isNotBlank()
            sendBtn.alpha = if (hasText) 1f else 0.45f
        }
        micBtn.setOnClickListener { v ->
            haptic(v, strong = recording)
            toggleVoiceRecord { nowRecording ->
                recording = nowRecording
                refreshMicState()
            }
        }
        sendBtn.setOnClickListener { v ->
            val text = inputBox.text.toString().trim()
            if (text.isNotBlank()) {
                haptic(v)
                inputBox.setText("")
                agentChatSend(text)
            }
        }
        inputBox.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refreshMicState()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        // ترتیب LTR: چپ به‌علاوه و ویس، وسط متن، راست ارسال
        composeRow.addView(plusBtn)
        composeRow.addView(micBtn)
        composeRow.addView(inputBox)
        composeRow.addView(sendBtn)
        content.addView(composeRow)
        refreshMicState(animate = false)
        content.addView(bottomNav("agent"))
    }

    // ---------- درباره من ----------

    private fun showAbout() {
        content.addView(headerBar("درباره من", null, showBack = true))
        val (scroll, box) = scrollBox()
        content.addView(scroll)
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardDrawable(28)   // محتوا مات، نه شیشه
            setPadding(dp(22), dp(26), dp(22), dp(22))
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_launcher)
                contentDescription = "آیکون برنامه"
                scaleType = ImageView.ScaleType.FIT_CENTER
                elevation = dp(6).toFloat()
                layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
            })
            addView(label("ساخته شده توسط سازندهٔ اپ", 17f, p.text, true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, 0)
            })
            addView(label("اپ پیامک فارسی با ایجنت همتا", 15f, p.textSecondary).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            })
        })
        box.addView(sectionTitle("تماس"))
        listOf("you@example.com", "you@example.com").forEach { email ->
            val row = settingRow(email, "برای ارسال ایمیل لمس کن", R.drawable.ic_chat) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$email")))
                }.onFailure { copyText(email, "ایمیل") }
            }
            box.addView(row)
        }
        box.addView(sectionTitle("درباره اپ"))
        box.addView(label(
            "ببین، این اپ همون پیامک گوشیته، فقط خوش‌تیپ‌تر و باهوش‌تر! " +
                "پیام‌هات رو مرتب می‌کنه، تبلیغاتی‌ها رو می‌فرسته یه گوشه که " +
                "مزاحمت نشن، هرکی رو خواستی بلاک می‌کنی و گفتگوها رو بایگانی " +
                "می‌کنی. تازه یه ایجنت هم داره که با اجازه خودت می‌تونه پیام‌هات " +
                "رو بخونه یا برات پیامک بفرسته؛ اونم رمزنگاری‌شده، یعنی هیچ‌کس " +
                "وسط راه نمی‌تونه فضولی کنه و متن پیام‌هات روی هیچ سروری " +
                "نمی‌مونه. خلاصه خیالت راحت، گوشی دست خودته و فرمان دست توئه!",
            15.5f, p.text
        ).apply {
            background = cardDrawable(20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        })
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "—"
        box.addView(label("نسخه: $version", 13.5f, p.textSecondary).apply {
            setPadding(dp(4), dp(12), dp(4), dp(4))
        })
        box.addView(label("امروز: ${Jalali.fullDate(System.currentTimeMillis())}",
            13.5f, p.textSecondary).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
        })
    }
    private fun showOther() {
        content.addView(headerBar("سایر موارد", "بقیهٔ بخش‌های اپ", showBack = true))
        val (scroll, box) = scrollBox()
        content.addView(scroll)
        listOf(
            "ارسال انبوه" to Screen.Bulk,
            "صف ارسال" to Screen.Queue,
            "تنظیمات" to Screen.Settings,
            "تنظیمات ایجنت" to Screen.Agent,
            "تنظیمات پیام‌رسان" to Screen.Messenger,
            "بایگانی" to Screen.Home(Section.ARCHIVE),
            "اسپم و تبلیغاتی" to Screen.Home(Section.SPAM),
            "بلاک‌شده‌ها" to Screen.BlockedList,
            "قوانین اسپم" to Screen.SpamRules,
            "درباره من" to Screen.About,
        ).forEach { (title, target) ->
            box.addView(label(title, 16f, p.text, true).apply {
                background = cardDrawable(20)
                setPadding(dp(18), dp(16), dp(18), dp(16))
                isFocusable = true
                contentDescription = title
                pressSpring(this)
                setOnClickListener { haptic(it); go(target) }
            }.let { margins(it, 0, 6, 0, 0) })
        }
        content.addView(bottomNav("settings"))
    }


}

/** اکتیویتی SENDTO برای لینک‌های sms: و اشتراک‌گذاری متن. */
class ComposeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val to = intent?.data?.schemeSpecificPart?.substringBefore('?') ?: ""
        val text = intent?.getStringExtra("sms_body")
            ?: intent?.getStringExtra(Intent.EXTRA_TEXT) ?: ""
        // بدون ارسال خودکار: اپ اصلی باز می‌شود تا کاربر پیش‌نمایش و تأیید کند
        val main = Intent(this, MainActivity::class.java)
        startActivity(main)
        if (to.isNotBlank() || text.isNotBlank()) {
            Toast.makeText(
                this,
                if (to.isNotBlank()) "برای ارسال به $to از داخل Ai Massages تأیید کن"
                else "برای ارسال از داخل Ai Massages تأیید کن",
                Toast.LENGTH_LONG
            ).show()
        }
        finish()
    }
}
