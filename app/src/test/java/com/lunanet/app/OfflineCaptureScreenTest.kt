package com.lunanet.app

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h820dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OfflineCaptureScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    class Provider : ContentProvider() {
        lateinit var file: File
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(file.name)) }
        override fun openFile(uri: Uri, mode: String) = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    }

    @Test fun inspectPickedFileAndKeepItWhenReplacementFailsWithoutLoggingTraffic() {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.awaitText("Tools")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val history = app.history.state.value
        val provider = Robolectric.setupContentProvider(Provider::class.java, "fixture.capture")
        fun choose(name: String, bytes: ByteArray) {
            provider.file = File(app.cacheDir, name).apply { writeBytes(bytes) }
            val activity = ui.activity
            val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            ui.runOnUiThread {
                assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
                    Intent().setData(Uri.parse("content://fixture.capture/file"))))
            }
        }
        fun close(title: String) {
            ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText(title))).performClick()
        }
        val request = "GET /news HTTP/1.1\r\nHost: news.example\r\n\r\n"
        val traffic = with(StreamFixture) {
            page(0, segment(100, flags = 2), segment(101, request), segment(8, "OK", incoming = true))
        }
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Capture files").performScrollTo().performClick()
        ui.awaitText("Open capture")
        ui.onNodeWithText("Open capture").performClick()
        choose("Morning.pcap", traffic)
        ui.awaitText("news.example")
        ui.preview("offline-browser", dialogWithText("Find a name, IP or port"))
        ui.onNodeWithText("news.example").performClick()
        ui.awaitText("Flow details")
        ui.preview("offline-details", dialogWithText("Flow details"))
        ui.onNodeWithText("Follow TCP stream").performScrollTo().performClick()
        ui.awaitText("OK")
        ui.onNodeWithText("OK").performClick()
        ui.awaitText("Packet 3")
        close("Packet 3")
        close("TCP stream")
        ui.onNodeWithText("HTTP requests").performScrollTo().performClick()
        ui.awaitText("GET /news")
        close("Flow details")
        ui.onNodeWithText("Morning.pcap").performClick()
        ui.onNodeWithText("Replace file").performScrollTo().performClick()
        choose("bad.pcap", byteArrayOf(3, 1))
        ui.awaitText("Dismiss")
        ui.onNodeWithText("news.example").assertIsDisplayed()
        ui.onNodeWithText("Dismiss").performClick()
        ui.onNodeWithText("Compare").performClick()
        choose("Evening.pcap", traffic)
        ui.awaitText("Compare captures")
        close("Compare captures")
        ui.awaitText("B  ·  Evening.pcap")
        ui.onNodeWithText("B  ·  Evening.pcap").performClick()
        ui.onNodeWithText("Evening.pcap").performClick()
        ui.onNodeWithText("Close file").performScrollTo().performClick()
        ui.awaitText("Morning.pcap")
        ui.onNodeWithText("Evening.pcap", substring = true).assertDoesNotExist()
        ui.onNode(hasContentDescription("Close")).performClick()
        ui.onNodeWithText("Capture files").performClick()
        ui.awaitText("Open capture")
        assertEquals(history.events, app.history.state.value.events)
        assertEquals(history.daily, app.history.state.value.daily)
    }
}
