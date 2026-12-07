package com.sysadmindoc.alarmclock.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.ui.theme.SurfaceCard
import com.sysadmindoc.alarmclock.ui.theme.SurfaceMedium
import com.sysadmindoc.alarmclock.ui.theme.TextPrimary
import com.sysadmindoc.alarmclock.ui.theme.TextSecondary
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Pure value contract for time normalization and 12h/24h conversion.
 */
data class TimePickerValue(val hour: Int, val minute: Int) {
    init {
        require(hour in 0..23) { "Hour must be in 0..23" }
        require(minute in 0..59) { "Minute must be in 0..59" }
    }

    fun displayHour(is24Hour: Boolean): Int = when {
        is24Hour -> hour
        hour % 12 == 0 -> 12
        else -> hour % 12
    }

    val isPm: Boolean get() = hour >= 12

    companion object {
        fun from12Hour(displayHour: Int, minute: Int, isPm: Boolean): TimePickerValue {
            val h = displayHour.coerceIn(1, 12)
            val m = minute.coerceIn(0, 59)
            val hour24 = (h % 12) + if (isPm) 12 else 0
            return TimePickerValue(hour24, m)
        }
    }
}

/**
 * Pure cyclic index math for bidirectional wrap-around wheel columns.
 */
internal object CyclicWheelMath {
    const val CYCLES = 10_000

    fun totalCount(size: Int): Int {
        require(size > 0) { "Wheel item list must not be empty" }
        return size * CYCLES
    }

    fun middleBase(size: Int): Int {
        require(size > 0) { "Wheel item list must not be empty" }
        return (CYCLES / 2) * size
    }

    fun wrapIndex(rawIndex: Int, size: Int): Int {
        require(size > 0) { "Wheel item list must not be empty" }
        return Math.floorMod(rawIndex, size)
    }

    fun initialCenterIndex(itemIndex: Int, size: Int): Int {
        return middleBase(size) + wrapIndex(itemIndex, size)
    }

    fun nearestVirtualCenterIndex(
        currentCenterVirtualIndex: Int,
        targetItemIndex: Int,
        size: Int
    ): Int {
        val currentMod = wrapIndex(currentCenterVirtualIndex, size)
        val targetMod = wrapIndex(targetItemIndex, size)
        var delta = targetMod - currentMod
        if (delta > size / 2) delta -= size
        if (delta < -size / 2) delta += size
        val candidate = currentCenterVirtualIndex + delta
        val total = totalCount(size)
        return if (candidate in size until (total - size)) {
            candidate
        } else {
            initialCenterIndex(targetMod, size)
        }
    }
}

