package com.lunanet.app

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.*
import org.junit.Test

internal class NetNavigationTest {
    @Test fun rebuildingTheTaskRecoversTabOrderWithoutRestoringPrivateViews() {
        val saved = SavedStateHandle()
        val before = NetNavigation(saved)
        before.navigate(Screen.Activity)
        before.history.path.last().search("private.example")
        before.history.openEvent("sample")
        before.navigate(Screen.Rules)
        before.navigate(Screen.Tools)
        before.navigate(Screen.Activity)

        val restored = NetNavigation(saved)
        assertEquals(Screen.Activity, restored.tab)
        assertTrue(restored.history.path.last().details.isEmpty())
        assertTrue(restored.history.path.last().query.search.isEmpty())
        restored.back(Screen.Activity)
        val afterBack = NetNavigation(saved)
        assertEquals(Screen.Tools, afterBack.tab)
        afterBack.back(Screen.Tools)
        assertEquals(Screen.Rules, afterBack.tab)
        afterBack.back(Screen.Rules)
        assertEquals(Screen.Home, afterBack.tab)
        assertFalse(afterBack.canGoBack)
    }
}
