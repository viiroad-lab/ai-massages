package ir.smspeer.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.provider.Telephony

/**
 * دریافت SMS در نقش پیش‌فرض: ذخیره در ارائه‌دهنده سیستم، دسته‌بندی محلی
 * (بلاک/اسپم/بی‌صدا)، اعلان و تحویل به ایجنت طبق تنظیمات.
 * پیام بلاک/اسپم حذف نمی‌شود؛ خوانده‌شده علامت می‌خورد و اعلان ندارد.
 */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val address = messages.firstOrNull()?.originatingAddress ?: return
        val body = messages.joinToString("") { it.messageBody ?: "" }
        val subId = intent.getIntExtra("subscription", -1)

        val blocked = AppStore.isBlocked(context, address)
        val spam = !blocked && AppStore.isSpam(context, address, body)
        val muted = AppStore.isMuted(context, address)
        val quiet = (blocked || spam) && AppStore.quietSpamBlocked(context)

        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address)
            put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.READ, if (quiet) 1 else 0)
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
            if (subId >= 0) put("sub_id", subId)
        }
        runCatching { context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values) }

        // پیام تازه گفتگوی بایگانی‌شده را خودکار از بایگانی بیرون می‌آورد
        if (!quiet && AppStore.isArchived(context, address)) {
            AppStore.setArchived(context, address, false)
        }

        if (!quiet && !muted && AppStore.notificationsOn(context)) {
            val title = Notify.contactName(context, address)
            val text = if (AppStore.notifPreview(context)) body else "پیامک تازه دریافت شد"
            Notify.show(context, title, text)
        }
        // بلاک/اسپم طبق تنظیمات از ایجنت پنهان می‌ماند
        if (!(quiet && AppStore.hideBlockedSpamFromAgent(context))) {
            AgentBridge.onIncomingSms(context, address, body, subId)
        }
    }
}

/** دریافت MMS (WAP push)؛ دانلود بدنه از مسیر سیستمی در مرحله بعد کامل می‌شود. */
class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (AppStore.notificationsOn(context)) {
            Notify.show(context, "پیام چندرسانه‌ای", "یک MMS دریافت شد؛ برای دیدنش گفتگو را باز کن.")
        }
        AgentBridge.onIncomingMms(context)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            SendQueueService.resume(context)
            PeerService.start(context)
        }
    }
}

/** پاسخ سریع «RESPOND_VIA_MESSAGE» از اعلان تماس ردشده. */
class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val to = intent?.data?.schemeSpecificPart
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
        if (!to.isNullOrBlank() && !text.isNullOrBlank()) {
            SmsSender.sendNow(this, -1, to, text)
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

object Notify {
    private const val CHANNEL = "sms_incoming"

    fun contactName(context: Context, address: String): String {
        val uri = android.net.Uri.withAppendedPath(
            android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            android.net.Uri.encode(address)
        )
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) ?: address else address } ?: address
        }.getOrDefault(address)
    }

    fun show(context: Context, title: String, body: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "پیامک ورودی", NotificationManager.IMPORTANCE_HIGH)
        )
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), notif) }
    }
}


/** ارائه فایل پیوست گفتگوی ایجنت به اپ‌های دیگر با مجوز موقت. */
class AgentFileProvider : android.content.ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun query(
        uri: android.net.Uri, projection: Array<out String>?,
        selection: String?, selectionArgs: Array<out String>?, sortOrder: String?,
    ): android.database.Cursor? = null
    override fun getType(uri: android.net.Uri): String =
        android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(
            uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
        ) ?: "application/octet-stream"
    override fun insert(uri: android.net.Uri, values: ContentValues?): android.net.Uri? = null
    override fun delete(uri: android.net.Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(
        uri: android.net.Uri, values: ContentValues?, s: String?, a: Array<out String>?,
    ): Int = 0
    override fun openFile(
        uri: android.net.Uri, mode: String,
    ): android.os.ParcelFileDescriptor? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        if (name.contains('/') || name.contains("..")) return null
        val dir = java.io.File(ctx.filesDir, "agent_chat")
        val f = java.io.File(dir, name)
        if (!f.canonicalPath.startsWith(dir.canonicalPath)) return null
        if (!f.exists()) return null
        return android.os.ParcelFileDescriptor.open(
            f, android.os.ParcelFileDescriptor.MODE_READ_ONLY
        )
    }
}
