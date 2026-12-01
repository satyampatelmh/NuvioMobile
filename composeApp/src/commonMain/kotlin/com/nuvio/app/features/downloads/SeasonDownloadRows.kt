package com.nuvio.app.features.downloads

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.nuvio.app.core.ui.NuvioActionLabel
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioTypeScale
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_season_current
import nuvio.composeapp.generated.resources.downloads_season_dismiss
import nuvio.composeapp.generated.resources.downloads_season_episodes
import nuvio.composeapp.generated.resources.downloads_season_failed
import nuvio.composeapp.generated.resources.downloads_season_pick_save
import nuvio.composeapp.generated.resources.downloads_season_finished
import nuvio.composeapp.generated.resources.downloads_season_no_stream
import nuvio.composeapp.generated.resources.downloads_season_pause
import nuvio.composeapp.generated.resources.downloads_season_paused
import nuvio.composeapp.generated.resources.downloads_season_progress
import nuvio.composeapp.generated.resources.downloads_season_queue_title
import nuvio.composeapp.generated.resources.downloads_season_resume
import nuvio.composeapp.generated.resources.downloads_season_retrying
import nuvio.composeapp.generated.resources.downloads_season_search_again
import nuvio.composeapp.generated.resources.downloads_season_searching
import nuvio.composeapp.generated.resources.downloads_season_stop
import nuvio.composeapp.generated.resources.downloads_season_waiting
import nuvio.composeapp.generated.resources.episodes_season
import org.jetbrains.compose.resources.stringResource

/** One season being downloaded episode by episode, with its controls. */
@Composable
internal fun SeasonQueueCard(
    queue: SeasonDownloadQueue,
    showTitle: Boolean,
) {
    val tokens = MaterialTheme.nuvio
    val total = queue.downloadableCount.coerceAtLeast(1)
    var editingEpisodes by remember(queue.id) { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s4),
    ) {
        Text(
            text = if (showTitle) {
                stringResource(Res.string.downloads_season_queue_title, queue.title, queue.seasonNumber)
            } else {
                stringResource(Res.string.episodes_season, queue.seasonNumber)
            },
            style = MaterialTheme.typography.titleMedium,
            color = tokens.colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = listOfNotNull(
                stringResource(Res.string.downloads_season_progress, queue.completedCount, queue.downloadableCount),
                queueStatusText(queue),
                stringResource(Res.string.downloads_season_searching)
                    .takeIf { queue.isSearching && queue.currentEpisode != null },
            ).joinToString(DownloadTextSeparator),
            style = MaterialTheme.nuvioTypeScale.bodySm,
            color = tokens.colors.textSecondary,
        )
        LinearProgressIndicator(
            progress = { queue.completedCount.toFloat() / total },
            modifier = Modifier.fillMaxWidth(),
        )
        queue.noStreamEpisodes.takeIf { it.isNotEmpty() }?.let { missing ->
            Text(
                text = stringResource(Res.string.downloads_season_no_stream, missing.episodeCodes()),
                style = MaterialTheme.nuvioTypeScale.bodySm,
                color = tokens.colors.danger,
            )
        }
        queue.failedEpisodes.takeIf { it.isNotEmpty() }?.let { failed ->
            Text(
                text = stringResource(Res.string.downloads_season_failed, failed.episodeCodes()),
                style = MaterialTheme.nuvioTypeScale.bodySm,
                color = tokens.colors.danger,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s16)) {
            when (queue.status) {
                SeasonQueueStatus.Running -> NuvioActionLabel(
                    text = stringResource(Res.string.downloads_season_pause),
                    onClick = { SeasonDownloadQueues.pause(queue.id) },
                )
                SeasonQueueStatus.Paused -> NuvioActionLabel(
                    text = stringResource(Res.string.downloads_season_resume),
                    onClick = { SeasonDownloadQueues.resume(queue.id) },
                )
                SeasonQueueStatus.Finished -> Unit
            }
            if (queue.episodes.any(SeasonDownloadQueues::isEditable)) {
                NuvioActionLabel(
                    text = stringResource(Res.string.downloads_season_episodes),
                    onClick = { editingEpisodes = true },
                )
            }
            if ((queue.noStreamEpisodes.isNotEmpty() || queue.failedEpisodes.isNotEmpty()) && !queue.isSearching) {
                NuvioActionLabel(
                    text = stringResource(Res.string.downloads_season_search_again),
                    onClick = { SeasonDownloadQueues.retryMissing(queue.id) },
                )
            }
            NuvioActionLabel(
                text = stringResource(
                    if (queue.status == SeasonQueueStatus.Finished) {
                        Res.string.downloads_season_dismiss
                    } else {
                        Res.string.downloads_season_stop
                    },
                ),
                onClick = { SeasonDownloadQueues.cancel(queue.id) },
            )
        }
    }

    if (editingEpisodes) {
        SeasonEpisodePickerSheet(
            title = stringResource(Res.string.downloads_season_queue_title, queue.title, queue.seasonNumber),
            hint = null,
            episodes = queue.episodes,
            initiallySelected = queue.episodes
                .filter { it.state == SeasonEpisodeState.Pending || it.state == SeasonEpisodeState.Queued }
                .map { it.episodeNumber }
                .toSet(),
            isEditable = SeasonDownloadQueues::isEditable,
            lockedLabel = { seasonEpisodeLockedLabel(it) },
            confirmLabel = { stringResource(Res.string.downloads_season_pick_save) },
            onConfirm = { SeasonDownloadQueues.setSelectedEpisodes(queue.id, it) },
            onDismiss = { editingEpisodes = false },
        )
    }
}

@Composable
private fun queueStatusText(queue: SeasonDownloadQueue): String? {
    val current = queue.currentEpisode
    return when {
        queue.status == SeasonQueueStatus.Finished -> stringResource(Res.string.downloads_season_finished)
        queue.status == SeasonQueueStatus.Paused -> stringResource(Res.string.downloads_season_paused)
        current != null && current.attempts > 0 -> stringResource(
            Res.string.downloads_season_retrying,
            current.episodeNumber,
            current.attempts,
            SeasonDownloadQueues.MAX_ATTEMPTS - 1,
        )
        current != null -> stringResource(Res.string.downloads_season_current, current.episodeNumber)
        queue.isSearching -> stringResource(Res.string.downloads_season_searching)
        else -> queue.episodes.firstOrNull { it.state == SeasonEpisodeState.Queued }
            ?.let { stringResource(Res.string.downloads_season_waiting, it.episodeNumber) }
    }
}

private fun List<SeasonQueueEpisode>.episodeCodes(): String = joinToString(", ") { "E${it.episodeNumber}" }
