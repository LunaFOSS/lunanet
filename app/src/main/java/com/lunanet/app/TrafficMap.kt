package com.lunanet.app

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toIntSize
import androidx.compose.ui.unit.toSize
import androidx.core.graphics.createBitmap
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

private const val MAP_WIDTH = 32000f
private const val MAX_ZOOM = 12f

internal class MapCountry(val code: String, val label: Offset, val area: Float, private val rings: List<List<Offset>>) {
    val path = Path().apply {
        fillType = PathFillType.EvenOdd
        for (ring in rings) {
            moveTo(ring.last().x, ring.last().y)
            for (point in ring) lineTo(point.x, point.y)
            close()
        }
    }

    // Use the same even-odd rule as the drawing so enclaves remain selectable.
    operator fun contains(point: Offset): Boolean {
        var inside = false
        for (ring in rings) {
            var a = ring.last()
            for (b in ring) {
                if ((a.y > point.y) != (b.y > point.y) &&
                    point.x < a.x + (b.x - a.x) * (point.y - a.y) / (b.y - a.y)) inside = !inside
                a = b
            }
        }
        return inside
    }
}

// tools/traffic_map.py projects the label point and rings into the same 16:9 frame.
internal fun readWorld(source: InputStream): List<MapCountry> = DataInputStream(source.buffered()).use { input ->
    fun point() = Offset(input.readUnsignedShort().toFloat(), input.readUnsignedShort().toFloat())
    List(input.readUnsignedShort()) {
        val code = input.readUnsignedByte().toChar().toString() + input.readUnsignedByte().toChar()
        val label = point()
        val area = input.readFloat()
        val rings = List(input.readUnsignedShort()) { List(input.readUnsignedShort()) { point() } }
        MapCountry(code, label, area, rings)
    }
}

internal data class MapViewport(val zoom: Float = 1f, val origin: Offset = Offset.Zero) {
    fun scale(width: Float) = width * zoom / MAP_WIDTH

    fun transform(size: Size, factor: Float, focus: Offset = size.center, pan: Offset = Offset.Zero): MapViewport {
        val next = (zoom * factor).coerceIn(1f, MAX_ZOOM)
        val pivot = if (focus.isSpecified) focus else size.center
        val start = pivot + (origin - pivot) * (next / zoom) + pan
        return MapViewport(next, Offset(start.x.coerceIn(size.width * (1 - next), 0f),
            start.y.coerceIn(size.height * (1 - next), 0f)))
    }

    fun pick(countries: Collection<MapCountry>, position: Offset, width: Float, radius: Float): String? {
        val scale = scale(width)
        val point = (position - origin) / scale
        val nearest = countries.minByOrNull { (point - it.label).getDistanceSquared() } ?: return null
        val distance = (point - nearest.label).getDistance() * scale
        // Prioritize the visible dot over the polygon underneath it.
        if (distance <= radius) return nearest.code
        return countries.firstOrNull { point in it }?.code ?: nearest.code.takeIf { distance <= radius * 3 }
    }
}

internal data class MapStyle(val size: Size, val density: Float, val water: Color, val land: Color)

// Only geography goes into the cached image. Traffic and selection stay on a separate layer.
internal class MapBackground(val countries: List<MapCountry>, val style: MapStyle) {
    val world = render(MapViewport())

    fun render(view: MapViewport): ImageBitmap {
        // Limit the allocation to a single screen region, even at maximum zoom.
        val width = style.size.width.toInt().coerceAtMost(1600)
        val ratio = width / style.size.width
        val height = (style.size.height * ratio).toInt().coerceAtLeast(1)
        val bitmap = createBitmap(width, height)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(style.water.toArgb())
        canvas.translate(view.origin.x * ratio, view.origin.y * ratio)
        val scale = view.scale(width.toFloat())
        canvas.scale(scale, scale)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = this@MapBackground.style.land.toArgb() }
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = this@MapBackground.style.water.toArgb()
            this.style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeWidth = .55f * this@MapBackground.style.density * ratio / scale
        }
        for (country in countries) {
            val path = country.path.asAndroidPath()
            canvas.drawPath(path, fill)
            canvas.drawPath(path, border)
        }
        bitmap.prepareToDraw()
        return bitmap.asImageBitmap()
    }
}

internal class TrafficMapState {
    var bounds by mutableStateOf(Size.Zero)
    val viewport = mutableStateOf(MapViewport())
    var background by mutableStateOf<MapBackground?>(null)
}

