package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.LocalRetainedValuesStoreProvider
import androidx.compose.runtime.retain.ManagedRetainedValuesStore
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.retain.retainManagedRetainedValuesStore
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun landscapeWindow() = with(LocalWindowInfo.current.containerSize) { width > height }

@Composable
internal fun pageWidth() = if (landscapeWindow()) Dp.Infinity else 640.dp

private val LocalWidePage = compositionLocalOf { false }

@Composable
internal fun widePage() = LocalWidePage.current

@Composable
internal fun canSplitPage(width: Dp): Boolean {
    val pane = 318.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
    return landscapeWindow() && width >= 18.dp * 2 + 16.dp + pane * 2
}

// Only move the blocks on rotation. Keeping the same composition slots preserves
// open menus and selections without saving any sensitive state to a Bundle.
@Composable
internal fun PageColumns(
    first: @Composable ColumnScope.() -> Unit,
    second: @Composable ColumnScope.() -> Unit,
    belowFirst: @Composable ColumnScope.() -> Unit = {},
) {
    val wide = widePage()
    val spacing = Arrangement.spacedBy(10.dp)
    Layout(content = {
        Column(verticalArrangement = spacing, content = first)
        Column(verticalArrangement = spacing, content = second)
        Column(verticalArrangement = spacing, content = belowFirst)
    }) { blocks, constraints ->
        val gap = 10.dp.roundToPx()
        val width = constraints.maxWidth
        val pane = if (wide) (width - 16.dp.roundToPx()) / 2 else width
        val limits = constraints.copy(minWidth = pane, maxWidth = pane)
        val (left, right, extra) = blocks.map { it.measure(limits) }
        val secondY = if (wide || left.height == 0) 0 else left.height + gap
        val end = maxOf(left.height, secondY + right.height)
        val extraY = (if (wide) left.height else end) + gap
        layout(width, if (extra.height == 0) end else maxOf(end, extraY + extra.height)) {
            left.placeRelative(0, 0)
            right.placeRelative(if (wide) width - pane else 0, secondY)
            extra.placeRelative(0, extraY)
        }
    }
}

