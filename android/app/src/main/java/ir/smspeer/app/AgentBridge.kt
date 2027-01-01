package ir.smspeer.app

import android.content.Context
import org.json.JSONObject

/**
 * پل ایجنت و تنظیمات محدودسازی.
 * همه پیامک‌ها در دسترس ایجنت‌اند مگر کاربر در تنظیمات محدود کند؛
 * همین تنظیمات از راه MCP هم قابل تغییر است.
 * لایه انتقال peer رمزنگاری‌شده در این نقطه وصل می‌شود.
 */
object AgentBridge {
    private const val PREFS = "agent_limits"

    fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun canRead(context: Context): Boolean = prefs(context).getBoolean("can_read", true)
    fun canSend(context: Context): Boolean = prefs(context).getBoolean("can_send", true)
    fun canBulkSend(context: Context): Boolean = prefs(context).getBoolean("can_bulk_send", true)
    fun hiddenAddresses(context: Context): Set<String> =
        prefs(context).getStringSet("hidden_addresses", emptySet()) ?: emptySet()

    fun setLimits(
        context: Context,
        canRead: Boolean? = null,
        canSend: Boolean? = null,
        canBulkSend: Boolean? = null,
        hidden: Set<String>? = null,
    ) {
        prefs(context).edit().apply {
            canRead?.let { putBoolean("can_read", it) }
            canSend?.let { putBoolean("can_send", it) }
            canBulkSend?.let { putBoolean("can_bulk_send", it) }
            hidden?.let { putStringSet("hidden_addresses", it) }
            apply()
        }
    }

    fun visibleToAgent(context: Context, address: String, body: String = ""): Boolean =
        canRead(context) && hiddenAddresses(context).none {
            AppStore.norm(it) == AppStore.norm(address)
        } && !(AppStore.hideBlockedSpamFromAgent(context) &&
            (AppStore.isBlocked(context, address) ||
                AppStore.isSpam(context, address, body)))

    /** پیام ورودی برای ایجنت؛ در outbox پایدار همتا می‌نشیند تا ack برسد. */
    fun onIncomingSms(context: Context, address: String, body: String, subId: Int) {
        if (!visibleToAgent(context, address, body)) return
        PeerLink.deliverIncoming(context, address, body, subId)
    }

    fun onIncomingMms(context: Context) {
        PeerLink.deliverIncomingMms(context)
    }

    /** بازخورد سه توقف پیاپی صف به کاربر از راه ایجنت. */
    fun feedbackToUser(context: Context, messageFa: String) {
        Notify.show(context, "توقف ارسال پیامک", messageFa)
        PeerLink.deliverFeedback(context, messageFa)
    }
}

/**
 * لایه انتقال peer: رویدادها با peerQueueEvent در outbox پایدار Rust
 * می‌نشینند و روی کانال رمزنگاری‌شده (رله کور + Noise IK) به ایجنت
 * جفت‌شده می‌رسند؛ تا ack ایجنت حذف نمی‌شوند. اگر سرویس خواب باشد
 * اول لایه بومی شروع و سرویس پیش‌زمینه بیدار می‌شود.
 */
object PeerLink {
    private fun queue(context: Context, event: JSONObject) {
        val app = context.applicationContext
        NativeCore.peerStartSafe(PeerService.peerDir(app))
        NativeCore.peerQueueEventSafe(event.toString())
        PeerService.start(app)
    }

    fun deliverIncoming(context: Context, address: String, body: String, subId: Int) {
        queue(context, JSONObject().apply {
            put("type", "incoming_sms")
            put("address", address)
            put("body", body)
            put("sub_id", subId)
            put("ts", System.currentTimeMillis())
        })
    }

    fun deliverIncomingMms(context: Context) {
        queue(context, JSONObject().apply {
            put("type", "incoming_mms")
            put("ts", System.currentTimeMillis())
        })
    }

    /**
     * اطلاع پاک‌سازی کل چت ایجنت: رویداد در همان outbox پایدار و کانال
     * رمزنگاری‌شده peer می‌نشیند (بعد از پیام‌های قبلی در صف، پس ترتیب
     * حفظ می‌شود) و شناسه پیام‌های داده‌شده به ایجنت را می‌برد تا ایجنت
     * نسخه خودش را هم پاک کند. تا ack ایجنت حذف نمی‌شود.
     */
    fun deliverAgentChatClear(context: Context, clearedUserMessageIds: List<String>) {
        queue(context, JSONObject().apply {
            put("type", "agent_chat_clear")
            put("id", "clear-${System.currentTimeMillis()}")
            put("scope", "all")
            put("cleared_user_message_ids", org.json.JSONArray(clearedUserMessageIds))
            put("ts", System.currentTimeMillis())
        })
    }

    fun deliverFeedback(context: Context, messageFa: String) {
        queue(context, JSONObject().apply {
            put("type", "queue_feedback")
            put("message_fa", messageFa)
            put("ts", System.currentTimeMillis())
        })
    }
}
