package com.nuvio.app.features.details.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadStatus
import com.nuvio.app.features.downloads.DownloadsRepository
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.episodes_offline
import org.jetbrains.compose.resources.stringResource

/** "Offline" on a downloaded episode, or its progress while it downloads. */
@Composable
internal fun EpisodeOfflineBadge(
    parentMetaId: String,
    video: MetaVideo,
    modifier: Modifier = Modifier,
) {
    val downloads by remember {
        DownloadsRepository.ensureLoaded()
        DownloadsRepository.uiState
    }.collectAsStateWithLifecycle()
    val item = downloads.items.episodeDownload(parentMetaId, video) ?: return
    val completed = item.status == DownloadStatus.Completed
    if (!completed && item.status == DownloadStatus.Failed) return

    Row(
        modifier = modifier
            .background(
                if (completed) Color(0xE02E7D32) else Color(0xCC263238),
                RoundedCornerShape(4.dp),
            )
            .padding(horizontal = 6.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (completed) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = if (completed) {
                stringResource(Res.string.episodes_offline).uppercase()
            } else {
                "${(item.progressFraction * 100).toInt()}%"
            },
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
            maxLines = 1,
        )
    }
}

private fun List<DownloadItem>.episodeDownload(parentMetaId: String, video: MetaVideo): DownloadItem? {
    val season = video.season
    val episode = video.episode
    return firstOrNull { it.videoId == video.id && it.status == DownloadStatus.Completed }
        ?: firstOrNull {
            it.parentMetaId == parentMetaId && season != null && episode != null &&
                it.seasonNumber == season && it.episodeNumber == episode && it.status == DownloadStatus.Completed
        }
        ?: firstOrNull {
            it.parentMetaId == parentMetaId && season != null && episode != null &&
                it.seasonNumber == season && it.episodeNumber == episode
        }
}
