package ir.smspeer.app

import android.content.Context
import java.util.Calendar

/**
 * ذخیره محلی رابط: آرشیو، بلاک، اسپم/تبلیغاتی، سنجاق، بی‌صدا، ظاهر و
 * تنظیمات پیام‌رسان. هیچ پیامکی با این علامت‌ها از حافظه گوشی حذف یا
 * جابه‌جا نمی‌شود؛ فقط دسته‌بندی محلی رابط است (به‌جز حذف صریح کاربر).
 */
object AppStore {
    private const val PREFS = "ui_store"
    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // کش حافظه‌ای تنظیمات پرخوانش رابط؛ همه نوشتن‌ها از همین‌جا می‌گذرد و
    // کش همان لحظه به‌روز/باطل می‌شود تا رندر و اسکرول درگیر خواندن تکراری نشود.
    @Volatile private var fontScaleCache: Float? = null
    @Volatile private var languageCache: String? = null
    @Volatile private var glassModeCache: String? = null
    @Volatile private var fontFamilyCache: String? = null
    @Volatile private var bulkIntervalCache: Int? = null
    private val setCache = mutableMapOf<String, Set<String>>()
    private val linesCache = mutableMapOf<String, List<String>>()
    @Volatile private var normSpamKeywordsCache: List<String>? = null
    @Volatile private var normSafeKeywordsCache: List<String>? = null

    /** کلید یکدست شماره/فرستنده: ارقام فارسی/عربی، +۹۸ و ۰۰۹۸ به ۰… */
    fun norm(raw: String): String {
        var s = raw.trim().map { ch ->
            when (ch) {
                in '۰'..'۹' -> '0' + (ch - '۰')
                in '٠'..'٩' -> '0' + (ch - '٠')
                else -> ch
            }
        }.joinToString("")
        s = s.replace(" ", "").replace("-", "").replace("(", "").replace(")", "")
        if (s.startsWith("+98")) s = "0" + s.drop(3)
        if (s.startsWith("0098")) s = "0" + s.drop(4)
        if (s.startsWith("98") && s.length == 12) s = "0" + s.drop(2)
        // فرستنده‌های خدماتی الفبایی (مثل بانک) با حروف کوچک نگه داشته می‌شوند
        return if (s.all { it.isDigit() || it == '+' || it == '*' || it == '#' }) s else s.lowercase()
    }

    /** مجموعه کش‌شده (فقط خواندنی)؛ کپی برای هر بررسی ساخته نمی‌شود. */
    private fun cachedSet(c: Context, key: String): Set<String> =
        synchronized(setCache) {
            setCache.getOrPut(key) {
                (prefs(c).getStringSet(key, emptySet()) ?: emptySet()).toSet()
            }
        }

    private fun set(c: Context, key: String): MutableSet<String> =
        cachedSet(c, key).toMutableSet()

    private fun putSet(c: Context, key: String, v: Set<String>) {
        synchronized(setCache) { setCache[key] = v.toSet() }
        prefs(c).edit().putStringSet(key, v).apply()
    }

    private fun toggleIn(c: Context, key: String, item: String, on: Boolean) {
        val s = set(c, key)
        if (on) s += item else s -= item
        putSet(c, key, s)
        // دسته‌بندی عوض شد؛ کش فهرست/پیام نباید نسخه کهنه را نشان دهد
        if (key == "blocked_messages") ListCache.invalidateAllMessages(c)
        else ListCache.invalidateThreads(c)
    }

    // --- دسته‌بندی گفتگو بر اساس شماره نرمال ---
    fun archived(c: Context) = set(c, "archived")
    fun setArchived(c: Context, address: String, on: Boolean) = toggleIn(c, "archived", norm(address), on)
    fun isArchived(c: Context, address: String) = norm(address) in cachedSet(c, "archived")

    fun blocked(c: Context) = set(c, "blocked")
    fun setBlocked(c: Context, address: String, on: Boolean) = toggleIn(c, "blocked", norm(address), on)
    fun isBlocked(c: Context, address: String) = norm(address) in cachedSet(c, "blocked")

