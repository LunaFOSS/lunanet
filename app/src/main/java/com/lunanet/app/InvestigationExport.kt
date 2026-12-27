package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import org.json.JSONArray
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Composable
internal fun InvestigationExport(bookmarks: List<Bookmark>, library: Investigations, selected: Investigation?) {
    val app = LocalContext.current.applicationContext as NetApplication
    val documents = LocalDocuments.current
    val rows = remember(bookmarks) { bookmarks.map { it.entry } }
    fun save(zip: Boolean) {
        val cases = selected?.let { listOf(it) } ?: library.library.value.cases
        app.captureFiles.result.value = ""
        documents.write(if (zip) "LunaNet-investigation.zip" else "LunaNet-bookmarks.json") { uri ->
            app.captureFiles.save(uri) { out ->
                if (zip) writeInvestigation(out, bookmarks, cases, library)
                else writeBookmarkIndex(out, bookmarks, cases)
                0
            }
        }
    }
    ExportOptions(rows, library, extra = {
        Line("Investigation (.zip)", "Notes, tags, events, packets and captured bytes",
            Icons.Outlined.FileDownload, { save(true) })
        Line("Bookmarks (.json)", "Events, notes and tags", Icons.Outlined.FileDownload, { save(false) })
    })
}

internal fun writeBookmarkIndex(out: OutputStream, marks: List<Bookmark>, cases: List<Investigation>) {
    val used = marks.flatMapTo(mutableSetOf()) { it.caseIds }
    val included = cases.filter { it.id in used }
    val ids = included.mapTo(mutableSetOf()) { it.id }
    val writer = out.bufferedWriter()
    writer.write("{\"investigations\":")
    writer.write(JSONArray(included.map { it.document() }).toString())
    writer.write(",\"bookmarks\":[")
    for ((index, mark) in marks.withIndex()) {
        if (index > 0) writer.write(",")
        val scoped = mark.copy(caseIds = mark.caseIds.intersect(ids))
        writer.write(scoped.annotation().put("number", index + 1).put("event", mark.entry.metadata()).toString())
    }
    writer.write("]}")
    writer.flush()
}

// Numeric folders match the index. Never use a private name or a network
// value as a path. A missing page fails the export instead of truncating it.
internal suspend fun writeInvestigation(out: OutputStream, marks: List<Bookmark>, cases: List<Investigation>,
    library: ActivityRecords) {
    ZipOutputStream(out).use { zip ->
        zip.setLevel(1)
        zip.putNextEntry(ZipEntry("bookmarks.json"))
        writeBookmarkIndex(zip, marks, cases)
        zip.closeEntry()
        for ((i, mark) in marks.withIndex()) {
            val row = mark.entry
            if (!row.hasPackets && !row.hasPayload) continue
            val data = requireNotNull(library.captureParts(row))
            for (part in listOf("sent", "received")) {
                if (data.count(part) == 0) continue
                zip.putNextEntry(ZipEntry("${i + 1}/$part.bin"))
                data.writeStream(part, zip)
                zip.closeEntry()
            }
            if (row.hasPackets) {
                zip.putNextEntry(ZipEntry("${i + 1}/packets.pcap"))
                check(mergePacketFile(zip, listOf(row)) { data } == 0)
                zip.closeEntry()
            }
        }
    }
}
