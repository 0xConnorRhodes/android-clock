package com.bnyro.clock.presentation.screens.stopwatch

import android.content.res.Configuration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.compose.runtime.withFrameMillis
import com.bnyro.clock.R
import com.bnyro.clock.domain.model.StopwatchEntity
import com.bnyro.clock.domain.model.StopwatchStates
import com.bnyro.clock.domain.model.TimeObject
import com.bnyro.clock.domain.model.WatchState
import com.bnyro.clock.navigation.TopBarScaffold
import com.bnyro.clock.presentation.screens.stopwatch.model.StopwatchModel
import com.bnyro.clock.util.TimeHelper
import com.bnyro.clock.util.extensions.KeepScreenOn
import com.bnyro.clock.util.extensions.addZero
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The progress ring of the ring-mode stopwatch; tapping anywhere on it toggles the watch. */
const val StopwatchRingTapTag = "stopwatch_ring_tap"

/** Interior glow layer behind the digits, lit briefly on each circle tap toggle. */
const val StopwatchRingGlowTag = "stopwatch_ring_glow"

/**
 * Stopwatch screen. Hybrid layout: the classic big-ring UI (with laps) stays for the legacy
 * unnamed singleton when it is the only stopwatch; as soon as several stopwatches run (or a
 * named one exists), a card list takes over so every stopwatch and its name stays visible.
 */
@Composable
fun StopwatchScreen(
    onClickSettings: () -> Unit,
    stopwatchModel: StopwatchModel,
    focusStopwatchId: String? = null,
    focusNonce: Long = 0L
) {
    val context = LocalContext.current
    val rows by stopwatchModel.rows.collectAsState()
    // wall-clock ticker: rows carry wall-clock instants, so elapsed time is computed per frame
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            withFrameMillis { }
            now = System.currentTimeMillis()
        }
    }
    StopwatchScreenContent(
        rows = rows,
        now = now,
        onClickSettings = onClickSettings,
        focusStopwatchId = focusStopwatchId,
        focusNonce = focusNonce,
        onStartDefault = { stopwatchModel.start(context, null, StopwatchEntity.ID) },
        onPauseResumeDefault = { stopwatchModel.pauseResume(context, StopwatchEntity.ID) },
        onLapDefault = { stopwatchModel.lap(context, StopwatchEntity.ID) },
        onStopDefault = { stopwatchModel.stop(context, StopwatchEntity.ID) },
        onStartNamed = { label -> stopwatchModel.start(context, label) },
        onLap = { stopwatchModel.lap(context, it) },
        onPauseResume = { stopwatchModel.pauseResume(context, it) },
        onStop = { stopwatchModel.stop(context, it) },
        onReorder = { ordered -> stopwatchModel.reorder(ordered) }
    )
}

/** Ring UI iff no stopwatch exists, or only the unnamed legacy singleton does. */
fun ringMode(rows: List<StopwatchEntity>): Boolean =
    rows.all { it.id == StopwatchEntity.ID && it.label == null }

fun watchState(row: StopwatchEntity): WatchState = when (row.state) {
    StopwatchStates.RUNNING -> WatchState.RUNNING
    StopwatchStates.PAUSED -> WatchState.PAUSED
    else -> WatchState.IDLE
}