@Composable
internal fun Page(content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    val restoredOffset = remember { scroll.value }
    // The first layout can clamp a restored position while a summary or capture
    // is loading. Retry once when it fits, unless the user has started scrolling.
    if (restoredOffset > 0) LaunchedEffect(scroll) {
        withTimeoutOrNull(1500) {
            snapshotFlow { scroll.isScrollInProgress || scroll.maxValue in restoredOffset until Int.MAX_VALUE }
                .first { it }
            if (!scroll.isScrollInProgress && scroll.value != restoredOffset) scroll.scrollTo(restoredOffset)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val wide = canSplitPage(maxWidth)
        CompositionLocalProvider(LocalWidePage provides wide) {
            Column(Modifier.widthIn(max = pageWidth()).fillMaxWidth().scrollbar(scroll).verticalScroll(scroll)
                .padding(horizontal = 18.dp).padding(top = 6.dp, bottom = 36.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        }
    }
}

// A page replaced by another destination can keep its controls in memory.
// Each visit owns its registry. It is never registered with Android's saved state.
internal class SheetVisit {
    var registry = SaveableStateRegistry(null) { true }
        private set

    fun leave() {
        registry = SaveableStateRegistry(registry.performSave()) { true }
    }
}

// The parent owns the store while this content is absent, e.g. during
// authentication. Include scroll positions without registering them with Android.
@Composable
internal fun ManagedRetainedValuesStore.Visit(content: @Composable () -> Unit) {
    LocalRetainedValuesStoreProvider(this) {
        val visit = retain { SheetVisit() }
        CompositionLocalProvider(LocalSaveableStateRegistry provides visit.registry) {
            content()
            DisposableEffect(visit) { onDispose { visit.leave() } }
        }
    }
}

@Composable
internal fun Sheet(title: String, close: () -> Unit, visit: SheetVisit? = null, back: () -> Unit = close,
    titleAction: @Composable (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    SheetFrame(title, close, visit, back, titleAction) { Page(content) }
}

@Composable
internal fun SheetFrame(title: String, close: () -> Unit, visit: SheetVisit? = null, back: () -> Unit = close,
    titleAction: @Composable (() -> Unit)? = null, maxWidth: Dp = pageWidth(), content: @Composable ColumnScope.() -> Unit) {
    SheetWindow(back) { SheetPage(title, close, visit, titleAction, maxWidth, content) }
}

// Keep one Android window for pages that replace each other within a visit.
// A nested sheet still gets its own window and Back handler.
@Composable
internal fun SheetWindow(back: () -> Unit, content: @Composable () -> Unit) {
    DialogBack(back)
    val window = retainManagedRetainedValuesStore()
    Dialog(onDismissRequest = back, properties = DialogProperties(
        securePolicy = LocalScreenshotPolicy.current, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        window.Visit {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, content = content)
        }
    }
}

@Composable
internal fun SheetPage(title: String, close: () -> Unit, visit: SheetVisit? = null,
    titleAction: @Composable (() -> Unit)? = null, maxWidth: Dp = pageWidth(), content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = maxWidth).fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            titleAction?.invoke()
            CompactAction("Close", Icons.Outlined.Close, onClick = close)
        }
        CompositionLocalProvider(
            LocalInDisclosure provides false, LocalGroupedRow provides false,
            LocalSaveableStateRegistry provides (visit?.registry ?: LocalSaveableStateRegistry.current),
        ) {
            Column(Modifier.widthIn(max = maxWidth).fillMaxSize(), content = content)
            // Dispose before the individual controls unregister their state.
            if (visit != null) DisposableEffect(visit) { onDispose { visit.leave() } }
        }
    }
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    val inset = if (LocalInDisclosure.current) 10.dp else 16.dp
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(horizontal = inset, vertical = 6.dp), content = content)
    }
}

private val LocalGroupedRow = compositionLocalOf { false }
private val LocalInDisclosure = compositionLocalOf { false }

// Adjacent sections share a surface. Keep the dividers even when several are open.
@Composable
internal fun DisclosureGroup(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).background(MaterialTheme.colorScheme.outlineVariant),
        verticalArrangement = Arrangement.spacedBy(1.dp)) {
        CompositionLocalProvider(LocalGroupedRow provides true, content = content)
    }
}

@Composable
internal fun Disclosure(title: String, summary: String = "", initiallyOpen: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(initiallyOpen) }
    val grouped = LocalGroupedRow.current
    val nested = LocalInDisclosure.current
    val colors = MaterialTheme.colorScheme
    val shape = if (grouped) RectangleShape else MaterialTheme.shapes.medium
    val outline = if (expanded && !grouped) Modifier.border(1.dp, colors.outline, shape) else Modifier
    val inset = if (nested) 8.dp else 14.dp
    Column(Modifier.fillMaxWidth().clip(shape).then(outline)) {
        val headerColor = when {
            expanded -> colors.primaryContainer
            grouped -> colors.surfaceContainerLow
            else -> Color.Transparent
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(headerColor).semantics {
            heading()
            stateDescription = if (expanded) "Expanded" else "Collapsed"
        }.clickable(role = Role.Button) { expanded = !expanded }
            .padding(horizontal = if (grouped || expanded) inset else 0.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall,
                    color = if (expanded) colors.onPrimaryContainer else colors.onSurface)
                if (!expanded && summary.isNotBlank()) Caption(summary)
            }
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null,
                tint = if (expanded) colors.onPrimaryContainer else colors.primary)
        }
        if (expanded) {
            CompositionLocalProvider(LocalGroupedRow provides false, LocalInDisclosure provides true) {
                Column(Modifier.fillMaxWidth().background(colors.surfaceContainerLowest)
                    .padding(horizontal = inset, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
            }
        }
    }
}
