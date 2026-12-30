package com.lagradost.desktop.iptv

import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap

/** The two lists of an Xtream login that are too long to keep in memory */
internal enum class XtreamKind(val categories: String, val list: String, val idField: String, val pictureField: String) {
    Movies("get_vod_categories", "get_vod_streams", "stream_id", "stream_icon"),
    Series("get_series_categories", "get_series", "series_id", "cover"),
}

/** One film or series of a list: what a card needs, and no login */
internal class XtreamItem(val id: String, val extension: String?, val rating: Double?, val year: Int?, val picture: String?, val name: String)

/**
 * The films or series of a login, in a file. A provider has 100,000 films and more: as objects they take hundreds of MB, and asking the server for
 * every category of Home takes minutes. The list is read once, written sorted by category, and only the parts on screen are read back. The first
 * titles of all categories lie together at the start of the file, so Home is one short read also from a slow hard disk.
 *
 * A line is "id, extension, rating, year, picture, name" with tabs between. The end of the file says where each category is.
 */
internal class XtreamCatalog private constructor(private val file: File, val at: Long, val total: Int, val rows: List<Row>) {
    /** A category; [head] and [tail]: where its first titles and the others start in the file */
    class Row(val name: String, val count: Int, val head: Long, val headEnd: Long, val tail: Long, val tailEnd: Long, val recent: Boolean)

    private val byName = rows.associateBy { it.name }

    /** Where a page starts, for the pages already read (a page is found by counting lines from there) */
    private val pageStarts = ConcurrentHashMap<Pair<String, Int>, Long>()

    fun hasNext(name: String, page: Int): Boolean = (byName[name]?.count ?: 0) > FIRST_PAGE + (page - 1) * PAGE

    /** Page 1 has [FIRST_PAGE] titles, the others [PAGE]; empty after the last one */
    fun page(name: String, page: Int): List<XtreamItem> {
        val row = byName[name] ?: return emptyList()
        RandomAccessFile(file, "r").use { f ->
            if (page <= 1) return lines(f, row.head, row.headEnd, FIRST_PAGE).first.mapNotNull(::parse)
            if (FIRST_PAGE + (page - 2) * PAGE >= row.count) return emptyList()
            var known = page
            while (known > 2 && !pageStarts.containsKey(name to known)) known--
            var from = pageStarts[name to known] ?: row.tail
            while (known < page) {
                from = lines(f, from, row.tailEnd, PAGE).second
                known++
                pageStarts[name to known] = from
            }
            val (text, next) = lines(f, from, row.tailEnd, PAGE)
            if (pageStarts.size > 512) pageStarts.clear()
            pageStarts[name to page + 1] = next
            return text.mapNotNull(::parse)
        }
    }

    /** The titles with every word of [query] in their name; those that start with it come first */
    fun search(query: String, limit: Int): List<XtreamItem> {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val first = ArrayList<XtreamItem>()
        val others = ArrayList<XtreamItem>()
        scan { line ->
            val name = nameStart(line)
            if (name > 0 && words.all { line.indexOf(it, name, ignoreCase = true) >= 0 }) {
                val starts = line.startsWith(query.trim(), name, ignoreCase = true)
                val into = if (starts) first else others
                if (into.size < limit) parse(line)?.let { into += it }
            }
            first.size < limit
        }
        return (first + others).distinctBy { it.id }.take(limit)
    }

    fun find(id: String): XtreamItem? {
        var found: XtreamItem? = null
        val start = "$id\t"
        scan { line ->
            if (line.startsWith(start)) found = parse(line)
            found == null
        }
        return found
    }

    /** Every title once, a line at a time ("Recently added" repeats titles of the categories: it is left out); stops when [each] says false */
    private fun scan(each: (String) -> Boolean) {
        val own = rows.filter { !it.recent }
        if (own.isEmpty()) return
        for ((from, until) in listOf(own.first().head to own.last().headEnd, own.first().tail to own.last().tailEnd)) {
            if (until <= from) continue
            file.inputStream().use { raw ->
                raw.skipNBytes(from)
                val reader = Limited(raw, until - from).bufferedReader(Charsets.UTF_8)
                while (true) if (!each(reader.readLine() ?: break)) return
            }
        }
    }

