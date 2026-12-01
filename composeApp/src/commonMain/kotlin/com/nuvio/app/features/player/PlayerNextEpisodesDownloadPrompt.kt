package com.nuvio.app.features.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.time.isEpisodeReleaseAired
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.SeasonDownloadQueues
import com.nuvio.app.features.downloads.SeasonStreamMatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_download_next_action
import nuvio.composeapp.generated.resources.player_download_next_dismiss
import nuvio.composeapp.generated.resources.player_download_next_prompt
import nuvio.composeapp.generated.resources.player_download_next_started
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

private const val PROMPT_AFTER_MS = 30_000L
private const val PROMPT_VISIBLE_MS = 20_000L
private const val EPISODES_AHEAD = 2

/**
 * While an episode plays, offers to download the next episodes of the same season that aren't on
 * the device yet. Nothing downloads unless the user taps Download.
 */
@Composable
internal fun BoxScope.PlayerNextEpisodesDownloadPrompt(runtime: PlayerScreenRuntime) {
    val videoId = runtime.activeVideoId
    val season = runtime.activeSeasonNumber
    val episode = runtime.activeEpisodeNumber
    var candidates by remember(videoId) { mutableStateOf<List<Int>>(emptyList()) }
    var visible by remember(videoId) { mutableStateOf(false) }

    LaunchedEffect(videoId, season, episode) {
        visible = false
        if (!runtime.isSeries || season == null || episode == null || videoId == null) return@LaunchedEffect
        if (SeasonDownloadQueues.isNextEpisodesPromptDismissed(runtime.parentMetaId)) return@LaunchedEffect
        snapshotFlow { runtime.playbackSnapshot.positionMs }.first { it >= PROMPT_AFTER_MS }

        val next = runtime.playerMetaVideos
            .filter { video ->
                video.season == season && (video.episode ?: 0) > episode &&
                    video.available && isEpisodeReleaseAired(video.released) != false
            }
            .sortedBy { it.episode }
            .take(EPISODES_AHEAD)
            .mapNotNull { it.episode }
            .filterNot { SeasonDownloadQueues.isEpisodeCovered(runtime.parentMetaId, season, it) }
        if (next.isEmpty() || referenceFor(runtime) == null) return@LaunchedEffect
        candidates = next
        visible = true
        delay(PROMPT_VISIBLE_MS)
        visible = false
    }

    AnimatedVisibility(
        visible = visible && candidates.isNotEmpty(),
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(top = 72.dp, end = 16.dp),
    ) {
        val label = candidates.episodeRangeLabel()
        val startedText = stringResource(Res.string.player_download_next_started, label)
        Column(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .background(Color.Black.copy(alpha = 0.82f), RoundedCornerShape(12.dp))
                .padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(Res.string.player_download_next_prompt, label),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
            )
            Row(modifier = Modifier.align(Alignment.End)) {
                TextButton(onClick = {
                    SeasonDownloadQueues.dismissNextEpisodesPrompt(runtime.parentMetaId)
                    visible = false
                }) {
                    Text(stringResource(Res.string.player_download_next_dismiss), color = Color.White.copy(alpha = 0.8f))
                }
                TextButton(onClick = {
                    visible = false
                    val reference = referenceFor(runtime) ?: return@TextButton
                    SeasonDownloadQueues.downloadEpisodesInBackground(
                        contentType = runtime.contentType ?: runtime.parentMetaType,
                        parentMetaId = runtime.parentMetaId,
                        parentMetaType = runtime.parentMetaType,
                        title = runtime.title,
                        logo = runtime.logo,
                        poster = runtime.poster,
                        background = runtime.background,
                        seasonNumber = season ?: return@TextButton,
                        currentVideoId = videoId ?: return@TextButton,
                        currentEpisodeNumber = episode ?: return@TextButton,
                        episodeNumbers = candidates.toSet(),
                        reference = reference,
                    )
                    NuvioToastController.show(startedText)
                }) {
                    Text(stringResource(Res.string.player_download_next_action), color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

/** The stream being watched, or what the playing download was made from. */
private fun referenceFor(runtime: PlayerScreenRuntime) =
    runtime.activeStream?.let { SeasonStreamMatcher.fingerprint(it) }
        ?: DownloadsRepository.findPlayableDownload(
            parentMetaId = runtime.parentMetaId,
            seasonNumber = runtime.activeSeasonNumber,
            episodeNumber = runtime.activeEpisodeNumber,
            videoId = runtime.activeVideoId,
        )?.let { SeasonStreamMatcher.fingerprint(it) }

/** "E4" or "E4–E5". */
private fun List<Int>.episodeRangeLabel(): String = when (size) {
    0 -> ""
    1 -> "E${first()}"
    else -> "E${first()}–E${last()}"
}
