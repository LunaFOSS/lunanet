package com.lunanet.app

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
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

    private var db: SQLiteDatabase? = null
    private val nextId = AtomicLong()
    private class Pending(val n: Long, @Volatile var temporary: Boolean) {
        val counts = IntArray(capturePartNames.size)
        @Volatile var size = 0L
    }
    private val pending = ConcurrentHashMap<String, Pending>()
    private val activeBytes = AtomicLong()
    val pendingBytes get() = activeBytes.get()
    // Negative activity IDs belong to this session. Chunks use the absolute ID,
    // reserved before we know if a connection will span a pause.
    private var key = newKey()
    private var sessionKey = newKey()
    private var hasSavedKey = false
    @Volatile private var saving = false
    private val chunkKeys = ConcurrentHashMap<Long, SecretKeySpec>()
    private fun rowKey(n: Long) = if (n < 0) sessionKey else key
    private fun newKey() = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
    @get:Synchronized private val database: SQLiteDatabase
        get() = db ?: SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.CREATE_IF_NECESSARY, preserveHistory).also { opened ->
            try {
                opened.execSQL("PRAGMA auto_vacuum=FULL")
                opened.execSQL("CREATE TABLE IF NOT EXISTS activity (n INTEGER PRIMARY KEY, info BLOB NOT NULL, body BLOB)")
                opened.execSQL("CREATE TABLE IF NOT EXISTS chunks (n INTEGER, slot INTEGER, data BLOB NOT NULL, PRIMARY KEY(n,slot)) WITHOUT ROWID")
                db = opened
            } catch (e: Exception) {
                opened.close()
                throw e
            }
        }

    @Synchronized fun close() { db?.close(); db = null }

    private fun discard() {
        close()
        key = newKey()
        sessionKey = newKey()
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

    fun open(): HistoryState {
        val document = readSettings()?.let(::Doc)
        val options = document?.options() ?: HistoryOptions()
        if (document == null || !document.has("key")) {
            // A killed session may leave temporary ciphertext. Missing settings
            // must never turn a database with saved rows into a temporary file.
            if (options.persistent || hasSavedRows()) throw UnsupportedHistoryVersion()
            discard()
            return HistoryState(options, ready = true)
        }
        val encoded = document.opt("key") as? String ?: throw UnsupportedHistoryVersion()
        val bytes = Base64.getDecoder().decode(encoded)
        require(bytes.size == 32)
        key = SecretKeySpec(bytes, "AES")
        hasSavedKey = true
        saving = options.persistent
        removeUnfinished()
        return readRows(options)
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

    fun readRows(options: HistoryOptions): HistoryState {
        val events = mutableListOf<HistoryEntry>()
        val totals = mutableListOf<HistoryEntry>()
        var bytes = 0L
        var captureBytes = 0L
        database.rawQuery("""SELECT n,info,coalesce(length(body),0)+coalesce(extra,0)
            FROM activity LEFT JOIN (SELECT n AS owner,sum(length(data)) AS extra FROM chunks GROUP BY n)
            ON owner=abs(n) ORDER BY abs(n)""", null).use { rows ->
            while (rows.moveToNext()) {
                val n = rows.getLong(0)
                val info = rows.getBlob(1)
                val captureSize = rows.getLong(2)
                val size = info.size + captureSize
                val data = Doc(decrypt(rowKey(n), binding(n, false), info).decodeToString())
                if (data.has("chunkKey")) {
                    chunkKeys[n] = SecretKeySpec(Base64.getDecoder().decode(data.getString("chunkKey")), "AES")
                }
                val row = requireNotNull(data.historyEntry()).copy(diskId = n, diskSize = size, captureSize = captureSize)
                if (row.status == "total") totals.add(row) else events.add(row)
                nextId.accumulateAndGet(abs(n), ::maxOf)
                bytes += size
                captureBytes += captureSize
            }
        }
        // A long capture reserves its row number before it closes. Restore the
        // cleanup order by completion time, independent of that reservation.
        events.sortBy { it.time + it.duration }
        return HistoryState(options, events, totals, storageBytes = bytes, ready = true, completedCaptureBytes = captureBytes)
    }

    fun transaction(block: () -> Unit) {
        val d = database
        d.beginTransaction()
        try {
            block()
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }

    // Only between sessions. A killed process may have written chunks for
    // connections whose final metadata never arrived.
    fun removeUnfinished() {
        if (!hasSavedKey) return discard()
        try {
            transaction {
                database.execSQL("DELETE FROM activity WHERE n < 0")
                database.execSQL("DELETE FROM chunks WHERE n NOT IN (SELECT n FROM activity)")
            }
        } finally {
            // Even if the disk is full, discard all keys for temporary data.
            sessionKey = newKey()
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
            chunkKeys[n] = newKey()
            Pending(n, !saving)
        }
        synchronized(owner) {
            if (!saving) owner.temporary = true
            require(index == owner.counts[kind])
            val slot = index.toLong() * capturePartNames.size + kind
            val body = encrypt(chunkKeys.getValue(owner.n), chunkBinding(owner.n, slot), data)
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
            if (!rows.moveToFirst()) null else decrypt(flowKey, chunkBinding(abs(n), slot), rows.getBlob(0))
        }
    }

    fun save(row: HistoryEntry, temporary: Boolean = !saving): HistoryEntry {
        val owner = if (row.status == "total") null else pending.remove(row.id)
        val id = owner?.n ?: abs(row.diskId).takeIf { it != 0L } ?: nextId.incrementAndGet()
        val n = if (temporary || owner?.temporary == true) -id else id
        val extra = owner?.size ?: 0L
        activeBytes.addAndGet(-extra)
        val metadata = row.metadata()
        if (owner != null) {
            val flowKey = chunkKeys.getValue(id)
            if (n != id) {
                chunkKeys[n] = flowKey
                chunkKeys.remove(id)
            }
            metadata.put("chunkKey", Base64.getEncoder().encodeToString(flowKey.encoded))
        }
        val info = encrypt(rowKey(n), binding(n, false), metadata.toString().encodeToByteArray())
        val body = row.payload?.let { encrypt(rowKey(n), binding(n, true), it.storageBytes()) }
        database.execSQL("INSERT OR REPLACE INTO activity(n,info,body) VALUES(?,?,?)", arrayOf(n, info, body))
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
        val info = encrypt(rowKey(n), binding(n, false), cleaned.metadata().toString().encodeToByteArray())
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
        return CapturedBytes.fromStorage(decrypt(rowKey(row.diskId), binding(row.diskId, true), body))
    }

    private fun binding(n: Long, body: Boolean) = ByteBuffer.allocate(9).putLong(n).put(if (body) 1 else 0).array()

    private fun chunkBinding(n: Long, slot: Long) = ByteBuffer.allocate(16).putLong(n).putLong(slot).array()

    private fun encrypt(key: SecretKeySpec, binding: ByteArray, bytes: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, key)
        updateAAD(binding)
        iv + doFinal(bytes)
    }

    private fun decrypt(key: SecretKeySpec, binding: ByteArray, bytes: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        updateAAD(binding)
        doFinal(bytes, 12, bytes.size - 12)
    }
}
