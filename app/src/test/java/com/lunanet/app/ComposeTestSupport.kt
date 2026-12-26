package com.lunanet.app

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import java.io.File

internal fun ComposeTestRule.awaitText(text: String, substring: Boolean = false) {
    waitUntil("Text to appear: $text", 10_000) {
        onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
    }
}

internal fun ComposeTestRule.awaitDialogsClosed() {
    waitUntil("All dialogs to close", 10_000) { onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
}

internal fun dialogWithText(text: String) = isDialog() and hasAnyDescendant(hasText(text))

internal fun ComposeTestRule.preview(name: String, target: SemanticsMatcher = isRoot()) {
    val directory = System.getProperty("lunanet.previews") ?: return
    val image = onNode(target).captureToImage().asAndroidBitmap()
    val file = File(directory, "$name.png")
    file.parentFile?.mkdirs()
    file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
}