    fun pinned(c: Context) = set(c, "pinned")
    fun setPinned(c: Context, address: String, on: Boolean) = toggleIn(c, "pinned", norm(address), on)
    fun isPinned(c: Context, address: String) = norm(address) in cachedSet(c, "pinned")

    fun muted(c: Context) = set(c, "muted")
    fun setMuted(c: Context, address: String, on: Boolean) = toggleIn(c, "muted", norm(address), on)
    fun isMuted(c: Context, address: String) = norm(address) in cachedSet(c, "muted")

    /** پیام خاص بلاک‌شده: فقط از نمایش گفتگو پنهان می‌شود. */
    fun blockedMessages(c: Context) = set(c, "blocked_messages")
    fun setMessageBlocked(c: Context, id: Long, on: Boolean) =
        toggleIn(c, "blocked_messages", id.toString(), on)
    fun isMessageBlocked(c: Context, id: Long) = id.toString() in cachedSet(c, "blocked_messages")

    // --- اسپم و تبلیغاتی ---
    fun spamManual(c: Context) = set(c, "spam_manual")
    fun spamWhitelist(c: Context) = set(c, "spam_whitelist")

    /** انتقال دستی به اسپم؛ برگرداندن = حذف از اسپم + فهرست سفید تا خودکار برنگردد. */
    fun setSpam(c: Context, address: String, on: Boolean) {
        val n = norm(address)
        toggleIn(c, "spam_manual", n, on)
        toggleIn(c, "spam_whitelist", n, !on)
    }

    fun spamAutoEnabled(c: Context) = prefs(c).getBoolean("spam_auto", true)
    fun setSpamAutoEnabled(c: Context, v: Boolean) {
        prefs(c).edit().putBoolean("spam_auto", v).apply()
        ListCache.invalidateThreads(c)
    }

    // فهرست پیش‌فرض جامع تبلیغاتی/اسپم ایران (به‌روز ۲۰۲۶-۱۲-۳۱ از منابع وب):
    // «لغو ۱۱» نشانه قطعی تبلیغات است؛ پیشوند انبوه به‌تنهایی اسپم نیست و
    // فقط همراه کلیدواژه تبلیغاتی حساب می‌شود تا پیام بانکی/خدماتی گم نشود.
    val defaultSpamKeywords = listOf(
        "لغو 11", "لغو11", "لغو ۱۱", "لغو۱۱", "لغو اشتراک", "لغو عضویت",
        "برای لغو", "جهت لغو", "عدد 11 را ارسال", "عدد ۱۱ را ارسال",
        "تبلیغ", "تخفیف", "فروش ویژه", "جشنواره", "پیشنهاد ویژه", "پیشنهاد شگفت",
        "حراج", "خرید کنید", "سفارش دهید", "همین حالا خرید", "قیمت استثنایی",
        "ارزان‌ترین", "زیر قیمت بازار", "تعداد محدود", "فرصت محدود", "فقط امروز",
        "فقط تا امشب", "آخرین فرصت", "کد تخفیف", "بن تخفیف", "ارسال رایگان",
        "پرداخت اقساطی", "بدون پیش‌پرداخت", "اقساط بدون بهره",
        "ثبت‌نام کنید", "ثبت نام کنید", "عضو شوید", "عضویت", "مشاوره رایگان",
        "بازدید رایگان", "افتتاحیه", "قرعه‌کشی", "قرعه کشی", "جایزه نقدی",
        "برنده شدید", "برنده خوش‌شانس", "برنده", "جایزه", "هدیه رایگان",
        "شارژ رایگان", "اینترنت رایگان", "بسته رایگان", "کلیک کنید",
        "درآمد روزانه", "درآمد میلیونی", "درآمد", "کار در منزل", "استخدام فوری",
        "بدون نیاز به مدرک", "لاغری سریع", "چربی‌سوزی", "درمان قطعی",
        "افزایش فالوور", "خرید فالوور", "تبلیغات ارزان", "پیامک انبوه",
        "بانک شماره", "ارسال پیامک تبلیغاتی", "سرمایه‌گذاری", "سود تضمینی",
        "سود روزانه", "بدون ریسک", "سیگنال vip", "ارز دیجیتال رایگان",
        "وام فوری", "وام بدون ضامن", "وام بدون چک", "وام فقط با کارت ملی",
        "ابلاغیه قضایی", "شکواییه علیه شما", "حکم جلب", "مشاهده ابلاغیه",
        "سهام عدالت", "سود سهام عدالت", "جاماندگان سهام عدالت",
        "یارانه شما قطع", "کالابرگ", "بسته شما متوقف", "مرسوله معوق",
        "حساب شما مسدود", "کارت شما مسدود", "به‌روزرسانی رمز پویا",
        "کد تأیید را ارسال", "رمز پویا را ارسال", "cvv2 را ارسال", ".apk"
    )
    val defaultSpamSenders = listOf(
        "1000", "2000", "3000", "50001", "50002", "50003", "50004", "50005",
        "50009", "5000", "9000", "998", "9999", "9998", "7007", "66000", "217000"
    )
    val defaultSafeKeywords = listOf(
        "کد تأیید", "کد تایید", "رمز یکبار", "رمز یک‌بار", "برداشت", "واریز",
        "مانده", "موجودی", "تراکنش", "قبض", "نوبت", "رزرو"
    )

