package com.lunanet.app

import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.*
import kotlin.reflect.KProperty

// A tap changes the destination before Compose can install its BackHandler.
// Cover that interval in both the window receiving the tap and the activity.
internal class MenuState<T>(
    private val closed: T,
    initial: T,
    private val dispatchers: List<OnBackPressedDispatcher>,
) : OnBackPressedCallback(true) {
    private var current by mutableStateOf(initial)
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
internal fun <T> rememberMenuState(closed: T, key: Any? = Unit, initial: T = closed): MenuState<T> {
    val window = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val activity = (LocalActivity.current as? ComponentActivity)?.onBackPressedDispatcher
    val menu = remember(window, activity, closed, key) {
        MenuState(closed, initial, listOfNotNull(window, activity).distinct())
    }
    DisposableEffect(menu) { onDispose { menu.remove() } }
    if (menu.opening) SideEffect { menu.settled() }
    return menu
}