@Composable
fun StopwatchScreenContent(
    rows: List<StopwatchEntity>,
    now: Long,
    onClickSettings: () -> Unit,
    onStartDefault: () -> Unit,
    onPauseResumeDefault: () -> Unit,
    onLapDefault: () -> Unit,
    onStopDefault: () -> Unit,
    onStartNamed: (String?) -> Unit,
    onLap: (String) -> Unit,
    onPauseResume: (String) -> Unit,
    onStop: (String) -> Unit,
    onReorder: (List<String>) -> Unit = {},
    focusStopwatchId: String? = null,
    focusNonce: Long = 0L
) {
    if (ringMode(rows)) {
        // ring UI shows the single legacy stopwatch full-screen - landing on the tab is the
        // whole routing job here, there is no list to scroll
        RingStopwatchUi(
            row = rows.firstOrNull { it.id == StopwatchEntity.ID },
            now = now,
            onClickSettings = onClickSettings,
            onStart = onStartDefault,
            onPauseResume = onPauseResumeDefault,
            onLap = onLapDefault,
            onStop = onStopDefault,
            onStartNamed = onStartNamed
        )
    } else {
        StopwatchListUi(
            rows = rows,
            now = now,
            onClickSettings = onClickSettings,
            onStartNamed = onStartNamed,
            onLap = onLap,
            onPauseResume = onPauseResume,
            onStop = onStop,
            onReorder = onReorder,
            focusStopwatchId = focusStopwatchId,
            focusNonce = focusNonce
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RingStopwatchUi(
    row: StopwatchEntity?,
    now: Long,
    onClickSettings: () -> Unit,
    onStart: () -> Unit,
    onPauseResume: () -> Unit,
    onLap: () -> Unit,
    onStop: () -> Unit,
    onStartNamed: (String?) -> Unit
) {
    val orientation = LocalConfiguration.current.orientation
    val scope = rememberCoroutineScope()
    val timeStampsState = rememberLazyListState()
    val position = row?.elapsed(now) ?: 0L
    val state = row?.let(::watchState) ?: WatchState.IDLE
    val laps = row?.let { StopwatchEntity.lapsFromString(it.laps) } ?: emptyList()
    val stamps = remember(laps) {
        laps.mapIndexed { index, total ->
            val overall = TimeHelper.millisToTime(total)
            val previous = laps.getOrNull(index - 1)?.let(TimeHelper::millisToTime)
            Pair(overall, if (previous == null) overall else overall - previous)
        }
    }
    var showNewDialog by remember { mutableStateOf(false) }
    TopBarScaffold(title = stringResource(R.string.stopwatch), onClickSettings) { pv ->
        if (orientation == Configuration.ORIENTATION_PORTRAIT) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(pv),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                TimeDisplay(
                    modifier = Modifier
                        .padding(16.dp)
                        .weight(2f),
                    innerModifier = Modifier
                        .heightIn(0.dp, 320.dp)
                        .fillMaxWidth(),
                    currentPosition = position,
                    onToggle = {
                        if (state == WatchState.RUNNING) onPauseResume() else onStart()
                    }
                )
                AnimatedVisibility(stamps.isNotEmpty()) {
                    LapTable(
                        modifier = Modifier
                            .heightIn(0.dp, 300.dp)
                            .fillMaxWidth(0.8f)
                            .padding(bottom = 30.dp),
                        stamps = stamps,
                        timeStampsState = timeStampsState
                    )
                }
                Row(
                    modifier = Modifier.padding(bottom = 16.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StopwatchController(
                        state = state,
                        position = position,
                        onStart = onStart,
                        onPauseResume = onPauseResume,
                        onLap = {
                            onLap()
                            if (stamps.isNotEmpty()) {
                                scope.launch { timeStampsState.scrollToItem(stamps.size - 1) }
                            }
                        },
                        onStop = onStop
                    )
                    Spacer(modifier = Modifier.width(20.dp))
                    FloatingActionButton(
                        containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp),
                        onClick = { showNewDialog = true }
                    ) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = stringResource(R.string.new_stopwatch)
                        )
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(pv),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    TimeDisplay(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        innerModifier = Modifier
                            .fillMaxSize(),
                        currentPosition = position,
                        showProgress = false
                    )
                    Row(
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StopwatchController(
                            state = state,
                            position = position,
                            onStart = onStart,
                            onPauseResume = onPauseResume,
                            onLap = {
                                onLap()
                                if (stamps.isNotEmpty()) {
                                    scope.launch { timeStampsState.scrollToItem(stamps.size - 1) }
                                }
                            },
                            onStop = onStop
                        )
                        Spacer(modifier = Modifier.width(20.dp))
                        FloatingActionButton(
                            containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp),
                            onClick = { showNewDialog = true }
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = stringResource(R.string.new_stopwatch)
                            )
                        }
                    }
                }
                AnimatedVisibility(stamps.isNotEmpty()) {
                    LapTable(
                        modifier = Modifier
                            .width(320.dp)
                            .fillMaxHeight()
                            .padding(8.dp),
                        stamps = stamps,
                        timeStampsState = timeStampsState
                    )
                }
            }
        }
    }
    if (state == WatchState.RUNNING) {
        KeepScreenOn()
    }
    if (showNewDialog) {
        NewStopwatchDialog(
            onDismiss = { showNewDialog = false },
            onStart = { label ->
                showNewDialog = false
                onStartNamed(label)
            }
        )
    }
}