    private fun lines(c: Context, key: String, def: List<String>): List<String> =
        synchronized(linesCache) {
            linesCache.getOrPut(key) {
                val raw = prefs(c).getString(key, null)
                if (raw == null) def
                else raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            }
        }

    fun spamKeywords(c: Context) = lines(c, "spam_keywords", defaultSpamKeywords)
    fun spamSenders(c: Context) = lines(c, "spam_senders", defaultSpamSenders)
    fun safeKeywords(c: Context) = lines(c, "safe_keywords", defaultSafeKeywords)

    fun setSpamRules(c: Context, keywords: List<String>, senders: List<String>, safe: List<String>) {
        synchronized(linesCache) { linesCache.clear() }
        normSpamKeywordsCache = null
        normSafeKeywordsCache = null
        prefs(c).edit()
            .putString("spam_keywords", keywords.joinToString("\n"))
            .putString("spam_senders", senders.joinToString("\n"))
            .putString("safe_keywords", safe.joinToString("\n"))
            .apply()
        ListCache.invalidateThreads(c)
    }

    fun resetSpamRules(c: Context) {
        synchronized(linesCache) { linesCache.clear() }
        normSpamKeywordsCache = null
        normSafeKeywordsCache = null
        prefs(c).edit().remove("spam_keywords").remove("spam_senders")
            .remove("safe_keywords").apply()
        ListCache.invalidateThreads(c)
    }

    /** نرمال‌سازی متن فارسی برای تشخیص: ی/ک عربی و نیم‌فاصله. */
    fun normFa(s: String): String = s
        .replace('ي', 'ی').replace('ك', 'ک').replace('ة', 'ه')
        .replace('\u200c', ' ').lowercase()

    /**
     * تشخیص خودکار اسپم/تبلیغاتی روی گوشی. پیام بانکی/OTP با کلیدواژه امن
     * هرگز خودکار اسپم نمی‌شود؛ فهرست سفید کاربر همیشه مقدم است.
     */
    private val cancelRegex = Regex("لغو\\s*(11|۱۱|١١)")
    private val officialClaims = listOf(
        "قوه قضاییه", "ابلاغیه", "سامانه ثنا", "سهام عدالت", "یارانه",
        "پلیس فتا", "سازمان مالیاتی", "شرکت ملی پست"
    )

