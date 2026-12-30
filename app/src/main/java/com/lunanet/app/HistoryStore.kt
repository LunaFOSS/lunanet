package com.lunanet.app

import android.database.DatabaseErrorHandler
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

private const val HISTORY_VERSION = 3
// Android's default corruption handler deletes the file and retries the open.
// A failed history read must leave the original available for recovery.
private val preserveHistory = DatabaseErrorHandler { throw SQLiteDatabaseCorruptException() }
internal class UnsupportedHistoryVersion : IllegalArgumentException()

// Only row numbers and ciphertext go to SQLite. A temporary session's key
// exists only in memory. Persistent keys are wrapped by the Keystore vault.
internal class HistoryStore(
    private val file: File,
    private val readSettings: () -> String?,
    private val writeSettings: (String) -> Unit,
) {
    constructor(vault: Vault) : this(vault.activityFile, { vault.read("history") }, { vault.write("history", it) })

    companion object {
        fun bookmarks(vault: Vault): HistoryStore {
            val file = File(vault.activityFile.parentFile, "investigations.db")
            return HistoryStore(file, {
                vault.read("investigations").also { settings ->
                    // Even an empty investigation may contain a note without any activity rows.
                    check(!file.exists() || settings != null && Doc(settings).has("key"))
                }
            }, { vault.write("investigations", it) })
        }
    }

    private var db: SQLiteDatabase? = null
    private val nextId = AtomicLong()
    private class Pending(val n: Long, @Volatile var temporary: Boolean) {
        val counts = IntArray(capturePartNames.size)
        @Volatile var size = 0L
    }
    private val pending = ConcurrentHashMap<String, Pending>()
    // Only the serial writer finishes flows. Keep each owner pending until
    // its row commits so a failed transaction cannot orphan stored chunks.
    private val finishing = mutableListOf<String>()
    private val activeBytes = AtomicLong()
    val pendingBytes get() = activeBytes.get()
    // Negative activity IDs belong to this session. Chunks use the absolute ID,
    // reserved before we know if a connection will span a pause.
    private var key = newCaptureKey()
    private var sessionKey = newCaptureKey()
    private var hasSavedKey = false
    val persistentKeyAvailable get() = hasSavedKey
    @Volatile private var saving = false
    private val chunkKeys = ConcurrentHashMap<Long, SecretKeySpec>()
    private fun rowKey(n: Long) = if (n < 0) sessionKey else key
    @get:Synchronized private val database: SQLiteDatabase
        get() = db ?: SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.CREATE_IF_NECESSARY, preserveHistory).also { opened ->
            try {
                opened.execSQL("PRAGMA auto_vacuum=FULL")
                opened.execSQL("CREATE TABLE IF NOT EXISTS activity (n INTEGER PRIMARY KEY, info BLOB NOT NULL, body BLOB)")
                opened.execSQL("CREATE TABLE IF NOT EXISTS chunks (n INTEGER, slot INTEGER, data BLOB NOT NULL, PRIMARY KEY(n,slot)) WITHOUT ROWID")
                // Sparse index for Data usage. Keep all app, day, route and byte
                // information inside the original authenticated activity row.
                opened.execSQL("CREATE TABLE IF NOT EXISTS usage_rows (n INTEGER PRIMARY KEY)")
                opened.execSQL("""CREATE TRIGGER IF NOT EXISTS drop_usage AFTER DELETE ON activity
                    WHEN OLD.n>0 BEGIN DELETE FROM usage_rows WHERE n=OLD.n; END""")
                db = opened
            } catch (e: Exception) {
                opened.close()
                throw e
            }
        }

    @Synchronized fun close() { db?.close(); db = null }

    private fun discard() {
        close()
        key = newCaptureKey()
        sessionKey = newCaptureKey()
        saving = false
        hasSavedKey = false
        chunkKeys.clear()
        nextId.set(0)
        pending.clear()
        activeBytes.set(0)
        if (file.exists()) check(SQLiteDatabase.deleteDatabase(file))
    }

    fun saveOptions(options: HistoryOptions) {
        val settings = doc("version" to HISTORY_VERSION, "persistent" to options.persistent, "days" to options.days,
            "captureKiB" to options.captureKiB, "maxMiB" to options.maxMiB, "maxEvents" to options.maxEvents,
            "captureDays" to options.captureDays, "maxCaptureMiB" to options.maxCaptureMiB)
        if (options.persistent || hasSavedKey) settings.put("key", Base64.getEncoder().encodeToString(key.encoded))
        writeSettings(settings.toString())
        hasSavedKey = settings.has("key")
        saving = options.persistent
        if (!saving) pending.values.forEach { it.temporary = true }
    }

    private fun Doc.options(): HistoryOptions {
        // JSONObject.getInt silently narrows oversized values, even to a sentinel.
        fun limit(name: String) = opt(name) as? Int ?: throw UnsupportedHistoryVersion()
        if (limit("version") != HISTORY_VERSION) throw UnsupportedHistoryVersion()
        return HistoryOptions(
            persistent = opt("persistent") as? Boolean ?: throw UnsupportedHistoryVersion(),
            captureKiB = limit("captureKiB"), days = limit("days"), maxMiB = limit("maxMiB"),
            maxEvents = limit("maxEvents"), captureDays = limit("captureDays"), maxCaptureMiB = limit("maxCaptureMiB"),
        )
    }

    class Start(val options: HistoryOptions, val through: Long)

    fun prepare(): Start {
        val document = readSettings()?.let(::Doc)
        val options = document?.options() ?: HistoryOptions()
        if (document == null || !document.has("key")) {
            // A killed session may leave temporary ciphertext. Missing settings
            // must never turn a database with saved rows into a temporary file.
            if (options.persistent || hasSavedRows()) throw UnsupportedHistoryVersion()
            discard()
            return Start(options, 0)
        }
        val encoded = document.opt("key") as? String ?: throw UnsupportedHistoryVersion()
        val bytes = Base64.getDecoder().decode(encoded)
        require(bytes.size == 32)
        key = SecretKeySpec(bytes, "AES")
        hasSavedKey = true
        saving = options.persistent
        // Reserve every ID already on disk, including unfinished captures.
        // Live writes can now start without racing a scan of older activity.
        val through = DatabaseUtils.longForQuery(database, """SELECT max(
            coalesce((SELECT max(n) FROM activity),0), coalesce(-(SELECT min(n) FROM activity),0),
            coalesce((SELECT max(n) FROM chunks),0))""", null)
        nextId.set(through)
        return Start(options, through)
    }

    private fun hasSavedRows(): Boolean {
        if (!file.exists()) return false
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY, preserveHistory).use { db ->
            db.rawQuery("SELECT 1 FROM activity WHERE n > 0 LIMIT 1", null).use { it.moveToFirst() }
        }
    }

    fun clearUnsupported() {
        saveOptions(HistoryOptions())
        discard()
    }

    // Count only after both first pages are visible. Ignore live arrivals
    // above the two cursors and holes left by earlier cleanup.
    fun remaining(usage: Long, events: Long): Long {
        val db = database
        fun count(table: String, cursor: Long) = if (cursor <= 0) 0L else
            DatabaseUtils.queryNumEntries(db, table, "n>0 AND n<=?", arrayOf(cursor.toString()))
        return count("activity", events) - count("usage_rows", events) + count("usage_rows", usage)
    }

    fun page(through: Long, usage: Boolean, limit: Int): List<HistoryEntry> {
        val source = if (usage) """usage_rows u CROSS JOIN activity a ON a.n=u.n
            WHERE u.n>0 AND u.n<=? ORDER BY u.n DESC"""
        else """activity a WHERE a.n>0 AND a.n<=? AND a.n NOT IN (SELECT n FROM usage_rows)
            ORDER BY a.n DESC"""
        return queryRows("$source LIMIT $limit", arrayOf(through.toString())).also { rows ->
            if (usage) check(rows.all { it.status == "total" })
        }
    }

    fun indexUsage(n: Long) {
        database.execSQL("INSERT OR IGNORE INTO usage_rows(n) VALUES(?)", arrayOf(n))
    }

    private fun queryRows(source: String, args: Array<String>?, compact: Boolean = false): List<HistoryEntry> = buildList {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val saved = if (compact) HistoryMetadata() else null
        val temporary = if (compact) HistoryMetadata() else null
        val db = database
        db.rawQuery("SELECT a.n,a.info,coalesce(length(a.body),0) FROM $source", args).use { rows ->
            while (rows.moveToNext()) {
                val n = rows.getLong(0)
                val info = rows.getBlob(1)
                var size = rows.getLong(2)
                val data = Doc(decryptCapture(rowKey(n), binding(n, false), info, cipher).decodeToString())
                // Only a flow with its own key can have extra capture pages.
                // Avoid seeking through the large chunks table for every event.
                if (data.has("chunkKey")) {
                    chunkKeys[n] = SecretKeySpec(Base64.getDecoder().decode(data.getString("chunkKey")), "AES")
                    size += DatabaseUtils.longForQuery(db, "SELECT coalesce(sum(length(data)),0) FROM chunks WHERE n=?",
                        arrayOf(abs(n).toString()))
                }
                val row = requireNotNull(data.historyEntry(n, info.size + size, size))
                val metadata = if (row.sessionOnly) temporary else saved
                add(metadata?.retain(row) ?: row)
            }
        }
    }

    // Rollback recovery also needs the current session’s temporary rows.
    fun readRows(options: HistoryOptions): HistoryState {
        val rows = queryRows("activity a ORDER BY abs(a.n)", null, compact = true)
        val (totals, events) = rows.partition { it.status == "total" }
        return HistoryState(options, events.sortedBy { it.time + it.duration }, totals,
            storageBytes = rows.sumOf { it.diskSize }, ready = true, completedCaptureBytes = rows.sumOf { it.captureSize })
    }

    // A prior process could stop before committing a flow’s metadata. Never
    // include IDs reserved by the current writer, even during a session change.
    fun removeAbandoned(through: Long) {
        if (through == 0L) return
        // Use short autocommits so that the live writer gets turns even when
        // the previous session left a large temporary capture behind.
        val db = database
        db.compileStatement("""DELETE FROM activity WHERE n IN
            (SELECT n FROM activity WHERE n<0 AND n>=? LIMIT 128)""").use { statement ->
            statement.bindLong(1, -through)
            while (statement.executeUpdateDelete() > 0) Unit
        }
        var owner = 0L
        var slot = -1L
        while (true) {
            var missing = false
            val bounds = db.rawQuery("""SELECT n,slot FROM chunks WHERE n<=? AND (n,slot)>(?,?)
                ORDER BY n,slot LIMIT 128""", arrayOf(through.toString(), owner.toString(), slot.toString())).use {
                if (!it.moveToFirst()) return
                // Most batches belong entirely to authenticated saved rows.
                // Only take a write lock if this batch could contain an orphan.
                do {
                    if (!chunkKeys.containsKey(it.getLong(0))) {
                        missing = true
                        break
                    }
                } while (it.moveToNext())
                it.moveToLast()
                it.getLong(0) to it.getLong(1)
            }
            if (missing) db.execSQL("""DELETE FROM chunks WHERE (n,slot)>(?,?) AND (n,slot)<=(?,?)
                AND n NOT IN (SELECT n FROM activity)""", arrayOf(owner, slot, bounds.first, bounds.second))
            owner = bounds.first
            slot = bounds.second
        }
    }

    inline fun transaction(block: () -> Unit) {
        val d = database
        d.beginTransaction()
        try {
            try {
                block()
                d.setTransactionSuccessful()
            } finally { d.endTransaction() }
            releaseCommittedPages()
        } finally { finishing.clear() }
    }

    private fun releaseCommittedPages() {
        for (id in finishing) pending.remove(id)?.let { activeBytes.addAndGet(-it.size) }
    }

    // Only between sessions. A killed process may have written chunks for
    // connections whose final metadata never arrived.
    fun removeUnfinished() {
        if (!hasSavedKey) return discard()
        try {
            transaction {
                database.execSQL("DELETE FROM chunks WHERE n IN (SELECT -n FROM activity WHERE n < 0)")
                database.execSQL("DELETE FROM activity WHERE n < 0")
                for (owner in pending.values) {
                    database.delete("chunks", "n=?", arrayOf(owner.n.toString()))
                }
            }
        } finally {
            // Even if the disk is full, discard all keys for temporary data.
            sessionKey = newCaptureKey()
            pending.values.forEach { chunkKeys.remove(it.n) }
            chunkKeys.keys.removeAll { it < 0 }
            pending.clear()
            activeBytes.set(0)
        }
    }

    fun temporaryCapture(id: String) = pending[id]?.temporary == true

    // A dedicated native writer calls this directly. It must never await the
    // history dispatcher, which can be waiting for the engine to finish a poll.
    fun appendChunk(id: String, part: String, index: Int, data: ByteArray) {
        val kind = capturePartNames.indexOf(part)
        require(id.isNotBlank() && kind >= 0 && index in 0 until Int.MAX_VALUE - 1)
        if (part == "pcap") require(data.size in 25..PACKET_CHUNK_BYTES)
        else require(data.size == STREAM_CHUNK_BYTES)
        // Stream under a per-flow key held in memory. Only the final encrypted
        // metadata can make it durable, without copying a potentially huge capture.
        val owner = pending.computeIfAbsent(id) {
            val n = nextId.incrementAndGet()
            chunkKeys[n] = newCaptureKey()
            Pending(n, !saving)
        }
        synchronized(owner) {
            if (!saving) owner.temporary = true
            require(index == owner.counts[kind])
            val slot = index.toLong() * capturePartNames.size + kind
            val body = encryptCapture(chunkKeys.getValue(owner.n), chunkBinding(owner.n, slot), data)
            database.execSQL("INSERT INTO chunks(n,slot,data) VALUES(?,?,?)", arrayOf(owner.n, slot, body))
            owner.counts[kind]++
            owner.size += body.size
            activeBytes.addAndGet(body.size.toLong())
        }
    }

    fun captureId(entry: HistoryEntry): Long = if (entry.diskId != 0L) entry.diskId else pending[entry.id]?.n ?: 0L

    fun chunk(n: Long, part: String, index: Int): ByteArray? {
        val kind = capturePartNames.indexOf(part)
        require(kind >= 0 && index >= 0)
        val flowKey = chunkKeys[n] ?: return null
        val slot = index.toLong() * capturePartNames.size + kind
        return database.rawQuery("SELECT data FROM chunks WHERE n=? AND slot=?",
            arrayOf(abs(n).toString(), slot.toString())).use { rows ->
            if (!rows.moveToFirst()) null else decryptCapture(flowKey, chunkBinding(abs(n), slot), rows.getBlob(0))
        }
    }

    fun save(row: HistoryEntry, temporary: Boolean = !saving): HistoryEntry {
        val owner = if (row.status == "total") null else pending[row.id]
        val id = owner?.n ?: abs(row.diskId).takeIf { it != 0L } ?: nextId.incrementAndGet()
        val n = if (temporary || owner?.temporary == true) -id else id
        val extra = owner?.size ?: 0L
        val metadata = row.metadata(forStorage = true)
        if (owner != null) {
            finishing.add(row.id)
            val flowKey = chunkKeys.getValue(id)
            if (n != id) {
                chunkKeys[n] = flowKey
                chunkKeys.remove(id)
            }
            metadata.put("chunkKey", Base64.getEncoder().encodeToString(flowKey.encoded))
        }
        val info = encryptCapture(rowKey(n), binding(n, false), metadata.toString().encodeToByteArray())
        val body = row.payload?.let { encryptCapture(rowKey(n), binding(n, true), it.storageBytes()) }
        database.execSQL("INSERT OR REPLACE INTO activity(n,info,body) VALUES(?,?,?)", arrayOf(n, info, body))
        if (row.status == "total" && n > 0 && row.diskId == 0L) indexUsage(n)
        val captureSize = extra + (body?.size ?: 0)
        return row.copy(diskId = n, diskSize = info.size + captureSize, captureSize = captureSize,
            payload = null, storedPayload = row.hasPayload && (body != null || extra > 0))
    }

    // Rewrite only the small encrypted metadata. Reading the body could require
    // many cursor windows and a chunked capture may be larger than available RAM.
    fun removeCapture(row: HistoryEntry): HistoryEntry {
        if (row.captureSize == 0L) return row
        val n = row.diskId
        val cleaned = row.withoutCapture()
        val info = encryptCapture(rowKey(n), binding(n, false), cleaned.metadata(forStorage = true).toString().encodeToByteArray())
        database.execSQL("UPDATE activity SET info=?, body=NULL WHERE n=?", arrayOf(info, n))
        if (chunkKeys.remove(n) != null) database.delete("chunks", "n=?", arrayOf(abs(n).toString()))
        return cleaned.copy(diskSize = info.size.toLong())
    }

    // The native writer can stage chunks for open flows during a clear. Only
    // a signed activity row identifies a capture we can safely remove.
    fun deleteCompleted(rows: Sequence<HistoryEntry>, all: Boolean) {
        val db = database
        transaction {
            if (all) {
                if (pending.isEmpty()) db.execSQL("DELETE FROM chunks")
                else db.execSQL("""DELETE FROM chunks WHERE EXISTS
                    (SELECT 1 FROM activity WHERE n = chunks.n OR n = -chunks.n)""")
                db.execSQL("DELETE FROM activity")
            } else {
                for (batch in rows.chunked(500)) deleteRows(batch)
            }
        }
        // Keep captures readable if the transaction rolls back.
        if (chunkKeys.isNotEmpty()) for (row in rows) chunkKeys.remove(row.diskId)
    }

    private fun deleteRows(batch: List<HistoryEntry>) {
        val where = "n IN (" + batch.joinToString(",") { "?" } + ")"
        if (chunkKeys.isNotEmpty()) {
            database.delete("chunks", where, Array(batch.size) { abs(batch[it].diskId).toString() })
        }
        database.delete("activity", where, Array(batch.size) { batch[it].diskId.toString() })
    }

    fun deleteBatch(batch: List<HistoryEntry>) {
        deleteRows(batch)
        if (chunkKeys.isNotEmpty()) for (row in batch) chunkKeys.remove(row.diskId)
    }

    fun delete(row: HistoryEntry) {
        if (chunkKeys.remove(row.diskId) != null) database.delete("chunks", "n=?", arrayOf(abs(row.diskId).toString()))
        database.delete("activity", "n=?", arrayOf(row.diskId.toString()))
    }

    fun loadPayload(row: HistoryEntry): CapturedBytes? {
        if (!row.hasPayload && !row.hasPackets) return null
        // A 512 KiB stream plus packet trace in both directions can exceed
        // Android's CursorWindow. Read the ciphertext in bounded pieces.
        var offset = 0
        var body = ByteArray(0)
        do {
            database.rawQuery("SELECT length(body),substr(body,?,524288) FROM activity WHERE n=?",
                arrayOf((offset + 1).toString(), row.diskId.toString())).use { rows ->
                if (!rows.moveToFirst() || rows.isNull(0)) return null
                val length = rows.getInt(0)
                require(length in 1..(MAX_INLINE_CAPTURE_KIB * 4096 + 128))
                val part = rows.getBlob(1)
                require(part.isNotEmpty())
                if (offset == 0) body = if (part.size == length) part else ByteArray(length)
                if (body !== part) part.copyInto(body, offset)
                offset += part.size
            }
        } while (offset < body.size)
        return CapturedBytes.fromStorage(decryptCapture(rowKey(row.diskId), binding(row.diskId, true), body))
    }

    private fun binding(n: Long, body: Boolean) = ByteBuffer.allocate(9).putLong(n).put(if (body) 1 else 0).array()

    // The investigation database uses this third binding for notes and membership.
    // Positive IDs address the matching event. Negative IDs hold case definitions.
    private fun annotationBinding(n: Long) = ByteBuffer.allocate(9).putLong(n).put(2).array()

    fun prepareAnnotations() {
        database.execSQL("CREATE TABLE IF NOT EXISTS annotations(n INTEGER PRIMARY KEY, data BLOB NOT NULL)")
    }

    fun readAnnotations(accept: (Long, Doc, Int) -> Unit) {
        database.rawQuery("SELECT n,data FROM annotations ORDER BY n DESC", null).use { rows ->
            while (rows.moveToNext()) {
                val n = rows.getLong(0)
                val data = rows.getBlob(1)
                accept(n, Doc(decryptCapture(key, annotationBinding(n), data).decodeToString()), data.size)
            }
        }
    }

    fun annotate(n: Long, note: Doc?): Int {
        if (note == null) {
            database.delete("annotations", "n=?", arrayOf(n.toString()))
            return 0
        }
        val bytes = encryptCapture(key, annotationBinding(n), note.toString().encodeToByteArray())
        database.execSQL("INSERT OR REPLACE INTO annotations(n,data) VALUES(?,?)", arrayOf(n, bytes))
        return bytes.size
    }

    fun annotationBytes() = DatabaseUtils.longForQuery(database,
        "SELECT coalesce(sum(length(data)),0) FROM annotations", null)

    private fun chunkBinding(n: Long, slot: Long) = ByteBuffer.allocate(16).putLong(n).putLong(slot).array()
}
