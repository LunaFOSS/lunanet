package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h780dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AboutTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun aboutOpensBundledLicensesAndBackDismissesSearchFirst() {
        fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.awaitText("Activity")
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("About").performScrollTo().performClick()
        val info = ui.activity.packageManager.getPackageInfo(ui.activity.packageName, 0)
        ui.onNode(hasAnyAncestor(isDialog()) and hasText("Luna Net ${info.versionName.orEmpty()}".trimEnd()))
            .assertIsDisplayed()
        ui.onNodeWithText("Build ${info.longVersionCode}").assertIsDisplayed()
        ui.onNodeWithText("GPL-3.0-only").assertIsDisplayed()
        ui.onNodeWithText("https://github.com/LunaFOSS/lunanet").assertIsDisplayed()
        ui.preview("about", dialogWithText("GPL-3.0-only"))

        ui.onNodeWithText("Open source licenses").performClick()
        ui.awaitText("third-party licenses and notices", substring = true)
        ui.onNodeWithText("Third-party notices").assertIsSelected()
        ui.preview("open-source-licenses", dialogWithText("App license"))
        ui.onNodeWithContentDescription("Find").performClick()
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement("TAILSCALE.COM@")
        ui.onNodeWithText("tailscale.com@", substring = true).assertIsDisplayed()
        field.performTextReplacement("Attribution-ShareAlike")
        ui.onNodeWithText("Attribution-ShareAlike 4.0 International").assertIsDisplayed()
        field.performTextReplacement("no-such-license")
        ui.onNodeWithText("No matches").assertIsDisplayed()
        back()
        ui.onNode(hasSetTextAction()).assertDoesNotExist()
        ui.onNodeWithText("third-party licenses and notices", substring = true).assertIsDisplayed()
        ui.onNodeWithText("App license").performClick()
        ui.awaitText("GNU GENERAL PUBLIC LICENSE", substring = true)
        ui.onNodeWithText("App license").assertIsSelected()
        back()
        ui.onNodeWithText("App license").assertDoesNotExist()
        ui.onNodeWithText("Open source licenses").assertIsDisplayed()
        back()
        ui.awaitDialogsClosed()
        ui.onNodeWithText("About").assertIsDisplayed()
    }
}
