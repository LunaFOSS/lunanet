package com.lunanet.app

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.util.concurrent.Executor
import java.util.function.Consumer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp", shadows = [TileSetupTest.TilePrompt::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TileSetupTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication

    @Implements(StatusBarManager::class, minSdk = 33)
    class TilePrompt {
        companion object {
            var reply: ((Int) -> Unit)? = null
        }

        @Implementation
        fun requestAddTileService(tile: ComponentName, label: CharSequence, icon: Icon, executor: Executor,
            result: Consumer<Int>) {
            assertEquals(NetTileService::class.java.name, tile.className)
            assertEquals("Luna Net", label)
            assertEquals(Icon.TYPE_RESOURCE, icon.type)
            reply = { code -> executor.execute { result.accept(code) } }
        }
    }

    private fun open() {
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL", "theme" to "DARK", "uiScale" to "1.2")) {
                Panel { QuickSettingsTile(app.tileSetup) }
            }
        }
        ui.awaitText("Quick Settings tile")
        ui.onNodeWithText("Quick Settings tile").assertHasNoClickAction()
    }

    private fun savedState() = runBlocking {
        withTimeout(5_000) { TileSetup(app).state.first { it != TileSetup.State.LOADING } }
    }

    @Test fun onlyTheButtonRequestsAdditionAndAndroidRemovalRestoresIt() {
        open()
        ui.awaitText("Add")
        ui.preview("tile-add")
        val add = ui.onNodeWithText("Add")
        val service = Robolectric.buildService(NetTileService::class.java).create().get()
        for (result in listOf(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED,
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED)) {
            add.assertIsEnabled().performClick()
            add.assertIsNotEnabled()
            ui.runOnIdle { requireNotNull(TilePrompt.reply)(result) }
            add.assertDoesNotExist()
            ui.onNodeWithText("Quick Settings tile").assertDoesNotExist()
            assertEquals(TileSetup.State.ADDED, savedState())
            ui.runOnIdle { service.onTileRemoved() }
            add.assertIsEnabled()
            assertEquals(TileSetup.State.AVAILABLE, savedState())
        }
    }

    @Test fun dismissedPromptLeavesManualInstructionsAndTracksAnExternalAdd() {
        open()
        ui.awaitText("Add")
        ui.onNodeWithText("Add").performClick()
        ui.runOnIdle { requireNotNull(TilePrompt.reply)(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED) }
        ui.awaitText("Edit Quick Settings and add Luna Net.")
        ui.onNodeWithText("Add").assertIsEnabled()
        val service = Robolectric.buildService(NetTileService::class.java).create().get()
        ui.runOnIdle { service.onTileAdded() }
        ui.onNodeWithText("Quick Settings tile").assertDoesNotExist()
        ui.onNodeWithText("Add").assertDoesNotExist()
    }

    @Test @Config(sdk = [29])
    fun olderAndroidShowsOnlyManualInstructionsUntilAdded() {
        open()
        ui.onNodeWithText("Edit Quick Settings and add Luna Net.").assertIsDisplayed()
        ui.onNodeWithText("Add").assertDoesNotExist()
        val service = Robolectric.buildService(NetTileService::class.java).create().get()
        ui.runOnIdle { service.onTileAdded() }
        ui.onNodeWithText("Quick Settings tile").assertDoesNotExist()
        ui.runOnIdle { service.onTileRemoved() }
        ui.onNodeWithText("Edit Quick Settings and add Luna Net.").assertIsDisplayed()
    }
}
