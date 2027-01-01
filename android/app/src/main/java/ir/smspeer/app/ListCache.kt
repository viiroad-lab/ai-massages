package ir.smspeer.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * کش واقعی فهرست گفتگوها و پیام‌های گفتگو (حافظه + دیسک خصوصی اپ).
 *
 * الگو stale-while-revalidate است: هنگام بازشدن صفحه، کش همان لحظه روی
 * صفحه می‌نشیند و تازه‌سازی از ارائه‌دهنده پیامک در پس‌زمینه انجام و
 * جایگزین می‌شود؛ پس لود اولیه منتظر کوئری‌های کند نمی‌ماند و داده کهنه
 * هم بیش از چند لحظه دیده نمی‌شود.
 *
 * فایل‌ها در filesDir/list_cache (خصوصی اپ، بدون دسترسی اپ دیگر) و با
 * نوشتن اتمیک (فایل موقت + rename) ذخیره می‌شوند تا کشتن اپ وسط نوشتن،
 * کش را خراب نکند. سقف اندازه دارد تا رشد بی‌نهایت نکند.
 */
object ListCache {
    private const val VERSION = 1
    private const val MAX_THREADS = 120
    private const val MAX_MESSAGES = 90

    data class ThreadsEntry(
        val items: List<ThreadInfo>,
        val nextOffset: Int,
        val hasMore: Boolean,
        val ts: Long,
    )

    data class MessagesEntry(
        val items: List<Msg>,
        val hasMoreOlder: Boolean,
        /** شناسه قدیمی‌ترین ردیف خام خوانده‌شده؛ مرز صفحه بعدی (کلیدی). */
        val oldestRawId: Long?,
        val ts: Long,
    )

    private val diskIo = Executors.newSingleThreadExecutor()
    private val memThreads = mutableMapOf<String, ThreadsEntry>()
    private val memMessages = mutableMapOf<Long, MessagesEntry>()
    // سنگ قبر باطل‌سازی: حذف فایل ناهم‌زمان است و خواندن هم‌زمان نباید
    // کش باطل‌شده را از روی دیسک زنده کند
    @Volatile private var threadsInvalidatedAt = 0L
    @Volatile private var allMessagesInvalidatedAt = 0L
    private val messagesInvalidatedAt = mutableMapOf<Long, Long>()

    private fun dir(c: Context): File =
        File(c.applicationContext.filesDir, "list_cache").apply { mkdirs() }

    private fun threadsFile(c: Context, section: Section) =
        File(dir(c), "threads_${section.name}.json")

    private fun messagesFile(c: Context, threadId: Long) =
        File(dir(c), "msgs_$threadId.json")

    // ---------- فهرست گفتگوها ----------

