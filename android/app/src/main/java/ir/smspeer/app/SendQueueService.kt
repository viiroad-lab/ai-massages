package ir.smspeer.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * صف ارسال انبوه امن برای سیم‌کارت ایران — همان صف ایجنت و داخل اپ.
 * سیاست: فاصله قابل تنظیم کاربر (AppStore.bulkIntervalSecs، پیش‌فرض ۸ ثانیه)،
 * سقف ۳۰/ساعت و ۲۰۰/روز هر سیم از هسته Rust؛
 * توقف خودکار هنگام خطای اپراتور، شروع دوباره پس از cooldown و
 * پس از سه توقف پیاپی بازخورد به کاربر از راه ایجنت.
 * صف روی گوشی پایدار است و با ری‌استارت اپ/گوشی ادامه می‌یابد.
 * توقف/ادامه/لغو دستی از داخل اپ و وضعیت کامل صف برای رابط و MCP.
 */
object SendQueueService {
    private const val PREFS = "send_queue"
    private val running = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor()

    data class Item(val subId: Int, val to: String, val text: String)

    data class Status(
        val pending: Int,
        val paused: Boolean,
        val running: Boolean,
        val consecutiveStops: Int,
        val cooldownUntil: Long,
        val lastErrorFa: String,
        val sentLastHour: Int,
        val sentToday: Int,
        val nextTo: String?,
    )

    fun enqueueBulk(context: Context, subId: Int, recipients: List<String>, text: String): Int {
        synchronized(this) {
            val queue = load(context)
            val batch = System.currentTimeMillis()
            recipients.forEachIndexed { i, to ->
                queue.put(JSONObject().apply {
                    put("sub", subId); put("to", to); put("text", text)
                    put("batch", batch); put("seq", i); put("queued_at", batch)
                })
            }
            save(context, queue)
        }
        resume(context)
        return recipients.size
    }

    fun pendingCount(context: Context): Int = synchronized(this) { load(context).length() }

    fun isPaused(context: Context): Boolean = prefs(context).getBoolean("paused", false)

    fun pause(context: Context) {
        prefs(context).edit().putBoolean("paused", true).apply()
    }

    fun unpause(context: Context) {
        prefs(context).edit().putBoolean("paused", false).apply()
        resume(context)
    }

    /** لغو همه پیام‌های منتظر صف (پیام در حال ارسال به اپراتور برنمی‌گردد). */
    fun cancelAll(context: Context): Int = synchronized(this) {
        val n = load(context).length()
        save(context, JSONArray())
        prefs(context).edit().putBoolean("paused", false).apply()
        n
    }

    fun status(context: Context, subId: Int = -1): Status {
        val queue = synchronized(this) { load(context) }
        val now = System.currentTimeMillis()
        val subs = if (subId >= 0) listOf(subId) else knownSubs(context, queue)
        var hour = 0
        var day = 0
        subs.forEach { s ->
            val sent = sentTimes(context, s)
            hour += sent.count { now - it < 3_600_000L }
            day += sent.count { now - it < 86_400_000L }
        }
        return Status(
            pending = queue.length(),
            paused = isPaused(context),
            running = running.get(),
            consecutiveStops = prefs(context).getInt("consecutive_stops", 0),
            cooldownUntil = prefs(context).getLong("cooldown_until", 0L),
            lastErrorFa = prefs(context).getString("last_error_fa", "") ?: "",
            sentLastHour = hour,
            sentToday = day,
            nextTo = if (queue.length() > 0) queue.optJSONObject(0)?.optString("to") else null,
        )
    }

    private fun knownSubs(context: Context, queue: JSONArray): List<Int> {
        val subs = mutableSetOf<Int>()
        for (i in 0 until queue.length()) subs += queue.optJSONObject(i)?.optInt("sub", -1) ?: -1
        prefs(context).all.keys.filter { it.startsWith("sent_") }
            .forEach { it.removePrefix("sent_").toIntOrNull()?.let(subs::add) }
        if (subs.isEmpty()) subs += -1
        return subs.toList()
    }

