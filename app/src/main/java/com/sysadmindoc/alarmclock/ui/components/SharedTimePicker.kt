package com.sysadmindoc.alarmclock.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sysadmindoc.alarmclock.R
import com.sysadmindoc.alarmclock.ui.theme.SurfaceCard
import com.sysadmindoc.alarmclock.ui.theme.SurfaceMedium
import com.sysadmindoc.alarmclock.ui.theme.TextPrimary
import com.sysadmindoc.alarmclock.ui.theme.TextSecondary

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
 * Reusable wheel/drum time picker for 12h/24h absolute time selection.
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
    val initialValue = remember(initialHour, initialMinute) {
        TimePickerValue(initialHour.coerceIn(0, 23), initialMinute.coerceIn(0, 59))
    }

    val hoursList = remember(is24Hour) {
        if (is24Hour) (0..23).toList() else (1..12).toList()
    }
    val minutesList = remember { (0..59).toList() }

    // Merge independent hour/minute events even when both settle in one frame.
    var selection by remember(initialValue) { mutableStateOf(initialValue) }
    fun select(
        hour: Int = selection.displayHour(is24Hour),
        minute: Int = selection.minute,
        pm: Boolean = selection.isPm
    ) {
        val next = if (is24Hour) TimePickerValue(hour, minute)
        else TimePickerValue.from12Hour(hour, minute, pm)
        if (next == selection) return
        selection = next
        onTimeChange(next.hour, next.minute)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(180.dp)
            .background(SurfaceMedium, RoundedCornerShape(12.dp))
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        // Center selection bar overlay
        Box(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .height(44.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f))
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Hours Wheel
            WheelColumn(
                items = hoursList,
                label = stringResource(R.string.alarm_wheel_hour),
                initialItem = selection.displayHour(is24Hour),
                formatItem = { "%02d".format(it) },
                onItemSelected = { select(hour = it) }
            )

            Text(
                ":",
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 28.sp, fontWeight = FontWeight.Bold),
                color = TextPrimary,
                modifier = Modifier.padding(horizontal = 8.dp)
            )

            // Minutes Wheel
            WheelColumn(
                items = minutesList,
                label = stringResource(R.string.alarm_wheel_minute),
                initialItem = selection.minute,
                formatItem = { "%02d".format(it) },
                onItemSelected = { select(minute = it) }
            )

            // AM / PM Selector for 12h format
            if (!is24Hour) {
                Box(modifier = Modifier.width(16.dp))
                AmPmSelector(
                    isPm = selection.isPm,
                    onAmPmChange = { select(pm = it) }
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun <T> WheelColumn(
    items: List<T>,
    label: String,
    initialItem: T,
    formatItem: (T) -> String,
    onItemSelected: (T) -> Unit
) {
    val itemHeight = 44.dp
    val initialIndex = items.indexOf(initialItem).coerceAtLeast(0)
    // Padding puts the first non-padding row in the middle. Start well away
    // from either edge, and derive position from the draft on recreation.
    val anchor = items.size * 5_000 + initialIndex
    val listState = remember(items, initialIndex) {
        LazyListState(anchor)
    }
    val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = listState)
    val onSettled by rememberUpdatedState(onItemSelected)
    val selectedIndex by remember(listState) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
            layout.visibleItemsInfo.minByOrNull {
                kotlin.math.abs(it.offset + it.size / 2 - center)
            }?.index ?: anchor
        }
    }

    // Never feed a transient row back into the caller or reposition a moving wheel.
    LaunchedEffect(listState) {
        snapshotFlow { if (listState.isScrollInProgress) null else selectedIndex }
            .collect { index ->
                if (index != null && index % items.size != initialIndex) {
                    onSettled(items[index % items.size])
                }
            }
    }

    val previous = stringResource(R.string.alarm_wheel_previous)
    val next = stringResource(R.string.alarm_wheel_next)
    fun step(delta: Int): Boolean {
        if (listState.isScrollInProgress) return false
        onItemSelected(items[(initialIndex + items.size + delta) % items.size])
        return true
    }

    LazyColumn(
        state = listState,
        flingBehavior = snapFlingBehavior,
        contentPadding = PaddingValues(vertical = itemHeight),
        modifier = Modifier
            .width(64.dp)
            .height(itemHeight * 3)
            .clearAndSetSemantics {
                contentDescription = label
                stateDescription = formatItem(initialItem)
                customActions = listOf(
                    CustomAccessibilityAction(previous) { step(-1) },
                    CustomAccessibilityAction(next) { step(1) }
                )
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        items(items.size * 10_001) { index ->
            val item = items[index % items.size]
            val isSelected = index == selectedIndex
            Box(
                modifier = Modifier
                    .height(itemHeight)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = formatItem(item),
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
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(SurfaceCard)
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        TextButton(
            onClick = { onAmPmChange(false) },
            modifier = Modifier.semantics { selected = !isPm }
                .height(48.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (!isPm) MaterialTheme.colorScheme.primary else SurfaceCard)
        ) {
            Text(
                stringResource(R.string.alarm_edit_am),
                color = if (!isPm) MaterialTheme.colorScheme.onPrimary else TextSecondary,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
            )
        }
        TextButton(
            onClick = { onAmPmChange(true) },
            modifier = Modifier.semantics { selected = isPm }
                .height(48.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (isPm) MaterialTheme.colorScheme.primary else SurfaceCard)
        ) {
            Text(
                stringResource(R.string.alarm_edit_pm),
                color = if (isPm) MaterialTheme.colorScheme.onPrimary else TextSecondary,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
            )
        }
    }
}
