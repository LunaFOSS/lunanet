package com.lunanet.app

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.InputStream
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal enum class DatabaseSource(
    val title: String, val summary: String, val downloadSize: String,
    val ip: NetworkDatabase? = null,
) {
    COUNTRY("Country", "Flags, maps and country rules", "4 MB", NetworkDatabase.COUNTRY),
    ASN("Network operator", "Network names, AS numbers and operator rules", "5 MB", NetworkDatabase.ASN),
    CITY("City and region", "Locations and coordinates", "60 MB", NetworkDatabase.CITY),
    GHOSTERY("Ghostery TrackerDB", "Services and company descriptions", "2 MB"),
    RADAR("DuckDuckGo Tracker Radar", "Cookie use and fingerprinting", "132 MB"),
    MAC("MAC vendors", "IEEE registrations for Wi-Fi access points and devices", "6 MB");

    val key get() = name.lowercase()
    val included get() = this == COUNTRY || this == ASN
    val maxMiB get() = if (this == GHOSTERY || this == MAC) 32 else 256
    val host get() = when {
        this == MAC -> "standards-oui.ieee.org"
        ip != null -> "download.db-ip.com"
        else -> "codeload.github.com"
    }
    fun file(directory: File) = ip?.file(directory) ?: File(directory, "$key.index")
    fun trackerIndex(directory: File) = TrackerIndex(file(directory), key)
}

internal data class DatabaseFile(
    val info: String, val installed: Boolean, val size: Long = 0, val regions: Set<String> = emptySet(),
)
internal data class DatabaseRoute(val id: String, val epoch: Long, val label: String)
internal data class DatabaseProgress(
    val source: DatabaseSource, val message: String, val bytes: Long = 0,
    val active: Boolean = true, val cancellable: Boolean = true, val failed: Boolean = false,
    val route: String? = null,
)

private fun fetchDatabase(route: DatabaseRoute, source: DatabaseSource, token: String, target: File, version: String): String {
    val args = doc("id" to route.id, "text" to source.key, "epoch" to route.epoch, "record" to token, "version" to version)
    val mode = ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY
    ParcelFileDescriptor.open(target, mode).use {
        val reply = Native.request("downloadDatabase", args, it.detachFd())
        if (reply.optBoolean("current")) throw AlreadyCurrent()
        return reply.text("version")
    }
}

private class AlreadyCurrent : Exception()

