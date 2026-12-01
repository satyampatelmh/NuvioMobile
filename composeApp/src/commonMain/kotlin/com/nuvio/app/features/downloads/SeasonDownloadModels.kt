package com.nuvio.app.features.downloads

import kotlinx.serialization.Serializable

/** Whether a season queue moves on to its next episode. */
@Serializable
enum class SeasonQueueStatus {
    Running,
    Paused,
    Finished,
}

@Serializable
enum class SeasonEpisodeState {
    /** Not searched for a stream yet. */
    Pending,

    /** A matching stream was found; waiting for its turn. */
    Queued,

    /** Its download item is in progress, paused or being retried. */
    Downloading,
    Completed,

    /** No downloadable stream was found for it. */
    NoStream,

    /** Gave up after the retries ran out. */
    Failed,

    /** The user deleted its download while the queue ran. */
    Skipped,
}

/** What a chosen stream looked like, so the closest stream can be found again for another episode. */
@Serializable
data class SeasonStreamFingerprint(
    val addonId: String,
    val addonName: String,
    val name: String? = null,
    val title: String? = null,
    val description: String? = null,
    val filename: String? = null,
    val bingeGroup: String? = null,
    val infoHash: String? = null,
    val videoSize: Long? = null,
    val releaseGroup: String? = null,
)

@Serializable
data class SeasonQueueEpisode(
    val videoId: String,
    val episodeNumber: Int,
    val title: String? = null,
    val thumbnail: String? = null,
    val state: SeasonEpisodeState = SeasonEpisodeState.Pending,
    val downloadId: String? = null,
    val source: SeasonStreamFingerprint? = null,
    val sourceLabel: String? = null,
    /** Failed attempts since the queue last started or was resumed by the user. */
    val attempts: Int = 0,
    val errorMessage: String? = null,
)

@Serializable
data class SeasonDownloadQueue(
    val id: String,
    val contentType: String,
    val parentMetaId: String,
    val parentMetaType: String,
    val title: String,
    val logo: String? = null,
    val poster: String? = null,
    val background: String? = null,
    val seasonNumber: Int,
    val reference: SeasonStreamFingerprint,
    val episodes: List<SeasonQueueEpisode>,
    val status: SeasonQueueStatus = SeasonQueueStatus.Running,
    /** True once every episode was searched for a stream; downloads after the first wait for it. */
    val scanCompleted: Boolean = false,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
) {
    val currentEpisode: SeasonQueueEpisode?
        get() = episodes.firstOrNull { it.state == SeasonEpisodeState.Downloading }

    val completedCount: Int
        get() = episodes.count { it.state == SeasonEpisodeState.Completed }

    /** Episodes that will be downloaded, have been, or are in progress. */
    val downloadableCount: Int
        get() = episodes.count {
            it.state != SeasonEpisodeState.NoStream && it.state != SeasonEpisodeState.Skipped
        }

    val noStreamEpisodes: List<SeasonQueueEpisode>
        get() = episodes.filter { it.state == SeasonEpisodeState.NoStream }

    val failedEpisodes: List<SeasonQueueEpisode>
        get() = episodes.filter { it.state == SeasonEpisodeState.Failed }

    val isSearching: Boolean
        get() = !scanCompleted && episodes.any { it.state == SeasonEpisodeState.Pending }
}

enum class SeasonDownloadStartResult {
    Started,
    AlreadyRunning,
    NoEpisodes,
    MissingUrl,
    UnsupportedFormat,
    ResolveFailed,
}