@Composable
private fun StopwatchController(
    state: WatchState,
    position: Long,
    onStart: () -> Unit,
    onPauseResume: () -> Unit,
    onLap: () -> Unit,
    onStop: () -> Unit
) {
    Row(
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        AnimatedVisibility(state == WatchState.RUNNING) {
            Row {
                FloatingActionButton(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    onClick = onLap
                ) {
                    Icon(Icons.Default.Timer, contentDescription = stringResource(R.string.lap))
                }
                Spacer(modifier = Modifier.width(20.dp))
            }
        }
        LargeFloatingActionButton(
            shape = CircleShape,
            onClick = {
                if (state == WatchState.RUNNING) onPauseResume() else onStart()
            }
        ) {
            Icon(
                imageVector = if (state == WatchState.RUNNING) {
                    Icons.Default.Pause
                } else {
                    Icons.Default.PlayArrow
                },
                contentDescription = stringResource(
                    if (state == WatchState.RUNNING) R.string.pause else R.string.resume
                )
            )
        }
        AnimatedVisibility(position != 0L) {
            Row {
                Spacer(modifier = Modifier.width(20.dp))
                if (state != WatchState.PAUSED) {
                    FloatingActionButton(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        onClick = onStop
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = stringResource(R.string.stop))
                    }
                } else {
                    FloatingActionButton(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        onClick = onStop
                    ) {
                        Icon(Icons.Default.Delete, null)
                    }
                }
            }
        }
    }
}

@Composable
private fun StopwatchListUi(
    rows: List<StopwatchEntity>,
    now: Long,
    onClickSettings: () -> Unit,
    onStartNamed: (String?) -> Unit,
    onLap: (String) -> Unit,
    onPauseResume: (String) -> Unit,
    onStop: (String) -> Unit,
    onReorder: (List<String>) -> Unit,
    focusStopwatchId: String? = null,
    focusNonce: Long = 0L
) {
    var showNewDialog by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val haptics = LocalHapticFeedback.current
    var localRows by remember { mutableStateOf(rows) }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var dragIndex by remember { mutableStateOf(-1) }

    // notification-tap routing: scroll the routed stopwatch into view and flash a highlight
    var highlightedStopwatchId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(focusStopwatchId, focusNonce, rows) {
        val id = focusStopwatchId ?: return@LaunchedEffect
        val index = rows.indexOfFirst { it.id == id }
        if (index >= 0) {
            listState.animateScrollToItem(index)
            highlightedStopwatchId = id
            delay(3500)
            if (highlightedStopwatchId == id) highlightedStopwatchId = null
        }
    }

    LaunchedEffect(rows) {
        if (draggingId != null) return@LaunchedEffect
        val byId = rows.associateBy { it.id }
        val merged = localRows.mapNotNull { byId[it.id] }
        localRows = if (merged.size == rows.size && merged.isNotEmpty()) {
            merged
        } else {
            rows
        }
        if (localRows.isEmpty()) localRows = rows
    }
    TopBarScaffold(title = stringResource(R.string.stopwatch), onClickSettings) { pv ->
        Box(modifier = Modifier.fillMaxSize().padding(pv)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 14.dp, top = 14.dp, end = 14.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                itemsIndexed(localRows, key = { _, row -> row.id }) { _, row ->
                    val dragging = draggingId == row.id
                    StopwatchCard(
                        row = row,
                        now = now,
                        onLap = { onLap(row.id) },
                        onPauseResume = { onPauseResume(row.id) },
                        onStop = { onStop(row.id) },
                        highlighted = row.id == highlightedStopwatchId,
                        modifier = Modifier
                            .animateItem()
                            .zIndex(if (dragging) 1f else 0f)
                            .graphicsLayer {
                                translationY = if (dragging) dragOffset else 0f
                                shadowElevation = if (dragging) 16f else 0f
                            }
                            .pointerInput(row.id) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        draggingId = row.id
                                        dragOffset = 0f
                                        dragIndex = localRows.indexOfFirst { it.id == row.id }
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragOffset += amount.y
                                        val height = listState.layoutInfo.visibleItemsInfo
                                            .firstOrNull { it.key == row.id }
                                            ?.size
                                            ?.toFloat()
                                            ?: return@detectDragGesturesAfterLongPress
                                        val step = height + 14.dp.toPx()
                                        while (dragOffset > step / 2 && dragIndex + 1 < localRows.size) {
                                            val from = dragIndex
                                            val to = dragIndex + 1
                                            val mut = localRows.toMutableList()
                                            val item = mut.removeAt(from)
                                            mut.add(to, item)
                                            localRows = mut
                                            dragIndex = to
                                            dragOffset -= step
                                        }
                                        while (dragOffset < -step / 2 && dragIndex > 0) {
                                            val from = dragIndex
                                            val to = dragIndex - 1
                                            val mut = localRows.toMutableList()
                                            val item = mut.removeAt(from)
                                            mut.add(to, item)
                                            localRows = mut
                                            dragIndex = to
                                            dragOffset += step
                                        }
                                    },
                                    onDragEnd = {
                                        onReorder(localRows.map { it.id })
                                        draggingId = null
                                        dragOffset = 0f
                                        dragIndex = -1
                                    },
                                    onDragCancel = {
                                        onReorder(localRows.map { it.id })
                                        draggingId = null
                                        dragOffset = 0f
                                        dragIndex = -1
                                    }
                                )
                            }
                    )
                }
            }
            ExtendedFloatingActionButton(
                onClick = { showNewDialog = true },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(22.dp),
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.new_stopwatch)) }
            )
        }
    }
    if (rows.any { watchState(it) == WatchState.RUNNING }) {
        KeepScreenOn()
    }
    if (showNewDialog) {
        NewStopwatchDialog(
            onDismiss = { showNewDialog = false },
            onStart = { label ->
                showNewDialog = false
                onStartNamed(label)
            }
        )
    }
}