// One transfer per application. Leaving Tools does not abandon a large import
// or hold up configuration, connection shutdown or the history dispatcher.
internal class OfflineDatabases(
    private val app: NetApplication,
    private val fetch: (DatabaseRoute, DatabaseSource, String, File, String) -> String = ::fetchDatabase,
) {
    val progress = MutableStateFlow<DatabaseProgress?>(null)
    val revision = MutableStateFlow(0)
    private var running: Job? = null
    private var token: String? = null
    private val archive = File(app.cacheDir, "database-transfer.part")

    // Only at startup, before a transfer can claim these paths again.
    fun discardUnfinishedTransfers() {
        archive.delete()
        for (source in DatabaseSource.entries) {
            val target = source.file(app.noBackupFilesDir)
            File(target.parentFile, target.name + ".part").delete()
        }
    }

    private fun installedVersion(source: DatabaseSource, regions: Set<String>): String {
        if (source == DatabaseSource.MAC) return ""
        val ip = source.ip
        if (ip != null) {
            val current = app.ipDatabases.value.database(ip) ?: return ""
            if (current.provider != "DB-IP.com" || current.cityData != (ip == NetworkDatabase.CITY)) return ""
            return YearMonth.from(Instant.ofEpochSecond(current.epoch).atZone(ZoneOffset.UTC)).toString()
        }
        return try {
            val edition = source.trackerIndex(app.noBackupFilesDir).edition()
            // An unchanged publisher archive can still contain newly requested samples.
            if (source == DatabaseSource.RADAR && edition.sizes.keys != regions) "" else edition.version
        }
        catch (_: java.io.IOException) { "" }
        catch (_: IllegalArgumentException) { "" }
    }

    fun inspect(source: DatabaseSource): DatabaseFile {
        val file = source.file(app.noBackupFilesDir)
        val installed = file.isFile
        if (!source.included && !installed) return DatabaseFile("", false)
        return try {
            if (source.ip != null) {
                val db = requireNotNull(app.ipDatabases.value.database(source.ip))
                val date = Instant.ofEpochSecond(db.epoch).atZone(ZoneOffset.UTC).toLocalDate()
                val origin = if (installed) db.provider else "Included"
                DatabaseFile("$origin · $date", installed, db.read(null).size)
            } else if (source == DatabaseSource.MAC) {
                val count = MacVendorIndex(file).count()
                val date = Instant.ofEpochMilli(file.lastModified()).atZone(ZoneId.systemDefault()).toLocalDate()
                DatabaseFile("$count prefixes · $date", true, file.length())
            } else {
                val edition = source.trackerIndex(app.noBackupFilesDir).edition()
                val date = Instant.ofEpochMilli(file.lastModified()).atZone(ZoneId.systemDefault()).toLocalDate()
                val regions = if (source == DatabaseSource.RADAR) edition.sizes.keys else emptySet()
                val domains = if (edition.count == 1) "1 domain" else "${edition.count} domains"
                DatabaseFile("$domains · $date", true, file.length(), regions)
            }
        } catch (_: Exception) {
            DatabaseFile("Can’t read file", installed)
        }
    }

    fun download(source: DatabaseSource, route: DatabaseRoute, regions: Set<String>? = null) =
        start(source, route, null, regions?.toSet())

    fun importFile(source: DatabaseSource, regions: Set<String>? = null, open: () -> InputStream) =
        start(source, null, listOf(open), regions?.toSet())

    fun importVendorFiles(files: List<() -> InputStream>) =
        start(DatabaseSource.MAC, null, files, null)

    fun remove(source: DatabaseSource) = start(source, null, null, null)

    fun keepRadarRegions(regions: Set<String>) = start(DatabaseSource.RADAR, null, null, regions.toSet())

    @Synchronized
    private fun start(source: DatabaseSource, route: DatabaseRoute?, open: List<() -> InputStream>?, selection: Set<String>?) {
        if (running != null) return
        val local = route == null && open == null
        val removing = local && selection == null
        val action = when {
            removing -> "Removing…"
            local -> "Removing regions…"
            route != null -> "Downloading…"
            else -> "Importing…"
        }
        val id = newId()
        token = id
        progress.value = DatabaseProgress(source, action, cancellable = !removing, route = route?.label)
        var outcome = DatabaseProgress(source, "Canceled", active = false, cancellable = false)
        val task = app.worker.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val input = archive
            var failed = false
            val message = try {
                if (removing) {
                    check(source.file(app.noBackupFilesDir).delete())
                } else if (local) {
                    runInterruptible {
                        source.trackerIndex(app.noBackupFilesDir).retainRadar(requireNotNull(selection)) { committing(source) }
                    }
                } else {
                    val regions = if (source != DatabaseSource.RADAR) emptySet() else {
                        selection ?: inspect(source).regions.ifEmpty { setOf("US") }
                    }
                    if (source == DatabaseSource.RADAR) require(regions.isNotEmpty() && radarRegions.containsAll(regions))
                    input.delete()
                    val version = transfer(source, route, open, id, input, regions)
                    ensureActive()
                    progress.update { current -> current?.copy(message = "Checking file…", bytes = 0) }
                    runInterruptible { install(source, input, route != null, version, regions) }
                }
                if (source.ip != null) publishLocations(source)
                revision.update { it + 1 }
                when {
                    removing && source.included -> "Using included file"
                    removing -> "Removed"
                    local -> "Regions updated"
                    open != null -> "Imported"
                    else -> "Installed"
                }
            } catch (_: AlreadyCurrent) {
                "Already up to date"
            } catch (error: Exception) {
                if (!isActive) "Canceled" else {
                    failed = true
                    when {
                        removing -> "Couldn’t remove the file."
                        local -> "Couldn’t remove regions. The installed samples are unchanged."
                        error is MissingRadarSamples -> "Missing website samples · " +
                            error.codes.joinToString { countryName(it) }
                        error is InvalidSettings && error.message == "Connection unavailable" ->
                            "Connection changed or unavailable. Choose a route and retry."
                        error is InvalidSettings && error.message == "Download failed" ->
                            "Download failed. Check the connection and try again."
                        error is java.io.IOException && error.message?.contains("ENOSPC") == true ||
                            error is InvalidSettings && error.message == "Couldn’t save download" ->
                            "Couldn’t save the file. Check available storage."
                        open != null -> "Couldn’t import. Check the file type and available storage."
                        else -> "Couldn’t install this download. Try again later."
                    }
                }
            } finally {
                input.delete()
            }
            outcome = DatabaseProgress(source, message, active = false, cancellable = false, failed = failed)
        }
        running = task
        // A tap on Cancel can win the race with dispatch of the first instruction.
        task.invokeOnCompletion {
            synchronized(this@OfflineDatabases) {
                if (running === task) {
                    token = null
                    running = null
                    progress.value = outcome
                }
            }
        }
        task.start()
    }

    private suspend fun transfer(
        source: DatabaseSource, route: DatabaseRoute?, open: List<() -> InputStream>?, id: String, input: File, regions: Set<String>,
    ): String = coroutineScope {
        val monitor = launch {
            while (true) {
                delay(350)
                progress.update { it?.copy(bytes = input.length()) }
            }
        }
        try {
            ensureActive()
            if (route != null) {
                val version = installedVersion(source, regions)
                ensureActive()
                return@coroutineScope fetch(route, source, id, input, version)
            }
            runInterruptible {
                val files = requireNotNull(open)
                require(files.size in 1..4)
                input.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var remaining = source.maxMiB * 1024 * 1024
                    for (file in files) file().use { stream ->
                        val before = remaining
                        while (true) {
                            ensureActive()
                            val n = stream.read(buffer)
                            if (n < 0) break
                            remaining -= n
                            require(n > 0 && remaining >= 0)
                            output.write(buffer, 0, n)
                        }
                        require(remaining < before)
                        if (source == DatabaseSource.MAC) output.write('\n'.code)
                    }
                }
            }
            ""
        } finally {
            monitor.cancel()
        }
    }

    private fun install(source: DatabaseSource, input: File, download: Boolean, version: String, regions: Set<String>) {
        val directory = app.noBackupFilesDir
        val ip = source.ip
        if (ip != null) {
            val current = app.ipDatabases.value.database(ip)
            ip.install(directory, input.inputStream()) { next ->
                require(next.cityData == (ip == NetworkDatabase.CITY))
                if (download) {
                    require(next.provider == "DB-IP.com")
                    if (current != null && current.provider == next.provider && next.epoch <= current.epoch)
                        throw AlreadyCurrent()
                }
                committing(source)
            }
        } else if (source == DatabaseSource.MAC) {
            MacVendorIndex(source.file(directory)).install(input, download) { committing(source) }
        } else {
            val index = source.trackerIndex(directory)
            if (source == DatabaseSource.RADAR) {
                var completed = 0
                val samples = readRadar(input, regions) { code ->
                    completed++
                    progress.update { current ->
                        if (current?.cancellable != true) current
                        else current.copy(message = "Importing ${countryName(code)} · $completed of ${regions.size}")
                    }
                }
                index.installRadar(samples, version) { committing(source) }
            } else {
                index.install(readGhostery(input), version) { committing(source) }
            }
        }
    }

    @Synchronized
    private fun committing(source: DatabaseSource) {
        running?.ensureActive()
        progress.value = DatabaseProgress(source, "Installing…", cancellable = false, route = progress.value?.route)
    }

    private fun publishLocations(source: DatabaseSource) {
        val next = IpDatabases(app)
        next.database(NetworkDatabase.COUNTRY)
        next.database(NetworkDatabase.ASN)
        app.ipDatabases.value = next
        val operation = when (source) {
            DatabaseSource.COUNTRY -> "countryChanged"
            DatabaseSource.ASN -> "operatorChanged"
            else -> return
        }
        app.control.launch {
            try { Native.request(operation) }
            catch (_: InvalidSettings) { app.error.value = "Couldn’t recheck active connections. Reconnect Luna Net." }
        }
    }

    @Synchronized
    fun cancel() {
        val current = progress.value?.takeIf { it.cancellable } ?: return
        val id = token ?: return
        progress.value = current.copy(message = "Canceling…", cancellable = false)
        running?.cancel()
        if (current.route == null) return
        // A cancel can arrive just before native registration.
        app.worker.launch(Dispatchers.IO) {
            while (synchronized(this@OfflineDatabases) { token == id }) {
                Native.request("cancelDatabase", doc("record" to id))
                delay(200)
            }
        }
    }
}