    private class Limited(private val raw: java.io.InputStream, private var left: Long) : java.io.InputStream() {
        override fun read(): Int = if (left <= 0) -1 else raw.read().also { if (it >= 0) left-- }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            return raw.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }
    }

    companion object {
        const val FIRST_PAGE = 30
        const val PAGE = 120
        const val RECENT = "Recently added"
        private const val RECENT_TITLES = 100
        private const val OTHER = "Other"
        private const val MAGIC = 0x4543_5349_5054_5631L // "ECSIPTV1"
        /** More than any provider has; a server that never stops sending must not fill the disk */
        private const val MAX_TITLES = 600_000

        /** At most [max] lines from [from], and where the next one starts */
        private fun lines(f: RandomAccessFile, from: Long, until: Long, max: Int): Pair<List<String>, Long> {
            val out = ArrayList<String>(max)
            val buffer = ByteArray(32 * 1024)
            val line = java.io.ByteArrayOutputStream(256)
            var at = from
            f.seek(from)
            while (at < until && out.size < max) {
                val n = f.read(buffer, 0, minOf(buffer.size.toLong(), until - at).toInt())
                if (n <= 0) break
                var start = 0
                for (i in 0 until n) if (buffer[i] == '\n'.code.toByte()) {
                    line.write(buffer, start, i - start)
                    out += line.toString(Charsets.UTF_8)
                    line.reset()
                    start = i + 1
                    if (out.size == max) return out to at + start
                }
                line.write(buffer, start, n - start)
                at += n
            }
            return out to at
        }

        private fun nameStart(line: String): Int {
            var at = 0
            repeat(5) { at = line.indexOf('\t', at) + 1; if (at == 0) return -1 }
            return at
        }

        private fun parse(line: String): XtreamItem? {
            val f = line.split('\t', limit = 6)
            if (f.size < 6) return null
            return XtreamItem(f[0], f[1].ifEmpty { null }, f[2].toDoubleOrNull(), f[3].toIntOrNull(), f[4].ifEmpty { null }, f[5])
        }

        /** "Dune (2021)", "Dune [2021]" or "Dune - 2021"; not "Blade Runner 2049" */
        private val yearInName = Regex("""(?:[(\[]|- )(19[2-9]\d|20[0-4]\d)(?:[)\]]|\s*$)""")

        /**
         * Writes the list that [produce] hands over, one title at a time, into [target]. The lines are collected in blocks (no object per title:
         * about 17 MB for 100,000) and written category by category.
         */
        suspend fun write(target: File, kind: XtreamKind, categories: List<Pair<String, String>>, at: Long, seen: (Int) -> Unit = {}, produce: suspend ((Map<String, String>) -> Unit) -> Unit): XtreamCatalog {
            val blocks = ArrayList<ByteArray>()
            var used = BLOCK
            val where = Ints(); val length = Ints(); val group = Ints()
            val groupOf = HashMap<String, Int>()
            categories.forEachIndexed { i, (id, _) -> groupOf.putIfAbsent(id, i) }
            val newest = PriorityQueue<Pair<Long, Int>>(compareBy { it.first })
            fun clean(s: String?) = s.orEmpty().trim().let { t -> if (t.any { it < ' ' }) t.map { if (it < ' ') ' ' else it }.joinToString("") else t }
            produce(fun(r: Map<String, String>) {
                val id = clean(r[kind.idField])
                val name = clean(r["name"] ?: r["title"])
                if (id.isEmpty() || name.isEmpty() || where.size >= MAX_TITLES) return
                val rating = r["rating"]?.trim()?.toDoubleOrNull()?.takeIf { it > 0 && it <= 10 }
                val year = (r["year"] ?: r["releaseDate"] ?: r["release_date"])?.trim()?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2100 }
                    ?: yearInName.findAll(name).lastOrNull()?.groupValues?.get(1)?.toInt()
                val picture = clean(r[kind.pictureField]).takeIf { it.startsWith("http", true) }
                val line = "$id\t${XtreamTitles.extension(r["container_extension"]).orEmpty()}\t${rating ?: ""}\t${year ?: ""}\t${picture ?: ""}\t$name\n".toByteArray(Charsets.UTF_8)
                if (line.size > BLOCK) return
                if (used + line.size > BLOCK) { blocks += ByteArray(BLOCK); used = 0 }
                line.copyInto(blocks.last(), used)
                val index = where.size
                where += (blocks.size - 1) * BLOCK + used
                length += line.size
                group += groupOf[r["category_id"].orEmpty()] ?: categories.size
                used += line.size
                (r["added"] ?: r["last_modified"])?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.let { added ->
                    if (newest.size < RECENT_TITLES) newest += added to index
                    else if (added > newest.peek().first) { newest.poll(); newest += added to index }
                }
                if (index % 500 == 499) seen(index + 1)
            })
            seen(where.size)

            // the titles of each category, in the provider's order
            val starts = IntArray(categories.size + 2)
            for (i in 0 until where.size) starts[group[i] + 1]++
            for (g in 1 until starts.size) starts[g] += starts[g - 1]
            val sorted = IntArray(where.size)
            val next = starts.copyOf()
            for (i in 0 until where.size) sorted[next[group[i]]++] = i

            class Part(val name: String, val titles: IntArray, val recent: Boolean)
            val names = HashSet<String>()
            fun unique(name: String): String { var n = name; var k = 2; while (!names.add(n)) n = "$name (${k++})"; return n }
            val parts = ArrayList<Part>()
            if (newest.isNotEmpty() && where.size > FIRST_PAGE) {
                val ordered = newest.sortedWith(compareByDescending<Pair<Long, Int>> { it.first }.thenBy { it.second }).map { it.second }.toIntArray()
                parts += Part(unique(RECENT), ordered, true)
            }
            for (g in 0..categories.size) if (starts[g + 1] > starts[g]) {
                parts += Part(unique(categories.getOrNull(g)?.second ?: OTHER), sorted.copyOfRange(starts[g], starts[g + 1]), false)
            }

            target.parentFile?.mkdirs()
            val temp = File(target.path + ".tmp")
            val rows = ArrayList<Row>()
            var position = 0L
            BufferedOutputStream(temp.outputStream(), 256 * 1024).use { out ->
                fun put(titles: IntArray, from: Int, until: Int) {
                    for (i in from until until) {
                        val t = titles[i]
                        out.write(blocks[where[t] / BLOCK], where[t] % BLOCK, length[t])
                        position += length[t]
                    }
                }
                val heads = parts.map { p -> val from = position; put(p.titles, 0, minOf(FIRST_PAGE, p.titles.size)); from to position }
                parts.forEachIndexed { i, p ->
                    val from = position
                    put(p.titles, minOf(FIRST_PAGE, p.titles.size), p.titles.size)
                    rows += Row(p.name, p.titles.size, heads[i].first, heads[i].second, from, position, p.recent)
                }
                writeIndex(out, position, at, where.size, rows)
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return XtreamCatalog(target, at, where.size, rows)
        }

        private fun writeIndex(out: OutputStream, position: Long, at: Long, total: Int, rows: List<Row>) {
            val list = JSONArray(rows.map { r -> JSONArray(listOf<Any>(r.name, r.count, r.head, r.headEnd, r.tail, r.tailEnd, r.recent)) })
            out.write(JSONObject().put("at", at).put("total", total).put("rows", list).toString().toByteArray(Charsets.UTF_8))
            out.write(java.nio.ByteBuffer.allocate(16).putLong(position).putLong(MAGIC).array())
        }

        /** The list written before; null when the file is not one (cut off, an older form) */
        fun open(file: File): XtreamCatalog? = runCatching {
            RandomAccessFile(file, "r").use { f ->
                f.seek(f.length() - 16)
                val index = f.readLong()
                check(f.readLong() == MAGIC)
                val text = ByteArray((f.length() - 16 - index).toInt())
                f.seek(index)
                f.readFully(text)
                val o = JSONObject(String(text, Charsets.UTF_8))
                val rows = o.getJSONArray("rows").let { a -> (0 until a.length()).map { a.getJSONArray(it) } }.map { r ->
                    Row(r.getString(0), r.getInt(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getBoolean(6))
                }
                XtreamCatalog(file, o.getLong("at"), o.getInt("total"), rows)
            }
        }.getOrNull()

        private const val BLOCK = 1 shl 20

        /** A growing list of plain ints (a List<Int> of 100,000 titles is 100,000 objects) */
        private class Ints {
            private var values = IntArray(1024)
            var size = 0
                private set
            operator fun plusAssign(v: Int) { if (size == values.size) values = values.copyOf(size * 2); values[size++] = v }
            operator fun get(i: Int) = values[i]
        }
    }
}

