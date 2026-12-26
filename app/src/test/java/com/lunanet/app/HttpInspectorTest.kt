package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.util.Base64
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HttpInspectorTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun searchThroughBodiesAcrossTheSelectedConnections() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        fun sample(id: String, value: String): HistoryEntry {
            val request = "POST /$id HTTP/1.1\r\nHost: sample.example\r\nContent-Length: ${value.length}\r\n\r\n$value"
            val data = Base64.getEncoder().encodeToString(request.encodeToByteArray())
            return HistoryEntry(id, System.currentTimeMillis(), app = app.packageName,
                protocol = "tcp", applicationProtocol = "HTTP", status = "closed", ip = "192.0.2.44",
                domain = "sample.example", visibility = "http", destPort = 80, up = request.length.toLong(),
                payload = CapturedBytes.read(doc("sentPreview" to data)))
        }
        app.history.testState.value = HistoryState(
            events = listOf(sample("notes", "Shopping list"), sample("sync", "Sync complete")), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("sample.example")
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.awaitText("Browse HTTP")
        ui.onNodeWithText("Browse HTTP").performClick()
        ui.awaitText("POST sample.example/notes")
        ui.onNodeWithText("POST sample.example/sync").assertExists()
        val search = ui.onNodeWithText("Search requests and replies")
        search.performTextInput("sync complete")
        search.performImeAction()
        ui.awaitText("POST sample.example/sync")
        ui.onNodeWithText("POST sample.example/notes").assertDoesNotExist()
        ui.onNodeWithContentDescription("Clear search").performClick()
        ui.awaitText("POST sample.example/notes")
        ui.onNodeWithText("POST sample.example/sync").assertExists()
        search.performTextInput("shopping")
        ui.onNodeWithContentDescription("Search requests").performClick()
        ui.awaitText("POST sample.example/notes")
        ui.onNodeWithText("POST sample.example/sync").assertDoesNotExist()
        ui.preview("http-search", dialogWithText("HTTP requests"))
        ui.onNodeWithText("POST sample.example/notes").performClick()
        ui.awaitText("Shopping list")

        val state = app.history.testState
        state.value = state.value.copy(events = state.value.events.map {
            if (it.id == "notes") it.copy(payload = null, captureRemoved = true) else it
        })
        ui.awaitText("No matching requests")
        ui.onNodeWithText("Shopping list").assertDoesNotExist()
        ui.onNodeWithContentDescription("Clear search").performClick()
        ui.awaitText("POST sample.example/sync")
        ui.onNodeWithText("POST sample.example/notes").assertDoesNotExist()
    }

    @Test fun searchByReplyAndOpenTheCorrespondingRequestAndResponse() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val sent = "GET /notes HTTP/1.1\r\nHost: notes.example\r\n\r\n" +
            "POST /notes HTTP/1.1\r\nHost: notes.example\r\nContent-Length: 12\r\n\r\nPick up milk"
        val received = "HTTP/1.1 204 No Content\r\n\r\nHTTP/1.1 201 Created\r\nContent-Length: 5\r\n\r\nSaved"
        val entry = HistoryEntry("sample", System.currentTimeMillis(), app = app.packageName,
            protocol = "tcp", applicationProtocol = "HTTP", status = "closed", ip = "192.0.2.44",
            domain = "notes.example", visibility = "http", destPort = 80, up = sent.length.toLong(), down = received.length.toLong(),
            payload = CapturedBytes.read(doc("sentPreview" to Base64.getEncoder().encodeToString(sent.encodeToByteArray()),
                "receivedPreview" to Base64.getEncoder().encodeToString(received.encodeToByteArray()))))
        app.history.testState.value = HistoryState(events = listOf(entry), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("notes.example")
        ui.onNodeWithText("notes.example").performClick()
        ui.onNodeWithText("HTTP requests").performScrollTo().performClick()
        ui.awaitText("2 requests")
        ui.onNodeWithText("GET /notes").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("POST /notes").performScrollTo().assertIsDisplayed()
        ui.preview("http-requests", dialogWithText("HTTP requests"))
        ui.onNodeWithText("Search requests and replies").performScrollTo().performTextInput("201")
        ui.awaitText("1 of 2 requests")
        ui.onNodeWithText("GET /notes").assertDoesNotExist()
        ui.onNodeWithText("POST /notes").performScrollTo().performClick()
        ui.awaitText("Pick up milk")
        ui.awaitText("Saved")
        ui.onNodeWithText("HTTP request 2").assertIsDisplayed()
        ui.onNodeWithText("HTTP/1.1 201 Created").assertIsDisplayed()
        ui.preview("http-exchange", dialogWithText("HTTP request 2"))
    }
}