    fun resume(context: Context) {
        if (isPaused(context)) return
        if (!running.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        executor.execute {
            try {
                loop(appContext)
            } finally {
                running.set(false)
                // enqueue/unpause هم‌زمان با خروج حلقه گم نشود
                if (!isPaused(appContext) && pendingCount(appContext) > 0) resume(appContext)
            }
        }
    }

    private fun loop(context: Context) {
        var consecutiveStops = prefs(context).getInt("consecutive_stops", 0)
        while (true) {
            if (isPaused(context)) return
            val queue = synchronized(this) { load(context) }
            if (queue.length() == 0) return
            val head = queue.getJSONObject(0)
            val item = Item(head.optInt("sub", -1), head.getString("to"), head.getString("text"))
            val headBatch = head.optLong("batch", 0L)
            val headSeq = head.optInt("seq", -1)

            val cooldownUntil = prefs(context).getLong("cooldown_until", 0L)
            val now = System.currentTimeMillis()
            if (cooldownUntil > now) {
                sleepInterruptible(context, minOf(cooldownUntil - now, 30_000L))
                continue
            }

            if (!withinCaps(context, item.subId)) {
                prefs(context).edit()
                    .putString("last_error_fa", "سقف ارسال ساعت/روز این سیم پر شده؛ صف خودکار ادامه می‌یابد.")
                    .apply()
                sleepInterruptible(context, 60_000L)
                continue
            }

            val latch = java.util.concurrent.CountDownLatch(1)
            var result = Int.MIN_VALUE
            SmsSender.sendNow(context, item.subId, item.to, item.text) { code ->
                result = code
                latch.countDown()
            }
            val finished = latch.await(120, java.util.concurrent.TimeUnit.SECONDS)

            if (finished && SmsSender.isSuccess(result)) {
                recordSent(context, item.subId)
                consecutiveStops = 0
                prefs(context).edit()
                    .putInt("consecutive_stops", 0)
                    .putLong("cooldown_until", 0L)
                    .putString("last_error_fa", "")
                    .apply()
                synchronized(this) {
                    // فقط اگر سر صف همان پیام ارسال‌شده باشد حذف می‌شود؛
                    // لغو/افزودن هم‌زمان نباید پیام تازه را پاک کند
                    val rest = load(context)
                    val headNow = if (rest.length() > 0) rest.optJSONObject(0) else null
                    if (headNow != null &&
                        headNow.optLong("batch", 0L) == headBatch &&
                        headNow.optInt("seq", -1) == headSeq &&
                        headNow.optString("to") == item.to &&
                        headNow.optString("text") == item.text &&
                        headNow.optInt("sub", -1) == item.subId
                    ) {
                        rest.remove(0)
                        save(context, rest)
                    }
                }
                sleepInterval(context)
            } else {
                consecutiveStops += 1
                val reason = if (finished) SmsSender.failureMessageFa(result)
                else "نتیجه ارسال از اپراتور در مهلت مقرر نرسید؛ صف پس از استراحت دوباره تلاش می‌کند."
                val until = System.currentTimeMillis() + NativeCore.cooldown() * 1000
                prefs(context).edit()
                    .putInt("consecutive_stops", consecutiveStops)
                    .putLong("cooldown_until", until)
                    .putString("last_error_fa", reason)
                    .apply()
                if (consecutiveStops >= 3) {
                    AgentBridge.feedbackToUser(
                        context,
                        "ارسال پیامک سه بار پیاپی متوقف شد؛ $reason"
                    )
                    consecutiveStops = 0
                    prefs(context).edit().putInt("consecutive_stops", 0).apply()
                }
                sleepInterruptible(context, 5_000L)
            }
        }
    }

    /**
     * فاصله بین دو ارسال انبوه از تنظیم کاربر؛ هر لحظه تازه خوانده می‌شود
     * تا تغییر اینتروال در تنظیمات حتی وسط همین انتظار هم اثر کند.
     */
    private fun sleepInterval(context: Context) {
        val startedAt = System.currentTimeMillis()
        while (!isPaused(context) && pendingCount(context) > 0) {
            val targetMs = AppStore.bulkIntervalSecs(context) * 1000L
            val left = targetMs - (System.currentTimeMillis() - startedAt)
            if (left <= 0) return
            Thread.sleep(minOf(left, 500L))
        }
    }

    /** خواب تکه‌تکه تا توقف/لغو دستی سریع اثر کند. */
    private fun sleepInterruptible(context: Context, totalMs: Long) {
        var left = totalMs
        while (left > 0 && !isPaused(context) && pendingCount(context) > 0) {
            val step = minOf(left, 1_000L)
            Thread.sleep(step)
            left -= step
        }
    }

    private fun withinCaps(context: Context, subId: Int): Boolean {
        val now = System.currentTimeMillis()
        val sent = sentTimes(context, subId).filter { now - it < 86_400_000L }
        val inHour = sent.count { now - it < 3_600_000L }
        return inHour < NativeCore.perHour() && sent.size < NativeCore.perDay()
    }

    private fun sentTimes(context: Context, subId: Int): List<Long> {
        val raw = prefs(context).getString("sent_$subId", "") ?: ""
        return raw.split(',').mapNotNull { it.toLongOrNull() }
    }

    private fun recordSent(context: Context, subId: Int) {
        val now = System.currentTimeMillis()
        val kept = sentTimes(context, subId).filter { now - it < 86_400_000L } + now
        prefs(context).edit().putString("sent_$subId", kept.joinToString(",")).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(context: Context): JSONArray =
        runCatching { JSONArray(prefs(context).getString("queue", "[]")) }.getOrDefault(JSONArray())

    private fun save(context: Context, queue: JSONArray) {
        prefs(context).edit().putString("queue", queue.toString()).commit()
    }
}