/** Reads, keeps and renews the film and series lists of the logins (see [XtreamCatalog]) */
internal object XtreamLists {
    private const val TAG = "Iptv"
    /** A list older than this is shown at once and read again behind it */
    private const val FRESH_MS = 24 * 3_600_000L
    private const val RETRY_MS = 10 * 60_000L

    /** Titles read so far of the lists being read now, by "playlist/kind" (Settings shows it) */
    val progress = mutableStateMapOf<String, Int>()

    // not the scope of who asks: leaving Home while a long list is read must not throw away what is already here
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val open = ConcurrentHashMap<String, XtreamCatalog>()
    private val running = HashMap<String, Deferred<XtreamCatalog>>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    /** One long list at a time per login */
    private val oneByOne = ConcurrentHashMap<String, Mutex>()

    internal var root: () -> File = { File(AndroidRuntime.cacheDir(), "iptv") }

    fun key(id: String, kind: XtreamKind) = "$id/${kind.name}"
    private fun folder(id: String) = File(root(), id.filter { it.isLetterOrDigit() || it == '-' })
    private fun written(id: String, kind: XtreamKind): List<File> =
        folder(id).listFiles { f -> f.name.startsWith("${kind.name}-") && f.name.endsWith(".list") }.orEmpty()
            .sortedByDescending { it.nameWithoutExtension.substringAfterLast('-').toLongOrNull() ?: 0L }

