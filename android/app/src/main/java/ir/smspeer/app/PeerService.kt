package ir.smspeer.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SubscriptionManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * سرویس پیش‌زمینه اتصال همتا (dataSync): حلقه Rust را شروع می‌کند،
 * درخواست‌های RPC ایجنت را از peerPollRequest می‌گیرد و روی گوشی
 * اجرا می‌کند و پاسخ را با peerRespond برمی‌گرداند.
 * محدودسازی‌های AgentBridge (canRead/canSend/canBulkSend و شماره‌های
 * پنهان) در همین‌جا اعمال می‌شود؛ ایجنت فقط از کانال رمزنگاری‌شده
 * و با کلید allowlist به این‌جا می‌رسد.
 */
class PeerService : Service() {

    private val running = AtomicBoolean(false)
    private val midnightScheduled = AtomicBoolean(false)
    private val handlers = Executors.newCachedThreadPool()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundWithNotification()
        NativeCore.peerStartSafe(peerDir(this))
        if (running.compareAndSet(false, true)) {
            Thread({ pollLoop() }, "peer-poll").apply { isDaemon = true }.start()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotification()
        NativeCore.peerStartSafe(peerDir(this))
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        handlers.shutdownNow()
        // اتصال ایجنت همیشه پیوسته: اگر سیستم سرویس را کشت، خودش برگردد
        scheduleRestart(this)
        super.onDestroy()
    }

