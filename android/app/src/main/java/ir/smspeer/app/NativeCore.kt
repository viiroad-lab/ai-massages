package ir.smspeer.app

/**
 * پل به هسته Rust: سیاست صف ارسال از sms-core و لایه انتقال peer
 * (رله کور WSS + Noise IK) از sms-peer می‌آید.
 * توابع Safe نبود کتابخانه بومی را به خطای فارسی/مقدار پیش‌فرض تبدیل می‌کنند.
 */
object NativeCore {
    init {
        try {
            System.loadLibrary("sms_native")
        } catch (_: UnsatisfiedLinkError) {
            // روی معماری بدون کتابخانه بومی، مقادیر پیش‌فرض Kotlin به کار می‌رود.
        }
    }

    @JvmStatic external fun minIntervalSecs(): Long
    @JvmStatic external fun maxPerHour(): Int
    @JvmStatic external fun maxPerDay(): Int
    @JvmStatic external fun cooldownSecs(): Long
    @JvmStatic external fun bulkEstimateMinutes(count: Int): Long

    fun intervalSecs(): Long = runCatching { minIntervalSecs() }.getOrDefault(8L)
    fun perHour(): Int = runCatching { maxPerHour() }.getOrDefault(30)
    fun perDay(): Int = runCatching { maxPerDay() }.getOrDefault(200)
    fun cooldown(): Long = runCatching { cooldownSecs() }.getOrDefault(900L)
    fun bulkMinutes(count: Int): Long = runCatching { bulkEstimateMinutes(count) }.getOrDefault(count * 8L / 60)

    // ---------- لایه انتقال peer ----------
    // قرارداد JSON با crates/sms-native/src/lib.rs یکی است.

    /** شروع حلقه همتا با پوشه داده پایدار؛ وضعیت JSON برمی‌گرداند. */
    @JvmStatic external fun peerStart(dir: String): String

    /** جفت‌سازی با کد ایجنت؛ مسدودکننده با مهلت، فقط در نخ پس‌زمینه صدا زده شود. */
    @JvmStatic external fun peerPair(offer: String): String

    @JvmStatic external fun peerStatus(): String

    /** رویداد در outbox روی دیسک می‌نشیند تا ایجنت ack بدهد. */
    @JvmStatic external fun peerQueueEvent(json: String)

    /** درخواست RPC بعدی {id,method,params} یا null پس از مهلت. */
    @JvmStatic external fun peerPollRequest(timeoutMs: Long): String?

    /** پاسخ RPC: json به شکل {"result":...} یا {"error":"..."}. */
    @JvmStatic external fun peerRespond(id: String, json: String)

    @JvmStatic external fun peerUnpair()

    /** افزودن رله سفارشی کاربر (مثل Worker Cloudflare خودش) کنار بقیه نودها. */
    @JvmStatic external fun peerAddRelay(url: String): String

    private const val NO_NATIVE =
        """{"started":false,"paired":false,"connected_relays":0,"session_active":false,"outbox_pending":0,"error":"کتابخانه بومی در دسترس نیست"}"""

    fun peerStartSafe(dir: String): String = runCatching { peerStart(dir) }.getOrDefault(NO_NATIVE)

    fun peerPairSafe(offer: String): String =
        runCatching { peerPair(offer) }
            .getOrDefault("""{"ok":false,"error":"کتابخانه بومی در دسترس نیست"}""")

    fun peerStatusSafe(): String = runCatching { peerStatus() }.getOrDefault(NO_NATIVE)

    fun peerQueueEventSafe(json: String): Boolean =
        runCatching { peerQueueEvent(json); true }.getOrDefault(false)

    fun peerPollRequestSafe(timeoutMs: Long): String? =
        runCatching { peerPollRequest(timeoutMs) }.getOrNull()

    fun peerRespondSafe(id: String, json: String) {
        runCatching { peerRespond(id, json) }
    }

    fun peerUnpairSafe() {
        runCatching { peerUnpair() }
    }

    fun peerAddRelaySafe(url: String): String =
        runCatching { peerAddRelay(url) }
            .getOrDefault("{\"ok\":false,\"error\":\"کتابخانه بومی در دسترس نیست\"}")
}