/**
 * Reusable cyclic wheel/drum time picker for 12h/24h absolute time selection.
 *
 * Displays 3 rows per column (1 above, 1 selected center, 1 below) with independent
 * bidirectional wrap-around scrolling for hours and minutes.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WheelTimePicker(
    initialHour: Int,
    initialMinute: Int,
    is24Hour: Boolean,
    modifier: Modifier = Modifier,
    onTimeChange: (hour: Int, minute: Int) -> Unit
) {
    val normalizedIncoming = TimePickerValue(
        hour = initialHour.coerceIn(0, 23),
        minute = initialMinute.coerceIn(0, 59)
    )

    val hoursList = remember(is24Hour) {
        if (is24Hour) (0..23).toList() else (1..12).toList()
    }
    val minutesList = remember { (0..59).toList() }

    var currentValue by remember { mutableStateOf(normalizedIncoming) }
    val pendingEmittedValues = remember { ArrayDeque<TimePickerValue>() }
    val currentOnTimeChange by rememberUpdatedState(onTimeChange)

    LaunchedEffect(normalizedIncoming) {
        val echoedIndex = pendingEmittedValues.indexOfFirst { it == normalizedIncoming }
        if (echoedIndex >= 0) {
            repeat(echoedIndex + 1) { pendingEmittedValues.removeFirst() }
        } else if (normalizedIncoming != currentValue) {
            currentValue = normalizedIncoming
        }
    }

    val emitTime: (TimePickerValue) -> Unit = { newValue ->
        if (newValue != currentValue) {
            currentValue = newValue
            if (pendingEmittedValues.size >= 16) {
                pendingEmittedValues.removeFirst()
            }
            pendingEmittedValues.addLast(newValue)
            currentOnTimeChange(newValue.hour, newValue.minute)
        }
    }

    val selectedDisplayHour = currentValue.displayHour(is24Hour)
    val selectedMinute = currentValue.minute
    val selectedIsPm = currentValue.isPm

    val hourWheelDescription = stringResource(R.string.time_picker_hour_wheel)
    val minuteWheelDescription = stringResource(R.string.time_picker_minute_wheel)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(176.dp)
            .background(SurfaceMedium, RoundedCornerShape(12.dp))
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        // Center selection bar overlay
        Box(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .height(48.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f))
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Hours Wheel (keyed on is24Hour so switching 12h/24h rebuilds list sizing cleanly)
            key(is24Hour) {
                WheelColumn(
                    items = hoursList,
                    selectedItem = selectedDisplayHour,
                    formatItem = { if (is24Hour) "%02d".format(it) else "%d".format(it) },
                    wheelTestTag = "wheel_hour",
                    itemTestTagPrefix = "wheel_hour_item",
                    wheelContentDescription = hourWheelDescription,
                    onItemSelected = { newDisplayHour ->
                        val nextValue = if (is24Hour) {
                            TimePickerValue(newDisplayHour.coerceIn(0, 23), currentValue.minute)
                        } else {
                            TimePickerValue.from12Hour(newDisplayHour, currentValue.minute, currentValue.isPm)
                        }
                        emitTime(nextValue)
                    }
                )
            }

            Text(
                ":",
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 28.sp, fontWeight = FontWeight.Bold),
                color = TextPrimary,
                modifier = Modifier.padding(horizontal = 8.dp)
            )

            // Minutes Wheel (independent of hour; no carry/borrow at 00<->59)
            WheelColumn(
                items = minutesList,
                selectedItem = selectedMinute,
                formatItem = { "%02d".format(it) },
                wheelTestTag = "wheel_minute",
                itemTestTagPrefix = "wheel_minute_item",
                wheelContentDescription = minuteWheelDescription,
                onItemSelected = { newMinute ->
                    emitTime(TimePickerValue(currentValue.hour, newMinute.coerceIn(0, 59)))
                }
            )

            // AM / PM Selector for 12h format
            if (!is24Hour) {
                Box(modifier = Modifier.width(16.dp))
                AmPmSelector(
                    isPm = selectedIsPm,
                    onAmPmChange = { newIsPm ->
                        emitTime(
                            TimePickerValue.from12Hour(
                                displayHour = currentValue.displayHour(is24Hour = false),
                                minute = currentValue.minute,
                                isPm = newIsPm
                            )
                        )
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun <T> WheelColumn(
    items: List<T>,
    selectedItem: T,
    formatItem: (T) -> String,
    wheelTestTag: String,
    itemTestTagPrefix: String,
    wheelContentDescription: String,
    onItemSelected: (T) -> Unit
) {
    val itemHeight = 48.dp
    val totalCount = remember(items.size) { CyclicWheelMath.totalCount(items.size) }
    val initialItemIndex = remember(items, selectedItem) {
        items.indexOf(selectedItem).coerceAtLeast(0)
    }
    val initialCenterIndex = remember(items.size) {
        CyclicWheelMath.initialCenterIndex(initialItemIndex, items.size)
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = (initialCenterIndex - 1).coerceAtLeast(0)
    )
    val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = listState)
    val coroutineScope = rememberCoroutineScope()
    val currentOnItemSelected by rememberUpdatedState(onItemSelected)

    var lastKnownCenterVirtualIndex by remember(items.size) {
        mutableIntStateOf(initialCenterIndex)
    }
    var lastEmittedItem by remember(items.size) {
        mutableStateOf(selectedItem)
    }
    var isProgrammaticScroll by remember { mutableStateOf(false) }

    val nestedScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset = Offset(0f, available.y)

            override suspend fun onPostFling(
                consumed: Velocity,
                available: Velocity
            ): Velocity = Velocity(0f, available.y)
        }
    }

    val centeredVirtualIndex by remember(items.size) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val visibleItems = layoutInfo.visibleItemsInfo
            if (visibleItems.isEmpty()) {
                lastKnownCenterVirtualIndex
            } else {
                val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2
                visibleItems.minByOrNull { itemInfo ->
                    abs((itemInfo.offset + itemInfo.size / 2) - viewportCenter)
                }?.index ?: lastKnownCenterVirtualIndex
            }
        }
    }

    LaunchedEffect(centeredVirtualIndex, isProgrammaticScroll) {
        if (!isProgrammaticScroll && listState.layoutInfo.visibleItemsInfo.isNotEmpty()) {
            lastKnownCenterVirtualIndex = centeredVirtualIndex
            val item = items[CyclicWheelMath.wrapIndex(centeredVirtualIndex, items.size)]
            if (item != lastEmittedItem) {
                lastEmittedItem = item
                currentOnItemSelected(item)
            }
        }
    }

    LaunchedEffect(selectedItem) {
        val targetModIndex = items.indexOf(selectedItem).coerceAtLeast(0)
        val currentModIndex = CyclicWheelMath.wrapIndex(centeredVirtualIndex, items.size)
        if (targetModIndex != currentModIndex && !listState.isScrollInProgress && !isProgrammaticScroll) {
            isProgrammaticScroll = true
            try {
                val targetCenter = CyclicWheelMath.nearestVirtualCenterIndex(
                    currentCenterVirtualIndex = lastKnownCenterVirtualIndex,
                    targetItemIndex = targetModIndex,
                    size = items.size
                )
                val targetFirstVisible = (targetCenter - 1).coerceIn(0, (totalCount - 1).coerceAtLeast(0))
                listState.scrollToItem(targetFirstVisible)
                lastKnownCenterVirtualIndex = targetCenter
                lastEmittedItem = selectedItem
            } finally {
                isProgrammaticScroll = false
            }
        } else {
            lastEmittedItem = selectedItem
        }
    }

    val selectedFormatted = formatItem(selectedItem)

    LazyColumn(
        state = listState,
        flingBehavior = snapFlingBehavior,
        contentPadding = PaddingValues(0.dp),
        modifier = Modifier
            .width(64.dp)
            .height(itemHeight * 3)
            .nestedScroll(nestedScrollConnection)
            .testTag(wheelTestTag)
            .semantics {
                contentDescription = wheelContentDescription
                stateDescription = selectedFormatted
            },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        items(count = totalCount) { index ->
            val item = items[CyclicWheelMath.wrapIndex(index, items.size)]
            val formatted = formatItem(item)
            val isSelected = index == centeredVirtualIndex
            Box(
                modifier = Modifier
                    .height(itemHeight)
                    .fillMaxWidth()
                    .testTag("${itemTestTagPrefix}_$formatted")
                    .selectable(
                        selected = isSelected,
                        role = Role.Button,
                        onClick = {
                            if (index != centeredVirtualIndex) {
                                coroutineScope.launch {
                                    isProgrammaticScroll = true
                                    try {
                                        val targetFirstVisible = (index - 1).coerceIn(0, (totalCount - 1).coerceAtLeast(0))
                                        listState.animateScrollToItem(targetFirstVisible)
                                        lastKnownCenterVirtualIndex = index
                                        val clickedItem = items[CyclicWheelMath.wrapIndex(index, items.size)]
                                        lastEmittedItem = clickedItem
                                        currentOnItemSelected(clickedItem)
                                    } finally {
                                        isProgrammaticScroll = false
                                    }
                                }
                            }
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = formatted,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = if (isSelected) 24.sp else 18.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                    ),
                    color = if (isSelected) MaterialTheme.colorScheme.primary else TextSecondary,
                    modifier = Modifier.alpha(if (isSelected) 1f else 0.5f),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun AmPmSelector(
    isPm: Boolean,
    onAmPmChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(SurfaceCard)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        TextButton(
            onClick = { onAmPmChange(false) },
            modifier = Modifier
                .height(36.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (!isPm) MaterialTheme.colorScheme.primary else SurfaceCard)
                .testTag("wheel_ampm_am")
                .semantics { selected = !isPm }
        ) {
            Text(
                "AM",
                color = if (!isPm) MaterialTheme.colorScheme.onPrimary else TextSecondary,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
            )
        }
        TextButton(
            onClick = { onAmPmChange(true) },
            modifier = Modifier
                .height(36.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (isPm) MaterialTheme.colorScheme.primary else SurfaceCard)
                .testTag("wheel_ampm_pm")
                .semantics { selected = isPm }
        ) {
            Text(
                "PM",
                color = if (isPm) MaterialTheme.colorScheme.onPrimary else TextSecondary,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
            )
        }
    }
}