    /** بستن اپ از فهرست اخیرها نباید اتصال ایجنت را قطع کند. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        scheduleRestart(this)
        super.onTaskRemoved(rootIntent)
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        // کانال سایلنت: بدون صدا، لرزش و نشان؛ متن اعلان تاریخ شمسی امروز است
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL, "اتصال همتا", NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val todayFa = "امروز: " + Jalali.fullDate(System.currentTimeMillis())
        val notif = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setContentTitle(todayFa)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(Notification.PRIORITY_MIN)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        scheduleMidnightRefresh()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
    }

    /** نیمه‌شب اعلان پیش‌زمینه با تاریخ شمسی روز تازه به‌روز می‌شود. */
    private fun scheduleMidnightRefresh() {
        if (!midnightScheduled.compareAndSet(false, true)) return
        val cal = java.util.Calendar.getInstance().apply {
            add(java.util.Calendar.DAY_OF_YEAR, 1)
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 1)
            set(java.util.Calendar.SECOND, 0)
        }
        val delay = (cal.timeInMillis - System.currentTimeMillis()).coerceAtLeast(60_000L)
        android.os.Handler(mainLooper).postDelayed({
            midnightScheduled.set(false)
            if (running.get()) startForegroundWithNotification()
        }, delay)
    }

    private fun pollLoop() {
        while (running.get()) {
            val raw = NativeCore.peerPollRequestSafe(5_000) ?: continue
            handlers.execute {
                val req = runCatching { JSONObject(raw) }.getOrNull() ?: return@execute
                val id = req.optString("id")
                if (id.isBlank()) return@execute
                val method = req.optString("method")
                val params = req.optJSONObject("params") ?: JSONObject()
                val reply = try {
                    JSONObject().put("result", execute(method, params))
                } catch (e: RpcError) {
                    JSONObject().put("error", e.message)
                } catch (e: Exception) {
                    JSONObject().put("error", "خطای داخلی گوشی: ${e.message ?: e.javaClass.simpleName}")
                }
                NativeCore.peerRespondSafe(id, reply.toString())
            }
        }
    }

    private class RpcError(message: String) : Exception(message)

    private fun execute(method: String, params: JSONObject): Any = when (method) {
        "device_status" -> deviceStatus()
        "list_threads" -> listThreads(params)
        "read_thread" -> readThread(params)
        "search" -> search(params)
        "send" -> send(params)
        "bulk_preview" -> bulkPreview(params)
        "bulk_send" -> bulkSend(params)
        "queue_status" -> queueStatus()
        "queue_pause" -> { SendQueueService.pause(this); queueStatus() }
        "queue_resume" -> { SendQueueService.unpause(this); queueStatus() }
        "queue_cancel" -> JSONObject()
            .put("cancelled", SendQueueService.cancelAll(this))
            .put("pending", SendQueueService.pendingCount(this))
        "agent_chat" -> agentChat(params)
        "agent_chat_clear" -> agentChatClear()
        "agent_chat_ping" -> JSONObject().put("ok", true)
        "list_contacts" -> listContacts(params)
        "search_contacts" -> searchContacts(params)
        "get_limits" -> limitsJson()
        "set_limits" -> setLimits(params)
        else -> throw RpcError("روش ناشناخته است: $method")
    }

    // ---------- ابزار پارامتر ----------

    private fun limitOf(params: JSONObject): Int =
        params.optInt("limit", 50).coerceIn(1, 200)

    private fun simOf(params: JSONObject): Int =
        if (params.has("sim")) params.optInt("sim", -1) else params.optInt("sub_id", -1)

    private fun requireRead() {
        if (!AgentBridge.canRead(this)) {
            throw RpcError("خواندن پیامک توسط ایجنت در تنظیمات اپ خاموش است")
        }
    }

    private fun isHidden(address: String, body: String = ""): Boolean =
        AgentBridge.hiddenAddresses(this).any {
            AppStore.norm(it) == AppStore.norm(address)
        } || (AppStore.hideBlockedSpamFromAgent(this) &&
            (AppStore.isBlocked(this, address) ||
                AppStore.isSpam(this, address, body)))

    // ---------- روش‌ها ----------

    private fun deviceStatus(): JSONObject {
        val sims = JSONArray()
        val sm = getSystemService(SubscriptionManager::class.java)
        runCatching {
            sm?.activeSubscriptionInfoList?.forEach { info ->
                val number = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    runCatching { sm.getPhoneNumber(info.subscriptionId) }.getOrNull()
                } else null
                sims.put(JSONObject().apply {
                    put("sub_id", info.subscriptionId)
                    put("slot", info.simSlotIndex)
                    put("carrier", info.carrierName?.toString() ?: "")
                    put("display_name", info.displayName?.toString() ?: "")
                    if (!number.isNullOrBlank()) put("number", number)
                })
            }
        }
        val defaultPkg = Telephony.Sms.getDefaultSmsPackage(this)
        return JSONObject().apply {
            put("app", "Ai Massages")
            put("app_version", runCatching {
                packageManager.getPackageInfo(packageName, 0).versionName
            }.getOrNull() ?: "")
            put("sims", sims)
            put("is_default_sms_app", defaultPkg == packageName)
            put("default_sms_package", defaultPkg ?: JSONObject.NULL)
            put("queue_pending", SendQueueService.pendingCount(this@PeerService))
            put("peer", runCatching { JSONObject(NativeCore.peerStatusSafe()) }.getOrDefault(JSONObject()))
        }
    }

    private fun listThreads(params: JSONObject): JSONObject {
        requireRead()
        val limit = limitOf(params)
        val threads = LinkedHashMap<Long, JSONObject>()
        val unread = HashMap<Long, Int>()
        val projection = arrayOf(
            Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
            Telephony.Sms.DATE, Telephony.Sms.READ, Telephony.Sms.TYPE
        )
        contentResolver.query(
            Telephony.Sms.CONTENT_URI, projection, null, null,
            Telephony.Sms.DATE + " DESC"
        )?.use { c ->
            var scanned = 0
            while (c.moveToNext() && scanned < 5000) {
                scanned++
                val tid = c.getLong(0)
                val address = c.getString(1) ?: continue
                if (c.getInt(4) == 0 && c.getInt(5) == Telephony.Sms.MESSAGE_TYPE_INBOX) {
                    unread[tid] = (unread[tid] ?: 0) + 1
                }
                if (tid in threads || isHidden(address, c.getString(2) ?: "")) continue
                threads[tid] = JSONObject().apply {
                    put("thread_id", tid.toString())
                    put("address", address)
                    put("snippet", (c.getString(2) ?: "").take(200))
                    put("date", c.getLong(3))
                }
            }
        }
        val out = JSONArray()
        threads.values.take(limit).forEach { t ->
            t.put("unread", unread[t.getString("thread_id").toLong()] ?: 0)
            out.put(t)
        }
        return JSONObject().put("threads", out)
    }

    private fun readThread(params: JSONObject): JSONObject {
        requireRead()
        val threadId = params.optString("thread_id").toLongOrNull()
            ?: params.optLong("thread_id", -1L).takeIf { it >= 0 }
            ?: throw RpcError("thread_id لازم است")
        val limit = limitOf(params)
        val messages = mutableListOf<JSONObject>()
        var address: String? = null
        val projection = arrayOf(
            Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
            Telephony.Sms.DATE, Telephony.Sms.READ, Telephony.Sms.TYPE, "sub_id"
        )
        contentResolver.query(
            Telephony.Sms.CONTENT_URI, projection,
            Telephony.Sms.THREAD_ID + "=?", arrayOf(threadId.toString()),
            Telephony.Sms.DATE + " DESC"
        )?.use { c ->
            while (c.moveToNext() && messages.size < limit) {
                val addr = c.getString(1) ?: ""
                if (address == null) address = addr
                val type = c.getInt(5)
                messages += JSONObject().apply {
                    put("id", c.getLong(0).toString())
                    put("thread_id", threadId.toString())
                    put("address", addr)
                    put("body", c.getString(2) ?: "")
                    put("date", c.getLong(3))
                    put("read", c.getInt(4) != 0)
                    put("type", type)
                    put("direction", if (type == Telephony.Sms.MESSAGE_TYPE_INBOX) "incoming" else "outgoing")
                    put("sub_id", runCatching { c.getInt(6) }.getOrDefault(-1))
                }
            }
        }
        if (address != null && isHidden(address!!)) {
            throw RpcError("این گفتگو در تنظیمات اپ از ایجنت پنهان شده است")
        }
        val out = JSONArray()
        messages.asReversed().forEach { out.put(it) }
        return JSONObject().apply {
            put("thread_id", threadId.toString())
            put("address", address ?: JSONObject.NULL)
            put("messages", out)
        }
    }

    private fun search(params: JSONObject): JSONObject {
        requireRead()
        val query = params.optString("query").trim()
        if (query.isEmpty()) throw RpcError("query لازم است")
        val limit = limitOf(params)
        val like = "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val out = JSONArray()
        val projection = arrayOf(
            Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE
        )
        contentResolver.query(
            Telephony.Sms.CONTENT_URI, projection,
            "(body LIKE ? ESCAPE '\\' OR address LIKE ? ESCAPE '\\')",
            arrayOf(like, like), Telephony.Sms.DATE + " DESC"
        )?.use { c ->
            while (c.moveToNext() && out.length() < limit) {
                val address = c.getString(2) ?: continue
                if (isHidden(address, c.getString(3) ?: "")) continue
                out.put(JSONObject().apply {
                    put("id", c.getLong(0).toString())
                    put("thread_id", c.getLong(1).toString())
                    put("address", address)
                    put("body", c.getString(3) ?: "")
                    put("date", c.getLong(4))
                    put(
                        "direction",
                        if (c.getInt(5) == Telephony.Sms.MESSAGE_TYPE_INBOX) "incoming" else "outgoing"
                    )
                })
            }
        }
        return JSONObject().put("messages", out)
    }

    private fun send(params: JSONObject): JSONObject {
        if (!AgentBridge.canSend(this)) {
            throw RpcError("ارسال پیامک توسط ایجنت در تنظیمات اپ خاموش است")
        }
        val to = params.optString("to").trim()
        val text = params.optString("text")
        if (to.isEmpty() || text.isBlank()) throw RpcError("to و text لازم است")
        if (isHidden(to)) throw RpcError("این شماره در تنظیمات اپ از ایجنت پنهان شده است")
        val subId = simOf(params)
        val latch = CountDownLatch(1)
        var resultCode = Int.MIN_VALUE
        SmsSender.sendNow(this, subId, to, text) { code ->
            resultCode = code
            latch.countDown()
        }
        val finished = latch.await(120, TimeUnit.SECONDS)
        val sent = finished && SmsSender.isSuccess(resultCode)
        return JSONObject().apply {
            put("sent", sent)
            put("to", to)
            put("sub_id", subId)
            if (finished) put("result_code", resultCode)
            if (!sent) {
                put(
                    "message_fa",
                    if (finished) SmsSender.failureMessageFa(resultCode)
                    else "نتیجه ارسال از اپراتور در مهلت مقرر نرسید؛ وضعیت را در گفتگو بررسی کن."
                )
            }
        }
    }

    private fun recipientsOf(params: JSONObject): List<String> {
        val arr = params.optJSONArray("recipients") ?: throw RpcError("recipients لازم است")
        val list = (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }
        if (list.isEmpty()) throw RpcError("recipients خالی است")
        return list
    }

    private fun bulkPreview(params: JSONObject): JSONObject {
        val recipients = recipientsOf(params)
        val visible = recipients.filter { !isHidden(it) }
        return JSONObject().apply {
            put("recipients", recipients.size)
            put("skipped_hidden", recipients.size - visible.size)
            put("estimate_minutes", NativeCore.bulkMinutes(visible.size))
            put("interval_secs", AppStore.bulkIntervalSecs(this@PeerService))
            put("max_per_hour", NativeCore.perHour())
            put("max_per_day", NativeCore.perDay())
            put("queue_pending", SendQueueService.pendingCount(this@PeerService))
        }
    }

    private fun bulkSend(params: JSONObject): JSONObject {
        if (!AgentBridge.canBulkSend(this)) {
            throw RpcError("ارسال انبوه توسط ایجنت در تنظیمات اپ خاموش است")
        }
        val text = params.optString("text")
        if (text.isBlank()) throw RpcError("text لازم است")
        val recipients = recipientsOf(params)
        val visible = recipients.filter { !isHidden(it) }
        if (visible.isEmpty()) throw RpcError("همه گیرنده‌ها در تنظیمات اپ پنهان‌اند")
        // اینتروال درخواستی ایجنت فقط اگر از تنظیم کاربر کندتر باشد اعمال می‌شود؛
        // تنظیم کاربر سقف سرعت است و ایجنت نمی‌تواند تندترش کند.
        if (params.has("interval_secs")) {
            val want = params.optInt("interval_secs", 0)
            if (want in 3..30 && want > AppStore.bulkIntervalSecs(this)) {
                AppStore.setBulkIntervalSecs(this, want)
            }
        }
        val queued = SendQueueService.enqueueBulk(this, simOf(params), visible, text)
        return JSONObject().apply {
            put("queued", queued)
            put("skipped_hidden", recipients.size - visible.size)
            put("estimate_minutes", NativeCore.bulkMinutes(queued))
            put("interval_secs", AppStore.bulkIntervalSecs(this@PeerService))
        }
    }

    private fun queueStatus(): JSONObject {
        val st = SendQueueService.status(this)
        return JSONObject().apply {
            put("pending", st.pending)
            put("paused", st.paused)
            put("running", st.running)
            put("consecutive_stops", st.consecutiveStops)
            put("cooldown_until", st.cooldownUntil)
            put("last_error_fa", st.lastErrorFa)
            put("sent_last_hour", st.sentLastHour)
            put("sent_today", st.sentToday)
            put("interval_secs", AppStore.bulkIntervalSecs(this@PeerService))
            put("max_per_hour", NativeCore.perHour())
            put("max_per_day", NativeCore.perDay())
            put("cooldown_secs", NativeCore.cooldown())
        }
    }

    /** پیام مستقیم ایجنت به کاربر در تب «ارتباط با ایجنت»؛ پیوست تا سقف عملی ۱۰۰ مگابایت. */
    private fun agentChat(params: JSONObject): JSONObject {
        val text = params.optString("text")
        val att = params.optJSONObject("attachment")
        var savedName = ""
        var savedPath = ""
        var mime = ""
        if (att != null) {
            val b64 = att.optString("data_base64")
            if (b64.length > 140_000_000) throw RpcError("پیوست بزرگ‌تر از سقف عملی ۱۰۰ مگابایت است")
            val bytes = runCatching {
                android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            }.getOrElse { throw RpcError("پیوست خوانا نیست") }
            savedName = att.optString("name").ifBlank { "file" }
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
            mime = att.optString("mime").ifBlank { "application/octet-stream" }
            val dir = java.io.File(filesDir, "agent_chat").apply { mkdirs() }
            val f = java.io.File(dir, "${System.currentTimeMillis()}_$savedName")
            f.writeBytes(bytes)
            savedPath = f.absolutePath
        }
        val msg = JSONObject().apply {
            put("id", params.optString("id").ifBlank { "agent-${System.currentTimeMillis()}" })
            put("from", "agent")
            put("text", text)
            put("ts", System.currentTimeMillis())
            put("status", "delivered")
            if (savedPath.isNotBlank()) {
                put("attachment_name", savedName)
                put("attachment_path", savedPath)
                put("attachment_mime", mime)
            }
        }
        AppStore.addAgentChat(this, msg)
        Notify.show(
            this, "ایجنت",
            text.ifBlank { "پیوست تازه: $savedName" }
        )
        return JSONObject().put("delivered", true).put("id", msg.getString("id"))
    }

    /** پاک‌کردن کل چت ایجنت روی گوشی به درخواست ایجنت؛ پیامک‌های گوشی دست نمی‌خورند. */
    private fun agentChatClear(): JSONObject {
        val cleared = AppStore.clearAgentChat(this)
        cleared.attachmentPaths.forEach { p ->
            runCatching { java.io.File(p).delete() }
        }
        runCatching { java.io.File(filesDir, "agent_chat").listFiles()?.forEach { it.delete() } }
        return JSONObject()
            .put("cleared", cleared.count)
            .put("ok", true)
    }

    /** مخاطبین گوشی برای ایجنت؛ شماره پنهان/بلاک/اسپم طبق تنظیمات حذف می‌شود. */
    private fun contacts(query: String, limit: Int): JSONObject {
        requireRead()
        val out = JSONArray()
        val seen = mutableSetOf<String>()
        val selection = if (query.isBlank()) null
            else "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR " +
                "${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        val args = if (query.isBlank()) null else arrayOf("%$query%", "%$query%")
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE
            ),
            selection, args,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
        )?.use { c ->
            while (c.moveToNext() && out.length() < limit) {
                val name = c.getString(0) ?: continue
                val number = c.getString(1) ?: continue
                if (!seen.add(AppStore.norm(number))) continue
                if (isHidden(number)) continue
                out.put(JSONObject().apply {
                    put("name", name)
                    put("number", number)
                    put("type", c.getInt(2))
                })
            }
        }
        return JSONObject().put("contacts", out)
    }

    private fun listContacts(params: JSONObject): JSONObject =
        contacts("", limitOf(params).coerceAtMost(200))

    private fun searchContacts(params: JSONObject): JSONObject {
        val q = params.optString("query").trim()
        if (q.isEmpty()) throw RpcError("query لازم است")
        return contacts(q, limitOf(params))
    }

    private fun limitsJson(): JSONObject = JSONObject().apply {
        put("can_read", AgentBridge.canRead(this@PeerService))
        put("can_send", AgentBridge.canSend(this@PeerService))
        put("can_bulk_send", AgentBridge.canBulkSend(this@PeerService))
        put("hidden_count", AgentBridge.hiddenAddresses(this@PeerService).size)
    }

    private fun setLimits(params: JSONObject): JSONObject {
        fun optBool(key: String): Boolean? =
            if (params.has(key) && !params.isNull(key)) params.optBoolean(key) else null
        val hidden = params.optJSONArray("hidden_addresses")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toSet()
        }
        AgentBridge.setLimits(
            this,
            canRead = optBool("can_read"),
            canSend = optBool("can_send"),
            canBulkSend = optBool("can_bulk_send"),
            hidden = hidden
        )
        return limitsJson()
    }


    companion object {
        private const val CHANNEL = "peer_service_silent_v2"
        private const val NOTIF_ID = 4201

        /** پوشه پایدار هویت/جفت‌سازی/outbox لایه همتا. */
        fun peerDir(context: Context): String =
            File(context.filesDir, "peer").apply { mkdirs() }.absolutePath

        /** راه‌اندازی دوباره خودکار پس از کشته‌شدن سرویس/بستن اپ. */
        fun scheduleRestart(context: Context) {
            runCatching {
                val am = context.getSystemService(android.app.AlarmManager::class.java)
                val pi = PendingIntent.getService(
                    context, 4202,
                    Intent(context, PeerService::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                am?.set(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    android.os.SystemClock.elapsedRealtime() + 3_000,
                    pi
                )
            }
        }

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context, PeerService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}