    /** خواندن هم‌زمان کش (حافظه، وگرنه دیسک)؛ فایل کوچک و سقف‌دار است. */
    fun loadThreads(c: Context, section: Section): ThreadsEntry? {
        synchronized(memThreads) { memThreads[section.name]?.let { return it } }
        val entry = runCatching {
            val f = threadsFile(c, section)
            if (!f.exists()) return@runCatching null
            val root = JSONObject(f.readText())
            if (root.optInt("v") != VERSION) return@runCatching null
            val arr = root.optJSONArray("items") ?: JSONArray()
            val items = mutableListOf<ThreadInfo>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                items += ThreadInfo(
                    threadId = o.optLong("id"),
                    address = o.optString("address"),
                    name = o.optString("name").ifBlank { o.optString("address") },
                    snippet = o.optString("snippet"),
                    date = o.optLong("date"),
                    unread = o.optInt("unread"),
                    read = o.optBoolean("read", true),
                )
            }
            if (items.isEmpty() || root.optLong("ts") <= threadsInvalidatedAt) null
            else ThreadsEntry(
                items = items,
                nextOffset = root.optInt("next_offset", items.size),
                hasMore = root.optBoolean("has_more", true),
                ts = root.optLong("ts"),
            )
        }.getOrNull()
        if (entry != null) synchronized(memThreads) { memThreads[section.name] = entry }
        return entry
    }

    fun saveThreads(c: Context, section: Section, entry: ThreadsEntry) {
        val capped = entry.copy(items = entry.items.take(MAX_THREADS))
        synchronized(memThreads) { memThreads[section.name] = capped }
        val app = c.applicationContext
        diskIo.execute {
            runCatching {
                val arr = JSONArray()
                capped.items.forEach { t ->
                    arr.put(JSONObject().apply {
                        put("id", t.threadId); put("address", t.address)
                        put("name", t.name); put("snippet", t.snippet)
                        put("date", t.date); put("unread", t.unread)
                        put("read", t.read)
                    })
                }
                val root = JSONObject().apply {
                    put("v", VERSION); put("ts", capped.ts)
                    put("next_offset", capped.nextOffset)
                    put("has_more", capped.hasMore); put("items", arr)
                }
                writeAtomic(threadsFile(app, section), root.toString())
            }
        }
    }

    // ---------- پیام‌های یک گفتگو ----------

    fun loadMessages(c: Context, threadId: Long): MessagesEntry? {
        synchronized(memMessages) { memMessages[threadId]?.let { return it } }
        val entry = runCatching {
            val f = messagesFile(c, threadId)
            if (!f.exists()) return@runCatching null
            val root = JSONObject(f.readText())
            if (root.optInt("v") != VERSION) return@runCatching null
            val arr = root.optJSONArray("items") ?: JSONArray()
            val items = mutableListOf<Msg>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                items += Msg(
                    id = o.optLong("id"),
                    body = o.optString("body"),
                    date = o.optLong("date"),
                    incoming = o.optBoolean("incoming"),
                    type = o.optInt("type"),
                    read = o.optBoolean("read", true),
                    subId = o.optInt("sub_id", -1),
                    status = o.optInt("status", -1),
                )
            }
            val invalidatedAt = maxOf(
                allMessagesInvalidatedAt,
                synchronized(messagesInvalidatedAt) { messagesInvalidatedAt[threadId] ?: 0L }
            )
            if (items.isEmpty() || root.optLong("ts") <= invalidatedAt) null
            else MessagesEntry(
                items = items.sortedBy { it.id },
                hasMoreOlder = root.optBoolean("has_more_older", true),
                oldestRawId = if (root.has("oldest_raw_id") && !root.isNull("oldest_raw_id"))
                    root.optLong("oldest_raw_id") else items.minOfOrNull { it.id },
                ts = root.optLong("ts"),
            )
        }.getOrNull()
        if (entry != null) synchronized(memMessages) { memMessages[threadId] = entry }
        return entry
    }

    fun saveMessages(c: Context, threadId: Long, entry: MessagesEntry) {
        // تازه‌ترین پیام‌ها نگه داشته می‌شوند؛ قدیمی‌ترها با صفحه‌بندی برمی‌گردند
        val sorted = entry.items.sortedBy { it.id }
        val kept = sorted.takeLast(MAX_MESSAGES)
        // اگر بریده شد، مرز صفحه بعدی قدیمی‌ترین پیام نگه‌داشته‌شده است،
        // نه مرز عمیق قبلی؛ وگرنه هنگام بازگشت پیام‌های میانی جا می‌افتادند
        val capped = if (kept.size < sorted.size) entry.copy(
            items = kept, hasMoreOlder = true,
            oldestRawId = kept.minOfOrNull { it.id }
        ) else entry.copy(items = kept)
        synchronized(memMessages) { memMessages[threadId] = capped }
        val app = c.applicationContext
        diskIo.execute {
            runCatching {
                val arr = JSONArray()
                capped.items.forEach { m ->
                    arr.put(JSONObject().apply {
                        put("id", m.id); put("body", m.body); put("date", m.date)
                        put("incoming", m.incoming); put("type", m.type)
                        put("read", m.read); put("sub_id", m.subId); put("status", m.status)
                    })
                }
                val root = JSONObject().apply {
                    put("v", VERSION); put("ts", capped.ts)
                    put("has_more_older", capped.hasMoreOlder)
                    capped.oldestRawId?.let { put("oldest_raw_id", it) }
                    put("items", arr)
                }
                writeAtomic(messagesFile(app, threadId), root.toString())
            }
        }
    }

    // ---------- باطل‌کردن ----------

    /** دسته‌بندی/حذف عوض شد؛ کش فهرست نباید حتی لحظه‌ای کهنه دیده شود. */
    fun invalidateThreads(c: Context) {
        threadsInvalidatedAt = System.currentTimeMillis()
        synchronized(memThreads) { memThreads.clear() }
        val app = c.applicationContext
        diskIo.execute {
            runCatching {
                dir(app).listFiles()?.forEach {
                    if (it.name.startsWith("threads_")) it.delete()
                }
            }
        }
    }

    fun invalidateMessages(c: Context, threadId: Long) {
        synchronized(messagesInvalidatedAt) {
            messagesInvalidatedAt[threadId] = System.currentTimeMillis()
        }
        synchronized(memMessages) { memMessages.remove(threadId) }
        val app = c.applicationContext
        diskIo.execute { runCatching { messagesFile(app, threadId).delete() } }
    }

    /** بلاک پیام خاص معلوم نیست مال کدام نخ است؛ همه کش پیام‌ها پاک می‌شود. */
    fun invalidateAllMessages(c: Context) {
        allMessagesInvalidatedAt = System.currentTimeMillis()
        synchronized(memMessages) { memMessages.clear() }
        val app = c.applicationContext
        diskIo.execute {
            runCatching {
                dir(app).listFiles()?.forEach {
                    if (it.name.startsWith("msgs_")) it.delete()
                }
            }
        }
    }

    private fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            // بعضی فایل‌سیستم‌ها rename روی فایل موجود را رد می‌کنند
            target.delete()
            if (!tmp.renameTo(target)) tmp.delete()
        }
    }
}
