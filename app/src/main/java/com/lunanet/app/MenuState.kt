package com.lunanet.app

import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import kotlin.reflect.KProperty

// A tap changes the destination before Compose can install its BackHandler.
// Cover that interval in both the window receiving the tap and the activity.
internal class MenuState<T>(
    private val closed: T,
    selection: MutableState<T>,
    private val dispatchers: List<OnBackPressedDispatcher>,
) : OnBackPressedCallback(true) {
    private var current by selection
    var opening by mutableStateOf(false)
        private set

    operator fun getValue(owner: Any?, property: KProperty<*>) = current

    operator fun setValue(owner: Any?, property: KProperty<*>, next: T) {
        if (current == closed && next != closed && !opening) {
            opening = true
            dispatchers.forEach { it.addCallback(this) }
        }
        current = next
    }

    override fun handleOnBackPressed() { current = closed }

    fun settled() {
        remove()
        opening = false
    }
}

@Composable
internal fun <T> rememberMenuState(closed: T, key: Any? = Unit, initial: T = closed) =
    rememberMenuCallbacks(closed, retain(closed, key) { mutableStateOf(initial) })

// Evidence belongs to one loaded snapshot. Drop it and its rows when the
// view closes so the next load can't open a menu on stale data.
@Composable
internal fun <T> rememberTransientMenuState(closed: T, key: Any?) =
    rememberMenuCallbacks(closed, remember(closed, key) { mutableStateOf(closed) })

@Composable
private fun <T> rememberMenuCallbacks(closed: T, selection: MutableState<T>): MenuState<T> {
    val window = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val activity = (LocalActivity.current as? ComponentActivity)?.onBackPressedDispatcher
    // A lock removes the windows. Only the choice can outlive them, never
    // the activity or either window's Back dispatcher.
    val menu = remember(window, activity, selection) {
        MenuState(closed, selection, listOfNotNull(window, activity).distinct())
    }
    DisposableEffect(menu) { onDispose { menu.remove() } }
    if (menu.opening) SideEffect { menu.settled() }
    return menu
}

// Dialog windows handle system Back via onDismissRequest. If Back reaches the
// activity instead, dismiss the topmost window before any underlying screen.
@Composable
internal fun DialogBack(close: () -> Unit) {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides activity) {
        BackHandler(onBack = close)
    }
}