@Composable
private fun StopwatchCard(
    row: StopwatchEntity,
    now: Long,
    onLap: () -> Unit,
    onPauseResume: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false
) {
    val state = watchState(row)
    val elapsed = row.elapsed(now)
    val name = row.label ?: stringResource(R.string.stopwatch)
    // notification-tap focus flash: primary border fading in/out around the card
    val focusBorder by animateDpAsState(if (highlighted) 2.dp else 0.dp, label = "focusBorder")
    Card(
        modifier = modifier
            .fillMaxWidth()
            .border(focusBorder, MaterialTheme.colorScheme.primary, CardDefaults.shape)
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.DragHandle,
                    contentDescription = stringResource(R.string.reorder_stopwatch, name),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = row.label ?: stringResource(R.string.stopwatch),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (row.label != null) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.width(8.dp))
                if (state == WatchState.PAUSED) {
                    Text(
                        text = stringResource(R.string.paused),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                ElapsedTimeText(elapsed = elapsed)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (state != WatchState.IDLE) {
                    FloatingActionButton(
                        modifier = Modifier.size(44.dp),
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        onClick = onLap
                    ) {
                        Icon(
                            Icons.Default.Timer,
                            contentDescription = stringResource(R.string.lap) + " " + name
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                }
                FloatingActionButton(
                    modifier = Modifier.size(56.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    onClick = onPauseResume
                ) {
                    val iconDesc = if (state == WatchState.RUNNING) {
                        stringResource(R.string.pause)
                    } else {
                        stringResource(R.string.resume)
                    }
                    Icon(
                        imageVector = if (state == WatchState.RUNNING) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = "$iconDesc $name"
                    )
                }
                Spacer(modifier = Modifier.width(14.dp))
                FloatingActionButton(
                    modifier = Modifier.size(44.dp),
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    onClick = onStop
                ) {
                    Icon(
                        Icons.Default.Stop,
                        contentDescription = stringResource(R.string.stop) + " " + name
                    )
                }
            }
        }
    }
}

@Composable
private fun ElapsedTimeText(elapsed: Long) {
    Row(verticalAlignment = Alignment.Bottom) {
        val hours = elapsed.div(1000 * 60 * 60)
        val minutes = elapsed.div(1000 * 60).mod(60)
        val seconds = elapsed.div(1000).mod(60)
        val hundreds = elapsed.div(10).mod(100)

        if (hours > 0) {
            Text(
                text = hours.toString(),
                style = MaterialTheme.typography.displayMedium
            )
            Text(text = ":", style = MaterialTheme.typography.displayMedium)
        }
        Text(
            text = if (hours > 0) minutes.addZero() else minutes.toString(),
            style = MaterialTheme.typography.displayMedium
        )
        Text(text = ":", style = MaterialTheme.typography.displayMedium)
        Text(
            text = seconds.addZero(),
            style = MaterialTheme.typography.displayMedium
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = hundreds.addZero(),
            style = MaterialTheme.typography.headlineSmall
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewStopwatchDialog(onDismiss: () -> Unit, onStart: (String?) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.new_stopwatch)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.stopwatch_name_hint)) },
                singleLine = true
            )
        },
        confirmButton = {
            TextButton(onClick = { onStart(name.takeIf { it.isNotBlank() }) }) {
                Text(stringResource(R.string.start))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
private fun LapTable(
    modifier: Modifier = Modifier,
    stamps: List<Pair<TimeObject, TimeObject>>,
    timeStampsState: LazyListState
) {
    LazyColumn(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp))
            .padding(16.dp),
        state = timeStampsState
    ) {
        item {
            Column {
                Row {
                    Text(
                        text = stringResource(R.string.lap),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = stringResource(R.string.lap_time),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = stringResource(R.string.overall_time),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center
                    )
                }
                HorizontalDivider()
            }
        }
        itemsIndexed(stamps) { index, time ->
            Row(
                modifier = Modifier
                    .padding(vertical = 6.dp)
            ) {
                Text(
                    text = String.format("%02d", index + 1),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = time.second.toFullString(),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = time.first.toFullString(),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun TimeDisplay(
    modifier: Modifier = Modifier,
    innerModifier: Modifier,
    currentPosition: Long,
    showProgress: Boolean = true,
    onToggle: (() -> Unit)? = null
) {
    // Interior glow (the agent mockup option D, refined 2026-11-14): each circle
    // tap toggle restarts a soft white radial fill inside the ring - fades in
    // fast (130ms), out slower (320ms), ~28% peak alpha at its brightest
    // point - whose center follows the tap offset instead of the circle
    // center. Drawn before the digits so it paints behind them, and clipped
    // to the circle so it never spills past the ring. The tween runs in
    // composition scope, so Compose scales it with the system animator
    // duration scale (0 = instant, effectively off).
    val glowTrigger = remember { mutableIntStateOf(0) }
    val glowAlpha = remember { Animatable(0f) }
    val glowCenter = remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(glowTrigger.intValue) {
        if (glowTrigger.intValue == 0) return@LaunchedEffect
        glowAlpha.snapTo(0f) // a tap mid-glow restarts cleanly, never stacks
        glowAlpha.animateTo(1f, tween(durationMillis = 130))
        glowAlpha.animateTo(0f, tween(durationMillis = 320))
    }
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        if (showProgress) {
            // First child: paints under the digits and the ring. Same size
            // modifier chain as the ring, so layout is unchanged - and because
            // both boxes resolve to the same size centered in the same parent,
            // the tap offset maps 1:1 into this box's coordinates. Radial
            // falloff is measured from the tap point (brightest there, half
            // strength half a ring radius away, gone by one ring radius);
            // clip keeps every pixel inside the circle.
            Box(
                modifier = Modifier
                    .heightIn(0.dp, 320.dp)
                    .aspectRatio(1f, true)
                    .clip(CircleShape)
                    .graphicsLayer { alpha = glowAlpha.value }
                    .background(
                        Brush.radialGradient(
                            0f to Color.White.copy(alpha = 0.28f),
                            0.5f to Color.White.copy(alpha = 0.14f),
                            0.85f to Color.Transparent,
                            center = glowCenter.value
                        )
                    )
                    .then(
                        if (onToggle != null) Modifier.testTag(StopwatchRingGlowTag) else Modifier
                    )
            )
        }
        Box(
            modifier = innerModifier,
            contentAlignment = Alignment.Center
        ) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    verticalAlignment = Alignment.Bottom
                ) {
                    val hours = currentPosition.div(1000 * 60 * 60)
                    val minutes = currentPosition.div(1000 * 60).mod(60)
                    val seconds =
                        currentPosition.div(1000).mod(60)
                    val hundreds =
                        currentPosition.div(10).mod(100)

                    if (hours > 0) {
                        Text(
                            text = hours.toString(),
                            style = MaterialTheme.typography.displayLarge
                        )
                        Text(text = ":", style = MaterialTheme.typography.displayLarge)
                    }
                    Text(
                        text = if (hours > 0) minutes.addZero() else minutes.toString(),
                        style = MaterialTheme.typography.displayLarge
                    )
                    Text(text = ":", style = MaterialTheme.typography.displayLarge)
                    Text(
                        text = seconds.addZero(),
                        style = MaterialTheme.typography.displayLarge
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = hundreds.addZero(),
                        style = MaterialTheme.typography.headlineMedium
                    )
                }
            }
        }
        if (showProgress) {
            // The whole circle (ring + interior) is an additional play/pause tap target,
            // mirroring the big button below it. rememberUpdatedState keeps the Unit-keyed
            // gesture detector calling the latest callback across per-frame recompositions.
            val currentOnToggle by rememberUpdatedState(onToggle)
            CircularProgressIndicator(
                progress = { (currentPosition % 60000) / 60000f },
                modifier = Modifier
                    .heightIn(0.dp, 320.dp)
                    .aspectRatio(1f, true)
                    .then(
                        if (onToggle != null) {
                            Modifier
                                .testTag(StopwatchRingTapTag)
                                .pointerInput(Unit) {
                                    detectTapGestures { offset ->
                                        glowCenter.value = offset // bloom from the tap point
                                        glowTrigger.intValue++ // light the interior glow
                                        currentOnToggle?.invoke()
                                    }
                                }
                        } else {
                            Modifier
                        }
                    ),
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                strokeWidth = 12.dp,
                strokeCap = StrokeCap.Round
            )
        }
    }
}