@Composable
internal fun TrafficMap(
    values: Map<String, Long>, selected: String?, state: TrafficMapState = remember { TrafficMapState() },
    select: (String?) -> Unit,
) {
    val assets = LocalContext.current.assets
    val colors = MaterialTheme.colorScheme
    val land = lerp(colors.surface, colors.onSurface, .2f)
    val low = lerp(land, colors.primary, .42f)
    val bounds = state.bounds
    var view by state.viewport
    val style = MapStyle(bounds, LocalDensity.current.density, colors.surfaceContainerLowest, land)
    val background = state.background
    var unavailable by remember(state) { mutableStateOf(false) }
    LaunchedEffect(state, style) {
        if (style.size.isEmpty() || background?.style == style) return@LaunchedEffect
        try {
            val countries = background?.countries ?: withContext(Dispatchers.IO) { readWorld(assets.open("world.bin")) }
            state.background = withContext(Dispatchers.Default) { MapBackground(countries, style) }
        } catch (_: IOException) { unavailable = true }
    }
    // During a gesture transform the full world texture. Rasterize the visible area once it settles.
    var detail by remember(background) { mutableStateOf<Pair<MapViewport, ImageBitmap>?>(null) }
    LaunchedEffect(state, background) {
        if (background == null) return@LaunchedEffect
        snapshotFlow { view }.collectLatest { viewport ->
            if (viewport.zoom == 1f) detail = null
            else {
                delay(100)
                detail = viewport to withContext(Dispatchers.Default) { background.render(viewport) }
            }
        }
    }
    val shades by rememberUpdatedState(remember(background, values, low, colors.primary) {
        val active = background?.countries.orEmpty().filter { it.code in values }
        val peak = (active.maxOfOrNull { values.getValue(it.code) } ?: 0L).coerceAtLeast(1L)
        active.associateWith {
            lerp(low, colors.primary, sqrt(values.getValue(it.code).toFloat() / peak))
        }
    })
    val canZoomIn by remember(state) { derivedStateOf { view.zoom < MAX_ZOOM } }
    val canZoomOut by remember(state) { derivedStateOf { view.zoom > 1f } }
    val gestures = rememberTransformableState { focus, zoom, pan, _ ->
        view = view.transform(bounds, zoom, focus, pan)
    }
    val tap by rememberUpdatedState { point: Offset, radius: Float ->
        val code = view.pick(shades.keys, point, bounds.width, radius)
        select(code.takeUnless { it == selected })
    }
    Column {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(MaterialTheme.shapes.medium)
            .onSizeChanged {
                val size = it.toSize()
                if (state.bounds.width > 0 && size.width > 0 && size != state.bounds) {
                    view = MapViewport(view.zoom, view.origin * (size.width / state.bounds.width))
                }
                state.bounds = size
            }, contentAlignment = Alignment.Center) {
            if (unavailable) Caption("Map unavailable")
            if (background != null) Canvas(Modifier.matchParentSize()
                .semantics {
                    contentDescription = "Traffic map"
                    stateDescription = selected?.let(::countryName) ?: "All countries"
                    role = Role.Image
                }
                .transformable(gestures, canPan = { view.zoom > 1f })
                .pointerInput(Unit) { detectTapGestures { tap(it, 4.dp.toPx()) } }
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)) {
                val zoomed = detail?.takeIf { it.first == view }
                if (zoomed != null) drawImage(zoomed.second, dstSize = size.toIntSize())
                else withTransform({
                    translate(view.origin.x, view.origin.y)
                    scale(view.zoom, view.zoom, Offset.Zero)
                }) { drawImage(background.world, dstSize = size.toIntSize()) }
                val scale = view.scale(size.width)
                val unit = 1.dp.toPx() / scale
                val border = Stroke(.55f * unit, join = StrokeJoin.Round)
                withTransform({
                    translate(view.origin.x, view.origin.y)
                    scale(scale, scale, Offset.Zero)
                }) {
                    for ((country, color) in shades) {
                        drawPath(country.path, color)
                        drawPath(country.path, colors.surfaceContainerLowest, style = border)
                    }
                    for ((country, color) in shades) {
                        if (country.area < 36 * unit * unit) {
                            drawCircle(colors.surfaceContainerLowest, 3.5f * unit, country.label)
                            drawCircle(color, 2.75f * unit, country.label)
                        }
                    }
                    shades.keys.find { it.code == selected }?.let {
                        drawPath(it.path, colors.onSurface, style = Stroke(1.5f * unit, join = StrokeJoin.Round))
                        drawCircle(colors.onSurface, 5 * unit, it.label)
                        drawCircle(colors.surface, 3 * unit, it.label)
                    }
                }
            }
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("Less", style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.size(38.dp, 7.dp).background(Brush.horizontalGradient(listOf(low, colors.primary)), CircleShape))
                Text("More", style = MaterialTheme.typography.labelSmall)
            }
            Row {
                CompactAction("Zoom out", Icons.Outlined.Remove, enabled = canZoomOut) {
                    view = view.transform(bounds, .5f)
                }
                CompactAction("Reset map", Icons.Outlined.Public, enabled = canZoomOut) {
                    view = MapViewport()
                }
                CompactAction("Zoom in", Icons.Outlined.Add, enabled = background != null && canZoomIn) {
                    view = view.transform(bounds, 2f)
                }
            }
        }
    }
}