    fun looksSpam(c: Context, address: String, body: String): Boolean {
        if (!spamAutoEnabled(c)) return false
        val n = norm(address)
        if (n in cachedSet(c, "spam_whitelist")) return false
        if (n in cachedSet(c, "spam_manual")) return true
        val text = normFa(body)
        // کلیدواژه‌های نرمال‌شده کش می‌شوند؛ در هر ردیف فهرست دوباره ساخته نمی‌شوند
        val safe = normSafeKeywordsCache ?: safeKeywords(c)
            .map { normFa(it) }.filter { it.isNotBlank() }
            .also { normSafeKeywordsCache = it }
        if (safe.any { it in text }) return false
        // «لغو ۱۱» نشانه قطعی پیام تبلیغاتی قانونی است
        if (cancelRegex.containsMatchIn(body)) return true
        if (".apk" in text) return true
        val senderHit = spamSenders(c).any { p ->
            val pn = norm(p)
            pn.isNotBlank() && (n == pn || n.startsWith(pn))
        }
        val keywords = normSpamKeywordsCache ?: spamKeywords(c)
            .map { normFa(it) }.filter { it.isNotBlank() }
            .also { normSpamKeywordsCache = it }
        // شمارش تا دو نشانه کافی است؛ بقیه فهرست بررسی نمی‌شود
        var keywordHits = 0
        for (kw in keywords) {
            if (kw in text && ++keywordHits >= 2) break
        }
        // شماره شخصی که خودش را نهاد رسمی جا می‌زند = کلاهبرداری محتمل
        val personal = n.startsWith("09") && n.length == 11
        if (personal && officialClaims.any { normFa(it) in text }) return true
        // فرستنده خدماتی + یک نشانه تبلیغاتی، یا دو نشانه تبلیغاتی از هر فرستنده
        return (senderHit && keywordHits >= 1) || keywordHits >= 2
    }

    fun isSpam(c: Context, address: String, snippet: String): Boolean {
        val n = norm(address)
        if (n in cachedSet(c, "spam_whitelist")) return false
        return n in cachedSet(c, "spam_manual") || looksSpam(c, address, snippet)
    }

    // --- ظاهر و پیام‌رسان ---
    // تنظیمات ظاهر فقط با commit (هم‌زمان روی دیسک) و مقدار اعتبارسنجی‌شده
    // ذخیره می‌شوند و خواندن هم مقدار ناشناخته/قدیمی را به مقدار معتبر
    // برمی‌گرداند؛ پس خروج، کشتن اپ یا مقدار خرابِ نسخه قدیمی، ظاهر
    // انتخابی را عوض نمی‌کند. کش حافظه‌ای هم با هر نوشتن به‌روز می‌شود.
    private fun validOr(v: String?, allowed: Set<String>, def: String): String =
        if (v != null && v in allowed) v else def

    /** auto | light | dark */
    fun themeMode(c: Context): String =
        validOr(prefs(c).getString("theme_mode", "auto"), setOf("auto", "light", "dark"), "auto")
    fun setThemeMode(c: Context, v: String): Boolean {
        val safe = validOr(v, setOf("auto", "light", "dark"), "auto")
        return prefs(c).edit().putString("theme_mode", safe).commit() &&
            themeMode(c) == safe
    }

    /** glass | matte */
    fun glassMode(c: Context): String =
        glassModeCache ?: validOr(
            prefs(c).getString("glass_mode", "glass"), setOf("glass", "matte"), "glass"
        ).also { glassModeCache = it }
    fun setGlassMode(c: Context, v: String): Boolean {
        val safe = validOr(v, setOf("glass", "matte"), "glass")
        glassModeCache = safe
        val ok = prefs(c).edit().putString("glass_mode", safe).commit()
        if (!ok) glassModeCache = null
        return ok
    }

    /** مقیاس فونت مکالمه‌ها (زوم دو انگشتی و تنظیمات)؛ همیشه در بازه امن. */
    fun fontScale(c: Context): Float =
        fontScaleCache ?: prefs(c).getFloat("font_scale", 1f)
            .coerceIn(FONT_SCALE_MIN, FONT_SCALE_MAX)
            .also { fontScaleCache = it }
    fun setFontScale(c: Context, v: Float) {
        val clamped = v.coerceIn(FONT_SCALE_MIN, FONT_SCALE_MAX)
        fontScaleCache = clamped
        prefs(c).edit().putFloat("font_scale", clamped).apply()
    }
    const val FONT_SCALE_MIN = 0.8f
    const val FONT_SCALE_MAX = 1.6f

