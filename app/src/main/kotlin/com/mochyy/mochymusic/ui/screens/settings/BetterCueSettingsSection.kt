package com.mochyy.mochymusic.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochyy.mochymusic.LocalDatabase
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.bettercue.BetterCueQueuePlanner
import com.mochyy.mochymusic.bettercue.BetterCueSettings
import com.mochyy.mochymusic.bettercue.TimeBucket
import com.mochyy.mochymusic.constants.BetterCueEnabledKey
import com.mochyy.mochymusic.constants.BetterCueExplorationKey
import com.mochyy.mochymusic.constants.BetterCuePenalizeEarlySkipsKey
import com.mochyy.mochymusic.ui.component.DefaultDialog
import com.mochyy.mochymusic.ui.component.DefaultPlayerSeekBarSlider
import com.mochyy.mochymusic.ui.component.SettingsItem
import com.mochyy.mochymusic.ui.theme.CircleShape
import com.mochyy.mochymusic.ui.theme.InterFontFamily
import com.mochyy.mochymusic.utils.rememberPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun BetterCueSettingsSection(query: String) {
    val database = LocalDatabase.current
    val signalDao = remember(database) { database.listeningSignalDao }
    val scope = rememberCoroutineScope()

    val (enabled, onEnabledChange) = rememberPreference(BetterCueEnabledKey, defaultValue = true)
    val (exploration, onExplorationChange) = rememberPreference(
        BetterCueExplorationKey,
        defaultValue = BetterCueSettings.DEFAULT_EXPLORATION,
    )
    val (penalizeEarlySkips, onPenalizeEarlySkipsChange) = rememberPreference(
        BetterCuePenalizeEarlySkipsKey,
        defaultValue = true,
    )

    val totalSignals by remember(signalDao) { signalDao.observeTotalCount() }.collectAsState(initial = 0)
    val earlySkips by remember(signalDao) { signalDao.observeEarlySkipCount() }.collectAsState(initial = 0)
    val uniqueSongs by remember(signalDao) { signalDao.observeUniqueSongCount() }.collectAsState(initial = 0)

    var showResetDialog by remember { mutableStateOf(false) }

    val bucketLabel = stringResource(currentTimeBucketLabelRes())
    val explorationClamped = exploration.coerceIn(0f, 1f)
    val tierMix = remember(explorationClamped) { BetterCueQueuePlanner.computeTierMix(explorationClamped) }
    val comfortPct = (tierMix.comfort * 100f).roundToInt()
    val deepeningPct = (tierMix.deepening * 100f).roundToInt()
    val discoveryPct = (100 - comfortPct - deepeningPct).coerceAtLeast(0)

    val summaryText = if (totalSignals == 0) {
        stringResource(R.string.bettercue_summary_empty, bucketLabel)
    } else {
        stringResource(R.string.bettercue_summary_value, totalSignals, uniqueSongs, earlySkips, bucketLabel)
    }

    val items = listOf(
        switchItem(
            key = "BetterCue (Local Algorithm)",
            title = stringResource(R.string.bettercue_enable_title),
            description = stringResource(R.string.bettercue_enable_desc),
            icon = rememberVectorPainter(Icons.Rounded.AutoAwesome),
            checked = enabled,
            onCheckedChange = onEnabledChange,
        ),
        SettingsItem(
            title = {
                ValueTitle(
                    title = stringResource(R.string.bettercue_exploration_title),
                    value = stringResource(R.string.bettercue_exploration_value, (explorationClamped * 100f).roundToInt()),
                )
            },
            highlightKey = "Comfort vs. Discovery",
            searchText = stringResource(R.string.bettercue_exploration_title),
            description = {
                Column(modifier = Modifier.padding(top = 6.dp)) {
                    Text(
                        text = stringResource(R.string.bettercue_exploration_desc, comfortPct, deepeningPct, discoveryPct),
                        fontFamily = InterFontFamily,
                        fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.65f),
                    )
                    DefaultPlayerSeekBarSlider(
                        value = explorationClamped,
                        onValueChange = { raw ->
                            val snapped = (raw * 20f).roundToInt() / 20f
                            onExplorationChange(snapped.coerceIn(0f, 1f))
                        },
                        valueRange = 0f..1f,
                        steps = 19,
                        enabled = enabled,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            },
            icon = rememberVectorPainter(Icons.Rounded.Tune),
            iconShape = CircleShape,
            isVisible = enabled,
            isSubOption = true,
        ),
        switchItem(
            key = "Penalize early skips",
            title = stringResource(R.string.bettercue_penalize_skips_title),
            description = stringResource(R.string.bettercue_penalize_skips_desc),
            icon = rememberVectorPainter(Icons.Rounded.SkipNext),
            checked = penalizeEarlySkips,
            onCheckedChange = onPenalizeEarlySkipsChange,
            subOptionOf = enabled,
        ),
        SettingsItem(
            title = { Text(stringResource(R.string.bettercue_summary_title)) },
            highlightKey = "BetterCue summary",
            searchText = stringResource(R.string.bettercue_summary_title),
            descriptionText = summaryText,
            icon = rememberVectorPainter(Icons.Rounded.Insights),
            iconShape = CircleShape,
        ),
        SettingsItem(
            title = { Text(stringResource(R.string.bettercue_reset_title)) },
            highlightKey = "Reset BetterCue profile",
            searchText = stringResource(R.string.bettercue_reset_title),
            descriptionText = stringResource(R.string.bettercue_reset_desc),
            icon = rememberVectorPainter(Icons.Rounded.DeleteOutline),
            iconShape = CircleShape,
            onClick = { showResetDialog = true },
        ),
    )

    SettingsSection(stringResource(R.string.bettercue_section_title), items.matching(query))

    if (showResetDialog) {
        DefaultDialog(
            onDismiss = { showResetDialog = false },
            horizontalAlignment = Alignment.Start,
            title = { Text(stringResource(R.string.bettercue_reset_dialog_title)) },
            buttons = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.bettercue_reset_cancel))
                }
                TextButton(
                    onClick = {
                        showResetDialog = false
                        scope.launch(Dispatchers.IO) {
                            signalDao.clearAll()
                        }
                    },
                ) {
                    Text(stringResource(R.string.bettercue_reset_confirm))
                }
            },
        ) {
            Text(
                text = stringResource(R.string.bettercue_reset_dialog_body),
                fontFamily = InterFontFamily,
                fontSize = 14.sp,
            )
        }
    }
}

private fun currentTimeBucketLabelRes(): Int = when (TimeBucket.fromTimestamp(System.currentTimeMillis())) {
    TimeBucket.MORNING -> R.string.bettercue_bucket_morning
    TimeBucket.AFTERNOON -> R.string.bettercue_bucket_afternoon
    TimeBucket.NIGHT -> R.string.bettercue_bucket_night
    TimeBucket.LATE_NIGHT -> R.string.bettercue_bucket_late_night
}