    /** The list if it is already open: no disk, no network */
    fun peek(id: String, kind: XtreamKind): XtreamCatalog? = open[key(id, kind)]

    /** The list that was read before, however old; null when there is none */
    suspend fun stored(p: IptvPlaylist, kind: XtreamKind): XtreamCatalog? = peek(p.id, kind) ?: withContext(Dispatchers.IO) {
        written(p.id, kind).firstNotNullOfOrNull { XtreamCatalog.open(it) }?.also { open.putIfAbsent(key(p.id, kind), it) }
    }

    /** The list: the stored one at once (an old one is renewed behind it), else read from the server */
    suspend fun of(p: IptvPlaylist, kind: XtreamKind): XtreamCatalog {
        val have = stored(p, kind) ?: return refresh(p, kind).await()
        val now = System.currentTimeMillis()
        if (now - have.at > FRESH_MS && now - (failedAt[key(p.id, kind)] ?: 0L) > RETRY_MS) refresh(p, kind)
        return have
    }

    /** Reads the list from the server; who asks while it is being read gets the same one */
    fun refresh(p: IptvPlaylist, kind: XtreamKind): Deferred<XtreamCatalog> = synchronized(running) {
        val key = key(p.id, kind)
        running[key]?.takeIf { it.isActive } ?: scope.async {
            try {
                oneByOne.getOrPut(p.id) { Mutex() }.withLock { read(p, kind) }
            } catch (t: Throwable) {
                failedAt[key] = System.currentTimeMillis()
                Log.w(TAG, "${kind.name.lowercase()} of ${p.name} not read: ${(t as? XtreamException)?.message ?: t.javaClass.simpleName}")
                throw t
            } finally {
                progress.remove(key)
            }
        }.also { running[key] = it }
    }

    private suspend fun read(p: IptvPlaylist, kind: XtreamKind): XtreamCatalog {
        val key = key(p.id, kind)
        progress[key] = 0
        // without the names of the categories the titles are still worth showing
        val categories = try { Xtream.categories(p, kind.categories) } catch (e: XtreamException) {
            if (e.problem != XtreamProblem.ServerError && e.problem != XtreamProblem.NotXtream) throw e
            emptyList()
        }
        val fields = setOf(kind.idField, "name", "title", kind.pictureField, "category_id", "container_extension", "rating", "year", "releaseDate", "release_date", "added", "last_modified")
        val at = System.currentTimeMillis()
        val target = File(folder(p.id), "${kind.name}-$at.list")
        suspend fun file(produce: suspend ((Map<String, String>) -> Unit) -> Unit) = XtreamCatalog.write(target, kind, categories, at, { progress[key] = it }, produce)
        val list = try {
            file { row -> Xtream.call(p, mapOf("action" to kind.list), seconds = 300) { Xtream.readRows(it, fields, row) } }
        } catch (e: XtreamException) {
            // some servers give up on the whole list (too long for them) but answer category by category
            if (categories.isEmpty() || (e.problem != XtreamProblem.ServerError && e.problem != XtreamProblem.NotXtream)) throw e
            file { row -> byCategory(p, kind, categories, fields, e, row) }
        }
        // the login was removed or points to another server since (see forget)
        if (!currentCoroutineContext().isActive) { target.delete(); currentCoroutineContext().ensureActive() }
        if (list.total == 0) target.delete()
        else {
            open[key] = list
            // another thread may still read the old file (Windows keeps it then): it goes with the next list
            written(p.id, kind).filter { it != target }.forEach { it.delete() }
        }
        failedAt.remove(key)
        Log.i(TAG, "${kind.name.lowercase()} of ${p.name}: ${list.total} titles in ${list.rows.size} rows")
        // a list that came back empty is the server saying this login has none: its source goes
        IptvPlaylists.offers(p.id, kind, list.total > 0)
        return list
    }

    private suspend fun byCategory(
        p: IptvPlaylist, kind: XtreamKind, categories: List<Pair<String, String>>, fields: Set<String>, whole: XtreamException, row: (Map<String, String>) -> Unit,
    ) {
        var answered = false
        categories.forEachIndexed { i, (id, _) ->
            try {
                Xtream.call(p, mapOf("action" to kind.list, "category_id" to id), seconds = 120) { input -> Xtream.readRows(input, fields) { r -> row(r + ("category_id" to id)) } }
                answered = true
            } catch (_: XtreamException) {
                // the first categories all fail: the server is down, not only slow with long lists
                if (!answered && i >= 2) throw whole
            }
        }
        if (!answered) throw whole
    }

    fun forget(id: String) {
        XtreamKind.entries.forEach { k ->
            open.remove(key(id, k))
            failedAt.remove(key(id, k))
            synchronized(running) { running.remove(key(id, k)) }?.cancel()
        }
        runCatching { folder(id).deleteRecursively() }
    }
}