    /** فاصله ارسال انبوه (ثانیه)؛ پیش‌فرض ۸ و فقط از گزینه‌های مجاز. */
    val bulkIntervalOptions = listOf(3, 5, 8, 12, 20, 30)
    fun bulkIntervalSecs(c: Context): Int =
        bulkIntervalCache ?: prefs(c).getInt("bulk_interval_secs", 8)
            .let { if (it in bulkIntervalOptions) it else 8 }
            .also { bulkIntervalCache = it }
    fun setBulkIntervalSecs(c: Context, v: Int) {
        val safe = if (v in bulkIntervalOptions) v else 8
        bulkIntervalCache = safe
        prefs(c).edit().putInt("bulk_interval_secs", safe).apply()
    }

    fun notificationsOn(c: Context) = prefs(c).getBoolean("notif_on", true)
    fun setNotificationsOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("notif_on", v).apply()

    fun notifPreview(c: Context) = prefs(c).getBoolean("notif_preview", true)

    /** اسپم/تبلیغاتی/بلاک‌شده هیچ نوتیفی نفرستند؛ پیش‌فرض روشن. */
    fun quietSpamBlocked(c: Context) = prefs(c).getBoolean("quiet_spam_blocked", true)
    fun setQuietSpamBlocked(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean("quiet_spam_blocked", v).commit()
    fun setNotifPreview(c: Context, v: Boolean) = prefs(c).edit().putBoolean("notif_preview", v).apply()

    fun hapticsOn(c: Context) = prefs(c).getBoolean("haptics", true)
    fun setHapticsOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("haptics", v).apply()

    fun animationsOn(c: Context) = prefs(c).getBoolean("animations", true)
    fun setAnimationsOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("animations", v).apply()

    fun hideBlockedSpamFromAgent(c: Context) = prefs(c).getBoolean("hide_bs_agent", true)
    fun setHideBlockedSpamFromAgent(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean("hide_bs_agent", v).apply()

    /** fa | en */
    fun language(c: Context): String =
        languageCache ?: validOr(
            prefs(c).getString("language", "fa"), setOf("fa", "en"), "fa"
        ).also { languageCache = it }
    fun setLanguage(c: Context, v: String): Boolean {
        val safe = validOr(v, setOf("fa", "en"), "fa")
        languageCache = safe
        val ok = prefs(c).edit().putString("language", safe).commit()
        if (!ok) languageCache = null
        return ok
    }

    /** lavender | plum | amoled | ocean | sunset */
    val backgroundOptions = listOf("lavender", "plum", "amoled", "ocean", "sunset")
    @Volatile private var backgroundCache: String? = null

    /**
     * توکن‌های نسخه‌های قدیمی (DESIGN.md) به معادل فعلی مهاجرت می‌کنند؛
     * مقدار ناشناخته هرگز بی‌صدا به پیش‌فرض دیگری تبدیل نمی‌شود مگر واقعاً
     * خراب باشد. قبلاً مقدار قدیمی/ناشناخته در پالت به لاوندر می‌افتاد و
     * کاربر می‌دید پس‌زمینه انتخابی‌اش بعد از ورود دوباره عوض شده است.
     */
    private fun normalizeBackground(v: String?): String = when (v?.trim()?.lowercase()) {
        "lavender", "violet", "orchid" -> "lavender"
        "plum", "flare" -> "plum"
        "amoled", "midnight", "black" -> "amoled"
        "ocean" -> "ocean"
        "sunset" -> "sunset"
        else -> "lavender"
    }

    fun background(c: Context): String =
        backgroundCache ?: normalizeBackground(
            prefs(c).getString("background", "lavender")
        ).also { backgroundCache = it }

    /** ذخیره هم‌زمان (commit) + خواندنِ تأییدی؛ کش فقط با موفقیت به‌روز می‌شود. */
    fun setBackground(c: Context, v: String): Boolean {
        val safe = normalizeBackground(v)
        val ok = prefs(c).edit().putString("background", safe).commit()
        backgroundCache = if (ok) safe else null
        return ok && background(c) == safe
    }

    /** system | serif | mono | rounded */
    fun fontFamily(c: Context): String =
        fontFamilyCache ?: validOr(
            prefs(c).getString("font_family", "apple"),
            setOf("system", "nazanin", "apple", "yekan", "zar", "serif", "mono", "rounded"),
            "apple"
        ).let { if (it == "yekan") "apple" else it }.also { fontFamilyCache = it }
    fun setFontFamily(c: Context, v: String): Boolean {
        val safe = validOr(
            v, setOf("system", "nazanin", "apple", "yekan", "zar", "serif", "mono", "rounded"),
            "system"
        )
        fontFamilyCache = safe
        val ok = prefs(c).edit().putString("font_family", safe).commit()
        if (!ok) fontFamilyCache = null
        return ok
    }

    /** آدرس رله سفارشی کاربر (مثل Worker Cloudflare خودش)؛ خالی = فقط رله‌های عمومی. */
    fun customRelay(c: Context) = prefs(c).getString("custom_relay", "") ?: ""
    fun setCustomRelay(c: Context, v: String) = prefs(c).edit().putString("custom_relay", v).apply()

    fun defaultSim(c: Context) = prefs(c).getInt("default_sim", -1)
    fun setDefaultSim(c: Context, v: Int) = prefs(c).edit().putInt("default_sim", v).apply()

    // --- گفتگوی مستقیم با ایجنت ---
    fun agentChat(c: Context): org.json.JSONArray = runCatching {
        org.json.JSONArray(prefs(c).getString("agent_chat", "[]") ?: "[]")
    }.getOrDefault(org.json.JSONArray())

    fun addAgentChat(c: Context, msg: org.json.JSONObject) {
        val arr = agentChat(c)
        // تحویل تکراری با همان id دوباره ثبت نمی‌شود
        val id = msg.optString("id")
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optString("id") == id && id.isNotBlank()) return
        }
        arr.put(msg)
        val trimmed = org.json.JSONArray()
        val start = maxOf(0, arr.length() - 300)
        for (i in start until arr.length()) trimmed.put(arr.get(i))
        prefs(c).edit().putString("agent_chat", trimmed.toString()).apply()
    }

