package com.nuvio.app.features.downloads

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.NuvioActionLabel
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.NuvioPrimaryButton
import com.nuvio.app.core.ui.dismissNuvioBottomSheet
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioSafeBottomPadding
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_season_pick_all
import nuvio.composeapp.generated.resources.downloads_season_pick_downloaded
import nuvio.composeapp.generated.resources.downloads_season_pick_none
import nuvio.composeapp.generated.resources.downloads_space_estimate
import nuvio.composeapp.generated.resources.downloads_space_estimate_unknown
import nuvio.composeapp.generated.resources.downloads_space_not_enough
import org.jetbrains.compose.resources.stringResource

/**
 * A checklist of a season's episodes. Episodes for which [isEditable] is false are shown with
 * [lockedLabel] and can't be toggled.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SeasonEpisodePickerSheet(
    title: String,
    hint: String?,
    episodes: List<SeasonQueueEpisode>,
    initiallySelected: Set<Int>,
    isEditable: (SeasonQueueEpisode) -> Boolean,
    lockedLabel: @Composable (SeasonQueueEpisode) -> String?,
    confirmLabel: @Composable (selectedCount: Int) -> String,
    spaceEstimate: ((selectedCount: Int) -> SeasonSpaceEstimate)? = null,
    onConfirm: (Set<Int>) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()
    val tokens = MaterialTheme.nuvio
    var selected by remember(episodes) { mutableStateOf(initiallySelected) }
    val editable = remember(episodes) { episodes.filter(isEditable).map { it.episodeNumber }.toSet() }
    val selectedEditable = selected intersect editable
    val dismiss: () -> Unit = {
        coroutineScope.launch { dismissNuvioBottomSheet(sheetState = sheetState, onDismiss = onDismiss) }
    }

    NuvioModalBottomSheet(onDismissRequest = dismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = nuvioSafeBottomPadding(16.dp)),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = tokens.colors.textPrimary,
            )
            if (hint != null) {
                Text(text = hint, style = MaterialTheme.typography.bodyMedium, color = tokens.colors.textSecondary)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                NuvioActionLabel(
                    text = stringResource(Res.string.downloads_season_pick_all),
                    onClick = { selected = selected + editable },
                )
                NuvioActionLabel(
                    text = stringResource(Res.string.downloads_season_pick_none),
                    onClick = { selected = selected - editable },
                )
            }
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                items(items = episodes, key = { it.episodeNumber }) { episode ->
                    val canToggle = episode.episodeNumber in editable
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = canToggle) {
                                selected = if (episode.episodeNumber in selected) {
                                    selected - episode.episodeNumber
                                } else {
                                    selected + episode.episodeNumber
                                }
                            }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = canToggle && episode.episodeNumber in selected,
                            onCheckedChange = null,
                            enabled = canToggle,
                        )
                        Text(
                            text = listOfNotNull("E${episode.episodeNumber}", episode.title).joinToString(" · "),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (canToggle) tokens.colors.textPrimary else tokens.colors.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!canToggle) {
                            lockedLabel(episode)?.let {
                                Text(text = it, style = MaterialTheme.typography.labelMedium, color = tokens.colors.textMuted)
                            }
                        }
                    }
                }
            }
            spaceEstimate?.invoke(selectedEditable.size)?.let { estimate ->
                val free = estimate.freeBytes
                val needed = estimate.neededBytes
                val text = when {
                    free != null && needed != null && estimate.isShort ->
                        stringResource(Res.string.downloads_space_not_enough, formatBytes(needed), formatBytes(free))
                    free != null && needed != null ->
                        stringResource(Res.string.downloads_space_estimate, formatBytes(needed), formatBytes(free))
                    free != null -> stringResource(Res.string.downloads_space_estimate_unknown, formatBytes(free))
                    else -> null
                }
                if (text != null) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (estimate.isShort) tokens.colors.danger else tokens.colors.textSecondary,
                    )
                }
            }
            NuvioPrimaryButton(
                text = confirmLabel(selectedEditable.size),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    onConfirm(selectedEditable)
                    dismiss()
                },
            )
        }
    }
}

/** What a locked row says about its episode. */
@Composable
internal fun seasonEpisodeLockedLabel(episode: SeasonQueueEpisode): String? = when (episode.state) {
    SeasonEpisodeState.Completed -> stringResource(Res.string.downloads_season_pick_downloaded)
    SeasonEpisodeState.Downloading -> "↓"
    SeasonEpisodeState.Failed -> "!"
    else -> null
}
