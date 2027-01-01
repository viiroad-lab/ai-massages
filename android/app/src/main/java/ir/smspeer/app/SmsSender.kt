package ir.smspeer.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.os.Handler
import android.os.Looper

/**
 * ارسال SMS با وضعیت واقعی: پیام اول «در صف» (OUTBOX) ثبت می‌شود،
 * فقط با نتیجهٔ موفق اپراتور «ارسال‌شده» (SENT) می‌شود و با خطا
 * (مثل اتمام شارژ) «ناموفق» (FAILED). گزارش تحویل اپراتور هم در
 * ستون status ثبت می‌شود تا زیر پیام تحویل واقعی نشان داده شود.
 */
object SmsSender {
    const val ACTION_SENT = "ir.smspeer.app.SMS_SENT"
    const val ACTION_DELIVERED = "ir.smspeer.app.SMS_DELIVERED"

    fun manager(context: Context, subId: Int): SmsManager =
        if (subId >= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(SmsManager::class.java).createForSubscriptionId(subId)
        } else if (subId >= 0) {
            @Suppress("DEPRECATION") SmsManager.getSmsManagerForSubscriptionId(subId)
        } else {
            context.getSystemService(SmsManager::class.java)
        }

    private fun updateRow(context: Context, uri: Uri?, type: Int? = null, status: Int? = null) {
        if (uri == null) return
        val values = ContentValues()
        if (type != null) values.put(Telephony.Sms.TYPE, type)
        if (status != null) values.put(Telephony.Sms.STATUS, status)
        if (values.size() > 0) runCatching { context.contentResolver.update(uri, values, null, null) }
    }

    fun sendNow(contextIn: Context, subId: Int, to: String, text: String, onResult: ((Int) -> Unit)? = null) {
        // کانتکست اپ تا گیرنده‌ها اکتیویتی را نشت ندهند
        val context = contextIn.applicationContext
        val mgr = manager(context, subId)
        val parts = mgr.divideMessage(text)
        val requestCode = (System.nanoTime() % Int.MAX_VALUE).toInt()

        // ثبت اولیه در صف؛ هرگز پیش از تأیید اپراتور «ارسال‌شده» نیست.
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, to)
            put(Telephony.Sms.BODY, text)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
            put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_PENDING)
            if (subId >= 0) put("sub_id", subId)
        }
        val rowUri = runCatching {
            context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
        }.getOrNull()

        val remaining = java.util.concurrent.atomic.AtomicInteger(parts.size)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        var deliveredReceiverRef: BroadcastReceiver? = null
        val sentReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val code = resultCode
                val last = remaining.decrementAndGet() <= 0
                if (code != Activity.RESULT_OK) {
                    if (done.compareAndSet(false, true)) {
                        failed.set(true)
                        runCatching { c.unregisterReceiver(this) }
                        deliveredReceiverRef?.let { runCatching { c.unregisterReceiver(it) } }
                        updateRow(c, rowUri, Telephony.Sms.MESSAGE_TYPE_FAILED,
                            Telephony.Sms.STATUS_FAILED)
                        onResult?.invoke(code)
                    }
                } else if (last && done.compareAndSet(false, true)) {
                    runCatching { c.unregisterReceiver(this) }
                    updateRow(c, rowUri, Telephony.Sms.MESSAGE_TYPE_SENT,
                        Telephony.Sms.STATUS_PENDING)
                    onResult?.invoke(Activity.RESULT_OK)
                }
            }
        }
        register(context, sentReceiver, ACTION_SENT + requestCode)

        val deliveredRemaining = java.util.concurrent.atomic.AtomicInteger(parts.size)
        val deliveredDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val deliveredReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (failed.get()) { runCatching { c.unregisterReceiver(this) }; return }
                // تحویل واقعی فقط وقتی همهٔ بخش‌ها گزارش تحویل دادند؛
                // اولین بخش به‌تنهایی «تحویل شد» نیست.
                if (resultCode != Activity.RESULT_OK) {
                    if (deliveredDone.compareAndSet(false, true)) {
                        runCatching { c.unregisterReceiver(this) }
                        updateRow(c, rowUri, null, Telephony.Sms.STATUS_FAILED)
                    }
                } else if (deliveredRemaining.decrementAndGet() <= 0 &&
                    deliveredDone.compareAndSet(false, true)) {
                    runCatching { c.unregisterReceiver(this) }
                    updateRow(c, rowUri, Telephony.Sms.MESSAGE_TYPE_SENT,
                        Telephony.Sms.STATUS_COMPLETE)
                }
            }
        }
        deliveredReceiverRef = deliveredReceiver
        register(context, deliveredReceiver, ACTION_DELIVERED + requestCode)
        // گزارش تحویل ممکن است هرگز نیاید؛ گیرنده‌ها ابدی نمی‌مانند
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching { context.unregisterReceiver(sentReceiver) }
            runCatching { context.unregisterReceiver(deliveredReceiver) }
        }, 10 * 60 * 1000L)

        val sentIntent = PendingIntent.getBroadcast(
            context, requestCode,
            Intent(ACTION_SENT + requestCode).setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val deliveredIntent = PendingIntent.getBroadcast(
            context, requestCode + 1,
            Intent(ACTION_DELIVERED + requestCode).setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val sentIntents = ArrayList<PendingIntent>().apply { repeat(parts.size) { add(sentIntent) } }
        val deliveredIntents = ArrayList<PendingIntent>().apply { repeat(parts.size) { add(deliveredIntent) } }
        runCatching {
            if (parts.size == 1) {
                mgr.sendTextMessage(to, null, text, sentIntent, deliveredIntent)
            } else {
                mgr.sendMultipartTextMessage(to, null, parts, sentIntents, deliveredIntents)
            }
        }.onFailure {
            failed.set(true)
            runCatching { context.unregisterReceiver(sentReceiver) }
            runCatching { context.unregisterReceiver(deliveredReceiver) }
            updateRow(context, rowUri, Telephony.Sms.MESSAGE_TYPE_FAILED,
                Telephony.Sms.STATUS_FAILED)
            if (done.compareAndSet(false, true)) onResult?.invoke(SmsManager.RESULT_ERROR_GENERIC_FAILURE)
        }
    }

    private fun register(context: Context, receiver: BroadcastReceiver, action: String) {
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
    }

    fun isSuccess(resultCode: Int): Boolean = resultCode == Activity.RESULT_OK

    fun failureMessageFa(resultCode: Int): String = when (resultCode) {
        SmsManager.RESULT_ERROR_NO_SERVICE ->
            "سرویس شبکه در دسترس نیست؛ آنتن و حالت پرواز گوشی را بررسی کن."
        SmsManager.RESULT_ERROR_RADIO_OFF -> "رادیوی گوشی خاموش است."
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED ->
            "سقف ارسال اپراتور/اندروید رد شد؛ صف پس از استراحت ادامه می‌یابد."
        SmsManager.RESULT_ERROR_NULL_PDU -> "خطای داخلی قالب پیام؛ پیام در صف ماند."
        else ->
            "احتمالاً سیم‌کارت اعتبار ندارد یا اپراتور ارسال را موقتاً محدود کرده است. اعتبار سیم‌کارت را بررسی کن."
    }
}