    /** ack ایجنت رسید؛ پیام‌های کاربر «تحویل شد» می‌شوند. */
    fun markAgentChatDelivered(c: Context, ids: Set<String>): Boolean {
        if (ids.isEmpty()) return false
        val arr = agentChat(c)
        var changed = false
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            if (m.optString("id") in ids && m.optString("status") != "delivered") {
                m.put("status", "delivered")
                changed = true
            }
        }
        if (changed) prefs(c).edit().putString("agent_chat", arr.toString()).apply()
        return changed
    }

    data class AgentChatClear(
        val count: Int,
        /** شناسه پیام‌های کاربر که به ایجنت داده شده‌اند؛ برای اطلاع پاک‌سازی. */
        val userMessageIds: List<String>,
        val attachmentPaths: List<String>,
    )

    /**
     * پاک‌کردن کل چت ایجنت از روی گوشی با commit هم‌زمان تا با کشتن اپ
     * برنگردد. شناسه پیام‌های داده‌شده به ایجنت برگردانده می‌شود تا از
     * راه پروتکل peer به ایجنت اطلاع داده شود آن‌ها را هم پاک کند.
     */
    fun clearAgentChat(c: Context): AgentChatClear {
        val arr = agentChat(c)
        val userIds = mutableListOf<String>()
        val paths = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            if (m.optString("from") == "user") {
                m.optString("id").takeIf { it.isNotBlank() }?.let { userIds += it }
            }
            m.optString("attachment_path").takeIf { it.isNotBlank() }?.let { paths += it }
        }
        prefs(c).edit().remove("agent_chat").commit()
        return AgentChatClear(arr.length(), userIds, paths)
    }

    fun draft(c: Context, address: String): String =
        prefs(c).getString("draft_" + norm(address), "") ?: ""

    fun setDraft(c: Context, address: String, text: String) {
        val e = prefs(c).edit()
        if (text.isBlank()) e.remove("draft_" + norm(address))
        else e.putString("draft_" + norm(address), text)
        e.apply()
    }
}

/** تاریخ شمسی (جلالی) بدون وابستگی بیرونی. */
object Jalali {
    private val months = arrayOf(
        "فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور",
        "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند"
    )
    private val weekdays = arrayOf(
        "یکشنبه", "دوشنبه", "سه‌شنبه", "چهارشنبه", "پنجشنبه", "جمعه", "شنبه"
    )

    fun faDigits(s: String): String = s.map { if (it in '0'..'9') '۰' + (it - '0') else it }
        .joinToString("")

    fun faNum(n: Int): String = faDigits(n.toString())

    /** تبدیل میلادی به جلالی (الگوریتم استاندارد jalaali). */
    fun fromGregorian(gy: Int, gm: Int, gd: Int): Triple<Int, Int, Int> {
        val gdm = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)
        val gy2 = if (gm > 2) gy + 1 else gy
        var days = 355666 + 365 * gy + (gy2 + 3) / 4 - (gy2 + 99) / 100 +
            (gy2 + 399) / 400 + gd + gdm[gm - 1]
        var jy = -1595 + 33 * (days / 12053)
        days %= 12053
        jy += 4 * (days / 1461)
        days %= 1461
        if (days > 365) {
            jy += (days - 1) / 365
            days = (days - 1) % 365
        }
        val jm: Int
        val jd: Int
        if (days < 186) {
            jm = 1 + days / 31
            jd = 1 + days % 31
        } else {
            jm = 7 + (days - 186) / 30
            jd = 1 + (days - 186) % 30
        }
        return Triple(jy, jm, jd)
    }

    fun dateOf(ts: Long): Triple<Int, Int, Int> {
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        return fromGregorian(
            cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH)
        )
    }

    /** «چهارشنبه ۱۰ دی ۱۴۰۴» */
    fun fullDate(ts: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        val (jy, jm, jd) = dateOf(ts)
        val wd = weekdays[cal.get(Calendar.DAY_OF_WEEK) - 1]
        return "$wd ${faNum(jd)} ${months[jm - 1]} ${faNum(jy)}"
    }

    fun shortDate(ts: Long): String {
        val (jy, jm, jd) = dateOf(ts)
        return "${faNum(jd)} ${months[jm - 1]} ${faNum(jy)}"
    }

    fun time(ts: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        return faDigits("%02d:%02d".format(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE)))
    }

    /** برچسب فهرست: امروز = ساعت، دیروز، وگرنه تاریخ شمسی. */
    fun listLabel(ts: Long): String {
        val now = Calendar.getInstance()
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        val sameDay = now.get(Calendar.YEAR) == cal.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)
        if (sameDay) return time(ts)
        val y = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val isYesterday = y.get(Calendar.YEAR) == cal.get(Calendar.YEAR) &&
            y.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)
        if (isYesterday) return "دیروز"
        val (jy, jm, jd) = dateOf(ts)
        val (ny, _, _) = dateOf(now.timeInMillis)
        return if (jy == ny) "${faNum(jd)} ${months[jm - 1]}"
        else "${faNum(jd)} ${months[jm - 1]} ${faNum(jy)}"
    }

    /** کلید روز محلی برای گروه‌بندی ارزان پیام‌ها بدون ساخت برچسب. */
    fun dayKey(ts: Long): Int {
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        return cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
    }

    fun dayLabel(ts: Long): String {
        val now = Calendar.getInstance()
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        val sameDay = now.get(Calendar.YEAR) == cal.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)
        if (sameDay) return "امروز"
        val y = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val isYesterday = y.get(Calendar.YEAR) == cal.get(Calendar.YEAR) &&
            y.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)
        if (isYesterday) return "دیروز"
        return shortDate(ts)
    }
}
