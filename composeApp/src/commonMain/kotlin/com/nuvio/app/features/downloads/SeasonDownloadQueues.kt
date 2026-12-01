package com.nuvio.app.features.downloads

import co.touchlab.kermit.Logger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.debrid.toastMessage
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.player.PlayerStreamsRepository
import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_season_already_running
import nuvio.composeapp.generated.resources.downloads_season_no_episodes
import nuvio.composeapp.generated.resources.downloads_season_no_stream_toast
import nuvio.composeapp.generated.resources.downloads_season_started
import nuvio.composeapp.generated.resources.downloads_space_not_enough
import nuvio.composeapp.generated.resources.downloads_space_paused
import nuvio.composeapp.generated.resources.downloads_season_retry_exhausted
import org.jetbrains.compose.resources.getString

/**
 * Downloads a whole season one episode at a time. The chosen episode starts at once; the other
 * episodes are then searched for the stream closest to the chosen one, and downloaded in episode
 * order, each only after the previous one finished. A failed episode is retried with a fresh link.
 *
 * Everything runs on the main thread, like [DownloadsRepository].
 */
object SeasonDownloadQueues {
    internal const val MAX_ATTEMPTS = 6
    private val RETRY_DELAYS_MS = listOf(15_000L, 60_000L, 120_000L, 240_000L, 480_000L)
    private const val SEARCH_CONCURRENCY = 3
    private const val SPACE_MARGIN_BYTES = 500L * 1024 * 1024

    private val log = Logger.withTag("SeasonDownloads")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _queues = MutableStateFlow<List<SeasonDownloadQueue>>(emptyList())
    val queues: StateFlow<List<SeasonDownloadQueue>> = _queues.asStateFlow()

    /** Streams found by this run's searches, by queue and episode; lost on restart and searched again. */
    private val foundStreams = mutableMapOf<String, StreamItem>()
    private val scanJobs = mutableMapOf<String, Job>()
    private val startJobs = mutableMapOf<String, Job>()
    private val retryJobs = mutableMapOf<String, Job>()
    private var observerJob: Job? = null
    private var nextOrdinal = 0L

    // ---------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------

    /** Called by [DownloadsRepository] after it loads (app start, profile switch). */
    internal fun onDownloadsLoaded() {
        cancelAllJobs()
        foundStreams.clear()
        val stored = runCatching {
            DownloadsStorage.loadSeasonQueuesPayload()
                ?.takeIf { it.isNotBlank() }
                ?.let { json.decodeFromString<StoredSeasonQueues>(it).queues }
        }.getOrNull().orEmpty()
        _queues.value = stored

        // A running queue whose download was stopped with the app picks up where it was.
        stored.filter { it.status == SeasonQueueStatus.Running }.forEach { queue ->
            val current = queue.currentEpisode ?: return@forEach
            val item = current.downloadId?.let(DownloadsRepository::itemById)
            if (item?.status == DownloadStatus.Paused) DownloadsRepository.resumeDownload(item.id)
        }

        if (observerJob == null) {
            observerJob = scope.launch {
                DownloadsRepository.uiState.collect { onItemsChanged(it.items) }
            }
        }
        stored.forEach { queue ->
            if (queue.status == SeasonQueueStatus.Running) {
                if (!queue.scanCompleted) launchScan(queue.id)
                if (queue.currentEpisode?.downloadId == null && queue.currentEpisode != null) {
                    launchStart(queue.id, queue.currentEpisode!!.videoId)
                }
                advance(queue.id)
            }
        }
    }

    internal fun clearLocalState() {
        cancelAllJobs()
        foundStreams.clear()
        _queues.value = emptyList()
    }

    // ---------------------------------------------------------------------------------------
    // Public actions
    // ---------------------------------------------------------------------------------------

    fun queueFor(parentMetaId: String, seasonNumber: Int): SeasonDownloadQueue? =
        _queues.value.firstOrNull {
            it.parentMetaId == parentMetaId && it.seasonNumber == seasonNumber && it.status != SeasonQueueStatus.Finished
        }

    /**
     * The season's episodes for the picker, in order; ones already on the device are marked
     * [SeasonEpisodeState.Completed].
     */
    suspend fun seasonEpisodes(
        parentMetaId: String,
        parentMetaType: String,
        seasonNumber: Int,
        firstVideoId: String,
        firstEpisodeNumber: Int,
        firstEpisodeTitle: String?,
        firstEpisodeThumbnail: String?,
    ): List<SeasonQueueEpisode> {
        DownloadsRepository.ensureLoaded()
        val seasonVideos = runCatching { MetaDetailsRepository.fetch(parentMetaType, parentMetaId) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
            ?.videos
            .orEmpty()
            .filter { it.season == seasonNumber && it.episode != null && it.id.isNotBlank() }
            .distinctBy { it.episode }
            .sortedBy { it.episode }

        return seasonVideos.map { video ->
            SeasonQueueEpisode(
                videoId = video.id,
                episodeNumber = video.episode!!,
                title = video.title.takeIf { it.isNotBlank() },
                thumbnail = video.thumbnail,
            )
        }.let { list ->
            if (list.none { it.episodeNumber == firstEpisodeNumber }) {
                (list + SeasonQueueEpisode(
                    videoId = firstVideoId,
                    episodeNumber = firstEpisodeNumber,
                    title = firstEpisodeTitle,
                    thumbnail = firstEpisodeThumbnail,
                )).sortedBy { it.episodeNumber }
            } else list
        }.map { episode ->
            val downloaded = DownloadsRepository.findPlayableDownload(
                parentMetaId = parentMetaId,
                seasonNumber = seasonNumber,
                episodeNumber = episode.episodeNumber,
                videoId = episode.videoId,
            ) != null
            if (downloaded) episode.copy(state = SeasonEpisodeState.Completed) else episode
        }
    }

    /**
     * Starts downloading the [selectedEpisodes] of a season from [seasonEpisodes]. The episode
     * [stream] was chosen for starts at once when selected; the rest follow in order once the
     * closest stream for each was found. [stream] may still need debrid resolving.
     */
    suspend fun start(
        contentType: String,
        parentMetaId: String,
        parentMetaType: String,
        title: String,
        logo: String?,
        poster: String?,
        background: String?,
        seasonNumber: Int,
        firstEpisodeNumber: Int,
        seasonEpisodes: List<SeasonQueueEpisode>,
        selectedEpisodes: Set<Int>,
        stream: StreamItem,
    ): SeasonDownloadStartResult {
        DownloadsRepository.ensureLoaded()
        if (queueFor(parentMetaId, seasonNumber) != null) return SeasonDownloadStartResult.AlreadyRunning
        val episodes = seasonEpisodes.map { episode ->
            if (episode.state != SeasonEpisodeState.Completed && episode.episodeNumber !in selectedEpisodes) {
                episode.copy(state = SeasonEpisodeState.Skipped)
            } else episode
        }
        if (episodes.none { it.state == SeasonEpisodeState.Pending }) return SeasonDownloadStartResult.NoEpisodes

        val now = DownloadsClock.nowEpochMs()
        nextOrdinal += 1
        val queue = SeasonDownloadQueue(
            id = "season_${now.toString(36)}_${nextOrdinal.toString(36)}",
            contentType = contentType,
            parentMetaId = parentMetaId,
            parentMetaType = parentMetaType,
            title = title,
            logo = logo,
            poster = poster,
            background = background,
            seasonNumber = seasonNumber,
            reference = SeasonStreamMatcher.fingerprint(stream),
            episodes = episodes,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )

        val first = queue.episodes.firstOrNull { it.episodeNumber == firstEpisodeNumber }
        if (first != null && first.state == SeasonEpisodeState.Pending) {
            val resolved = when (val result = DirectDebridPlaybackResolver.resolveToPlayableStream(
                stream, seasonNumber, firstEpisodeNumber,
            )) {
                is DirectDebridPlayableResult.Success -> result.stream
                else -> {
                    result.toastMessage()?.let { NuvioToastController.show(it) }
                    return SeasonDownloadStartResult.ResolveFailed
                }
            }
            when (val started = startEpisodeDownload(queue, first, resolved)) {
                is EpisodeStart.Started -> setQueues(_queues.value.withoutSeason(parentMetaId, seasonNumber) + queue.withEpisode(first.videoId) {
                    it.copy(
                        state = SeasonEpisodeState.Downloading,
                        downloadId = started.downloadId,
                        source = queue.reference,
                        sourceLabel = stream.streamLabel,
                    )
                })
                EpisodeStart.MissingUrl -> return SeasonDownloadStartResult.MissingUrl
                EpisodeStart.UnsupportedFormat -> return SeasonDownloadStartResult.UnsupportedFormat
            }
        } else {
            setQueues(_queues.value.withoutSeason(parentMetaId, seasonNumber) + queue)
        }

        launchScan(queue.id)
        return SeasonDownloadStartResult.Started
    }

    /** Shows the player asked not to be prompted again while the app runs. */
    private val nextEpisodesPromptDismissed = mutableSetOf<String>()

    fun isNextEpisodesPromptDismissed(parentMetaId: String): Boolean = parentMetaId in nextEpisodesPromptDismissed

    fun dismissNextEpisodesPrompt(parentMetaId: String) {
        nextEpisodesPromptDismissed += parentMetaId
    }

    /** Whether the episode is downloaded, downloading, or waiting in a season queue. */
    fun isEpisodeCovered(parentMetaId: String, seasonNumber: Int, episodeNumber: Int): Boolean {
        val inQueue = queueFor(parentMetaId, seasonNumber)?.episodes?.any {
            it.episodeNumber == episodeNumber && it.state in setOf(
                SeasonEpisodeState.Pending,
                SeasonEpisodeState.Queued,
                SeasonEpisodeState.Downloading,
                SeasonEpisodeState.Completed,
            )
        } == true
        if (inQueue) return true
        return DownloadsRepository.uiState.value.items.any {
            it.parentMetaId == parentMetaId && it.seasonNumber == seasonNumber &&
                it.episodeNumber == episodeNumber && it.status != DownloadStatus.Failed
        }
    }

    /**
     * Downloads [episodeNumbers] of a season with streams matched to [reference], the stream being
     * watched. Adds them to the season's queue when one is running.
     */
    fun downloadEpisodesInBackground(
        contentType: String,
        parentMetaId: String,
        parentMetaType: String,
        title: String,
        logo: String?,
        poster: String?,
        background: String?,
        seasonNumber: Int,
        currentVideoId: String,
        currentEpisodeNumber: Int,
        episodeNumbers: Set<Int>,
        reference: SeasonStreamFingerprint,
    ) {
        scope.launch {
            val existing = queueFor(parentMetaId, seasonNumber)
            if (existing != null) {
                val alreadySelected = existing.episodes
                    .filter { it.state == SeasonEpisodeState.Pending || it.state == SeasonEpisodeState.Queued }
                    .map { it.episodeNumber }
                    .toSet()
                setSelectedEpisodes(existing.id, alreadySelected + episodeNumbers)
                if (existing.status == SeasonQueueStatus.Paused) resume(existing.id)
                return@launch
            }
            val episodes = seasonEpisodes(
                parentMetaId = parentMetaId,
                parentMetaType = parentMetaType,
                seasonNumber = seasonNumber,
                firstVideoId = currentVideoId,
                firstEpisodeNumber = currentEpisodeNumber,
                firstEpisodeTitle = null,
                firstEpisodeThumbnail = null,
            ).map { episode ->
                if (episode.state != SeasonEpisodeState.Completed && episode.episodeNumber !in episodeNumbers) {
                    episode.copy(state = SeasonEpisodeState.Skipped)
                } else episode
            }
            if (episodes.none { it.state == SeasonEpisodeState.Pending }) return@launch
            val now = DownloadsClock.nowEpochMs()
            nextOrdinal += 1
            val queue = SeasonDownloadQueue(
                id = "season_${now.toString(36)}_${nextOrdinal.toString(36)}",
                contentType = contentType,
                parentMetaId = parentMetaId,
                parentMetaType = parentMetaType,
                title = title,
                logo = logo,
                poster = poster,
                background = background,
                seasonNumber = seasonNumber,
                reference = reference,
                episodes = episodes,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            )
            setQueues(_queues.value.withoutSeason(parentMetaId, seasonNumber) + queue)
            launchScan(queue.id)
        }
    }

    /** [start] outside any screen, so leaving the screen doesn't stop it; the outcome is a toast. */
    fun startInBackground(
        contentType: String,
        parentMetaId: String,
        parentMetaType: String,
        title: String,
        logo: String?,
        poster: String?,
        background: String?,
        seasonNumber: Int,
        firstEpisodeNumber: Int,
        seasonEpisodes: List<SeasonQueueEpisode>,
        selectedEpisodes: Set<Int>,
        stream: StreamItem,
    ) {
        scope.launch {
            val result = start(
                contentType, parentMetaId, parentMetaType, title, logo, poster, background,
                seasonNumber, firstEpisodeNumber, seasonEpisodes, selectedEpisodes, stream,
            )
            val message = when (result) {
                SeasonDownloadStartResult.Started -> getString(Res.string.downloads_season_started, seasonNumber)
                SeasonDownloadStartResult.AlreadyRunning -> getString(Res.string.downloads_season_already_running, seasonNumber)
                SeasonDownloadStartResult.NoEpisodes -> getString(Res.string.downloads_season_no_episodes)
                SeasonDownloadStartResult.MissingUrl -> DownloadEnqueueResult.MissingUrl.toastMessage()
                SeasonDownloadStartResult.UnsupportedFormat -> DownloadEnqueueResult.UnsupportedFormat.toastMessage()
                SeasonDownloadStartResult.ResolveFailed -> null
            }
            message?.let { NuvioToastController.show(it) }
        }
    }

    fun pause(queueId: String) {
        val queue = queue(queueId) ?: return
        cancelJobsFor(queueId, includeScan = false)
        updateQueue(queueId) { it.copy(status = SeasonQueueStatus.Paused) }
        val item = queue.currentEpisode?.downloadId?.let(DownloadsRepository::itemById)
        if (item?.status == DownloadStatus.Downloading) DownloadsRepository.pauseDownload(item.id)
    }

    /** Resumes the queue; the current episode gets a fresh set of retries. */
    fun resume(queueId: String) {
        val queue = queue(queueId) ?: return
        updateQueue(queueId) { current ->
            current.copy(
                status = SeasonQueueStatus.Running,
                episodes = current.episodes.map { episode ->
                    if (episode.state == SeasonEpisodeState.Downloading) {
                        episode.copy(attempts = 0, errorMessage = null)
                    } else episode
                },
            )
        }
        if (!queue.scanCompleted && scanJobs[queueId]?.isActive != true) launchScan(queueId)

        val current = queue.currentEpisode
        if (current != null) {
            val item = current.downloadId?.let(DownloadsRepository::itemById)
            when (item?.status) {
                DownloadStatus.Paused -> DownloadsRepository.resumeDownload(item.id)
                DownloadStatus.Failed -> launchRetry(queueId, current.videoId, delayMs = 0L)
                DownloadStatus.Downloading -> Unit
                DownloadStatus.Completed -> onItemsChanged(DownloadsRepository.uiState.value.items)
                null -> launchStart(queueId, current.videoId)
            }
        } else {
            advance(queueId)
        }
    }

    /** Stops the queue. Finished episodes stay; the one in progress carries on as a normal download. */
    fun cancel(queueId: String) {
        cancelJobsFor(queueId, includeScan = true)
        foundStreams.keys.removeAll { it.startsWith("$queueId|") }
        setQueues(_queues.value.filterNot { it.id == queueId })
    }

    /** Episodes the user can still add to or leave out of a queue. */
    fun isEditable(episode: SeasonQueueEpisode): Boolean =
        episode.downloadId == null && episode.state in setOf(
            SeasonEpisodeState.Pending,
            SeasonEpisodeState.Queued,
            SeasonEpisodeState.Skipped,
            SeasonEpisodeState.NoStream,
        )

    /** Leaves out the editable episodes not in [selectedEpisodes] and adds back the ones in it. */
    fun setSelectedEpisodes(queueId: String, selectedEpisodes: Set<Int>) {
        queue(queueId) ?: return
        var needsSearch = false
        updateQueue(queueId) { current ->
            current.copy(
                episodes = current.episodes.map { episode ->
                    if (!isEditable(episode)) return@map episode
                    val selected = episode.episodeNumber in selectedEpisodes
                    when {
                        !selected -> episode.copy(state = SeasonEpisodeState.Skipped)
                        episode.state == SeasonEpisodeState.Skipped || episode.state == SeasonEpisodeState.NoStream -> {
                            needsSearch = true
                            episode.copy(state = SeasonEpisodeState.Pending, errorMessage = null)
                        }
                        else -> episode
                    }
                },
            )
        }
        if (needsSearch) {
            updateQueue(queueId) {
                it.copy(
                    scanCompleted = false,
                    status = if (it.status == SeasonQueueStatus.Finished) SeasonQueueStatus.Running else it.status,
                )
            }
            launchScan(queueId)
        } else {
            advance(queueId)
        }
    }

    /** Searches again for episodes that had no stream or ran out of retries. */
    fun retryMissing(queueId: String) {
        queue(queueId) ?: return
        updateQueue(queueId) { current ->
            current.copy(
                status = SeasonQueueStatus.Running,
                scanCompleted = false,
                episodes = current.episodes.map { episode ->
                    when (episode.state) {
                        SeasonEpisodeState.NoStream -> episode.copy(state = SeasonEpisodeState.Pending, errorMessage = null)
                        SeasonEpisodeState.Failed -> {
                            val item = episode.downloadId?.let(DownloadsRepository::itemById)
                            episode.copy(
                                state = if (item != null) SeasonEpisodeState.Queued else SeasonEpisodeState.Pending,
                                attempts = 0,
                                errorMessage = null,
                            )
                        }
                        else -> episode
                    }
                },
            )
        }
        launchScan(queueId)
    }

    // ---------------------------------------------------------------------------------------
    // Searching
    // ---------------------------------------------------------------------------------------

    private fun launchScan(queueId: String) {
        scanJobs.remove(queueId)?.cancel()
        scanJobs[queueId] = scope.launch {
            val queue = queue(queueId) ?: return@launch
            val pending = queue.episodes.filter { it.state == SeasonEpisodeState.Pending }
            val permits = Semaphore(SEARCH_CONCURRENCY)
            coroutineScope {
                pending.map { episode ->
                    async {
                        permits.withPermit {
                            val stream = findStream(queue, episode, forceRefresh = false)
                            updateEpisode(queueId, episode.videoId) { current ->
                                if (current.state != SeasonEpisodeState.Pending) return@updateEpisode current
                                if (stream != null) {
                                    current.copy(
                                        state = SeasonEpisodeState.Queued,
                                        source = SeasonStreamMatcher.fingerprint(stream),
                                        sourceLabel = stream.streamLabel,
                                    )
                                } else {
                                    current.copy(state = SeasonEpisodeState.NoStream)
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
            updateQueue(queueId) { it.copy(scanCompleted = true) }
            queue(queueId)?.let { scanned ->
                val needed = scanned.episodes
                    .filter { it.state == SeasonEpisodeState.Queued }
                    .sumOf { it.source?.videoSize ?: 0L } + remainingActiveBytes()
                val free = DownloadsPlatformDownloader.availableBytes()
                if (free != null && needed > free) {
                    NuvioToastController.show(
                        getString(Res.string.downloads_space_not_enough, formatBytes(needed), formatBytes(free)),
                        durationMillis = 6_000L,
                    )
                }
            }
            queue(queueId)?.noStreamEpisodes?.takeIf { it.isNotEmpty() }?.let { missing ->
                NuvioToastController.show(
                    getString(
                        Res.string.downloads_season_no_stream_toast,
                        queue.seasonNumber,
                        missing.joinToString(", ") { "E${it.episodeNumber}" },
                    ),
                )
            }
            advance(queueId)
        }
    }

    /** Searches the episode's sources and keeps the closest downloadable stream. */
    private suspend fun findStream(
        queue: SeasonDownloadQueue,
        episode: SeasonQueueEpisode,
        forceRefresh: Boolean,
    ): StreamItem? {
        // After a restart the queue can run before the addons are loaded; searching then finds nothing.
        AddonRepository.initialize()
        withTimeoutOrNull(30_000L) { AddonRepository.awaitManifestsLoaded() }
        val streams = try {
            PlayerStreamsRepository.searchStreams(
                type = queue.contentType,
                videoId = episode.videoId,
                season = queue.seasonNumber,
                episode = episode.episodeNumber,
                parentMetaId = queue.parentMetaId,
                forceRefresh = forceRefresh,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            log.w(error) { "Stream search failed for ${episode.videoId}" }
            emptyList()
        }
        val picked = SeasonStreamMatcher.pickClosest(
            reference = episode.source ?: queue.reference,
            streams = streams,
            isDownloadable = ::isDownloadable,
        )
        val key = streamKey(queue.id, episode.videoId)
        if (picked != null) foundStreams[key] = picked else foundStreams.remove(key)
        return picked
    }

    /** Bytes still to come for downloads in progress or paused. */
    private fun remainingActiveBytes(): Long =
        DownloadsRepository.uiState.value.items
            .filter { it.status == DownloadStatus.Downloading || it.status == DownloadStatus.Paused }
            .sumOf { item -> item.totalBytes?.let { (it - item.downloadedBytes).coerceAtLeast(0L) } ?: 0L }

    /** False only when the stream's size is known and it won't fit, keeping a little room spare. */
    private fun hasRoomFor(stream: StreamItem): Boolean {
        val size = SeasonStreamMatcher.fingerprint(stream).videoSize ?: return true
        val free = DownloadsPlatformDownloader.availableBytes() ?: return true
        return size + remainingActiveBytes() + SPACE_MARGIN_BYTES <= free
    }

    /** What a season download of [episodeCount] episodes like [stream] would need, for the picker. */
    fun spaceEstimate(stream: StreamItem, episodeCount: Int): SeasonSpaceEstimate {
        val size = SeasonStreamMatcher.fingerprint(stream).videoSize
        return SeasonSpaceEstimate(
            neededBytes = size?.let { it * episodeCount + remainingActiveBytes() },
            freeBytes = DownloadsPlatformDownloader.availableBytes(),
        )
    }

    private fun isDownloadable(stream: StreamItem): Boolean =
        stream.playableDirectUrl?.isSupportedDownloadUrl() == true ||
            DirectDebridPlaybackResolver.shouldResolveToPlayableStream(stream)

    // ---------------------------------------------------------------------------------------
    // Downloading
    // ---------------------------------------------------------------------------------------

    private fun advance(queueId: String) {
        val queue = queue(queueId) ?: return
        if (queue.status != SeasonQueueStatus.Running || !queue.scanCompleted) return
        if (queue.currentEpisode != null || startJobs[queueId]?.isActive == true) return
        val next = queue.episodes.firstOrNull { it.state == SeasonEpisodeState.Queued }
        if (next == null) {
            if (queue.episodes.none { it.state == SeasonEpisodeState.Pending }) {
                updateQueue(queueId) { it.copy(status = SeasonQueueStatus.Finished) }
            }
            return
        }
        updateEpisode(queueId, next.videoId) { it.copy(state = SeasonEpisodeState.Downloading) }
        launchStart(queueId, next.videoId)
    }

    /** Starts (or takes over) the download of an episode already marked as downloading. */
    private fun launchStart(queueId: String, videoId: String) {
        startJobs.remove(queueId)?.cancel()
        startJobs[queueId] = scope.launch {
            val queue = queue(queueId) ?: return@launch
            val episode = queue.episodes.firstOrNull { it.videoId == videoId } ?: return@launch
            val stream = foundStreams[streamKey(queueId, videoId)]
                ?: findStream(queue, episode, forceRefresh = false)
            if (stream == null) {
                updateEpisode(queueId, videoId) { it.copy(state = SeasonEpisodeState.NoStream, downloadId = null) }
                startJobs.remove(queueId)
                advance(queueId)
                return@launch
            }
            if (!hasRoomFor(stream)) {
                val free = DownloadsPlatformDownloader.availableBytes() ?: 0L
                val size = SeasonStreamMatcher.fingerprint(stream).videoSize ?: 0L
                startJobs.remove(queueId)
                updateQueue(queueId) { it.copy(status = SeasonQueueStatus.Paused) }
                updateEpisode(queueId, videoId) { it.copy(errorMessage = "Not enough storage") }
                NuvioToastController.show(
                    getString(
                        Res.string.downloads_space_paused,
                        queue.seasonNumber,
                        episode.episodeNumber,
                        formatBytes(size),
                        formatBytes((free - remainingActiveBytes()).coerceAtLeast(0L)),
                    ),
                    durationMillis = 6_000L,
                )
                return@launch
            }
            val resolved = resolve(stream, queue.seasonNumber, episode.episodeNumber, forceRefresh = false)
            if (resolved == null) {
                startJobs.remove(queueId)
                registerFailure(queueId, videoId, "Could not get a download link")
                return@launch
            }
            val currentQueue = queue(queueId) ?: return@launch
            if (currentQueue.status != SeasonQueueStatus.Running) return@launch
            val currentEpisode = currentQueue.episodes.firstOrNull { it.videoId == videoId } ?: return@launch
            when (val started = startEpisodeDownload(currentQueue, currentEpisode, resolved)) {
                is EpisodeStart.Started -> {
                    startJobs.remove(queueId)
                    updateEpisode(queueId, videoId) {
                        it.copy(
                            state = SeasonEpisodeState.Downloading,
                            downloadId = started.downloadId,
                            source = SeasonStreamMatcher.fingerprint(stream),
                            sourceLabel = stream.streamLabel,
                        )
                    }
                }
                else -> {
                    startJobs.remove(queueId)
                    registerFailure(queueId, videoId, "The stream can't be downloaded")
                }
            }
        }
    }

    private sealed interface EpisodeStart {
        data class Started(val downloadId: String) : EpisodeStart
        data object MissingUrl : EpisodeStart
        data object UnsupportedFormat : EpisodeStart
    }

    /** Enqueues [stream] for the episode, or points an unfinished download of it at [stream]. */
    private fun startEpisodeDownload(
        queue: SeasonDownloadQueue,
        episode: SeasonQueueEpisode,
        stream: StreamItem,
    ): EpisodeStart {
        DownloadsRepository.findUnfinishedEpisode(queue.parentMetaId, queue.seasonNumber, episode.episodeNumber)
            ?.let { existing ->
                when (existing.status) {
                    DownloadStatus.Downloading -> return EpisodeStart.Started(existing.id)
                    else -> if (DownloadsRepository.resumeWithSource(existing.id, stream)) {
                        return EpisodeStart.Started(existing.id)
                    }
                }
            }
        val (result, item) = DownloadsRepository.enqueueStream(
            contentType = queue.contentType,
            videoId = episode.videoId,
            parentMetaId = queue.parentMetaId,
            parentMetaType = queue.parentMetaType,
            title = queue.title,
            logo = queue.logo,
            poster = queue.poster,
            background = queue.background,
            seasonNumber = queue.seasonNumber,
            episodeNumber = episode.episodeNumber,
            episodeTitle = episode.title,
            episodeThumbnail = episode.thumbnail,
            stream = stream,
        )
        return when {
            item != null -> EpisodeStart.Started(item.id)
            result == DownloadEnqueueResult.UnsupportedFormat -> EpisodeStart.UnsupportedFormat
            else -> EpisodeStart.MissingUrl
        }
    }

    private suspend fun resolve(stream: StreamItem, season: Int, episode: Int, forceRefresh: Boolean): StreamItem? =
        when (val result = DirectDebridPlaybackResolver.resolveToPlayableStream(stream, season, episode, forceRefresh)) {
            is DirectDebridPlayableResult.Success -> result.stream.takeIf { it.playableDirectUrl != null }
            else -> null
        }

    // ---------------------------------------------------------------------------------------
    // Watching downloads
    // ---------------------------------------------------------------------------------------

    private fun onItemsChanged(items: List<DownloadItem>) {
        val byId = items.associateBy { it.id }
        _queues.value.forEach { queue ->
            if (queue.status == SeasonQueueStatus.Finished) return@forEach
            val current = queue.currentEpisode ?: return@forEach
            val downloadId = current.downloadId ?: return@forEach
            val retryKey = streamKey(queue.id, current.videoId)
            val item = byId[downloadId]
            when (item?.status) {
                null -> {
                    // Deleted by the user: leave the episode out and go on.
                    retryJobs.remove(retryKey)?.cancel()
                    updateEpisode(queue.id, current.videoId) {
                        it.copy(state = SeasonEpisodeState.Skipped, downloadId = null)
                    }
                    advance(queue.id)
                }
                DownloadStatus.Completed -> {
                    retryJobs.remove(retryKey)?.cancel()
                    updateEpisode(queue.id, current.videoId) {
                        it.copy(state = SeasonEpisodeState.Completed, errorMessage = null)
                    }
                    advance(queue.id)
                }
                DownloadStatus.Failed -> {
                    if (queue.status == SeasonQueueStatus.Running && retryJobs[retryKey]?.isActive != true &&
                        startJobs[queue.id]?.isActive != true
                    ) {
                        registerFailure(queue.id, current.videoId, item.errorMessage)
                    }
                }
                DownloadStatus.Paused -> {
                    // Paused from its own row, a notification or "Pause all": the queue waits with it.
                    if (queue.status == SeasonQueueStatus.Running && retryJobs[retryKey]?.isActive != true &&
                        startJobs[queue.id]?.isActive != true
                    ) {
                        updateQueue(queue.id) { it.copy(status = SeasonQueueStatus.Paused) }
                    }
                }
                DownloadStatus.Downloading -> {
                    if (queue.status == SeasonQueueStatus.Paused) {
                        updateQueue(queue.id) { it.copy(status = SeasonQueueStatus.Running) }
                    }
                }
            }
        }
    }

    private fun registerFailure(queueId: String, videoId: String, message: String?) {
        val queue = queue(queueId) ?: return
        val episode = queue.episodes.firstOrNull { it.videoId == videoId } ?: return
        val attempts = episode.attempts + 1
        if (attempts >= MAX_ATTEMPTS) {
            updateEpisode(queueId, videoId) {
                it.copy(state = SeasonEpisodeState.Failed, attempts = attempts, errorMessage = message)
            }
            scope.launch {
                NuvioToastController.show(
                    getString(Res.string.downloads_season_retry_exhausted, queue.seasonNumber, episode.episodeNumber),
                )
            }
            advance(queueId)
            return
        }
        updateEpisode(queueId, videoId) { it.copy(attempts = attempts, errorMessage = message) }
        launchRetry(queueId, videoId, RETRY_DELAYS_MS[(attempts - 1).coerceIn(0, RETRY_DELAYS_MS.lastIndex)])
    }

    /** After [delayMs], searches the episode again for a fresh link and restarts its download. */
    private fun launchRetry(queueId: String, videoId: String, delayMs: Long) {
        val key = streamKey(queueId, videoId)
        retryJobs.remove(key)?.cancel()
        retryJobs[key] = scope.launch {
            delay(delayMs)
            val queue = queue(queueId)?.takeIf { it.status == SeasonQueueStatus.Running } ?: return@launch
            val episode = queue.episodes.firstOrNull { it.videoId == videoId } ?: return@launch
            val stream = findStream(queue, episode, forceRefresh = true)
                ?.let { resolve(it, queue.seasonNumber, episode.episodeNumber, forceRefresh = true) }
            retryJobs.remove(key)
            if (queue(queueId)?.status != SeasonQueueStatus.Running) return@launch
            if (stream == null) {
                registerFailure(queueId, videoId, "No working link found")
                return@launch
            }
            val downloadId = episode.downloadId
            val restarted = if (downloadId != null && DownloadsRepository.itemById(downloadId) != null) {
                DownloadsRepository.resumeWithSource(downloadId, stream)
            } else {
                when (val started = startEpisodeDownload(queue, episode, stream)) {
                    is EpisodeStart.Started -> {
                        updateEpisode(queueId, videoId) { it.copy(downloadId = started.downloadId) }
                        true
                    }
                    else -> false
                }
            }
            if (restarted) {
                updateEpisode(queueId, videoId) {
                    it.copy(source = SeasonStreamMatcher.fingerprint(stream), sourceLabel = stream.streamLabel)
                }
            } else {
                registerFailure(queueId, videoId, "The download could not restart")
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------------------------

    private fun queue(queueId: String): SeasonDownloadQueue? = _queues.value.firstOrNull { it.id == queueId }

    private fun updateQueue(queueId: String, transform: (SeasonDownloadQueue) -> SeasonDownloadQueue) {
        var changed = false
        val updated = _queues.value.map { queue ->
            if (queue.id != queueId) return@map queue
            val next = transform(queue)
            if (next != queue) changed = true
            next.copy(updatedAtEpochMs = DownloadsClock.nowEpochMs())
        }
        if (changed) setQueues(updated)
    }

    private fun updateEpisode(queueId: String, videoId: String, transform: (SeasonQueueEpisode) -> SeasonQueueEpisode) {
        updateQueue(queueId) { it.withEpisode(videoId, transform) }
    }

    private fun SeasonDownloadQueue.withEpisode(
        videoId: String,
        transform: (SeasonQueueEpisode) -> SeasonQueueEpisode,
    ): SeasonDownloadQueue = copy(episodes = episodes.map { if (it.videoId == videoId) transform(it) else it })

    private fun setQueues(queues: List<SeasonDownloadQueue>) {
        _queues.value = queues
        DownloadsStorage.saveSeasonQueuesPayload(json.encodeToString(StoredSeasonQueues.serializer(), StoredSeasonQueues(queues)))
    }

    private fun cancelJobsFor(queueId: String, includeScan: Boolean) {
        if (includeScan) scanJobs.remove(queueId)?.cancel()
        startJobs.remove(queueId)?.cancel()
        retryJobs.keys.filter { it.startsWith("$queueId|") }.forEach { retryJobs.remove(it)?.cancel() }
    }

    private fun cancelAllJobs() {
        (scanJobs.values + startJobs.values + retryJobs.values).forEach(Job::cancel)
        scanJobs.clear()
        startJobs.clear()
        retryJobs.clear()
    }

    private fun streamKey(queueId: String, videoId: String) = "$queueId|$videoId"
}

@Serializable
private data class StoredSeasonQueues(
    val queues: List<SeasonDownloadQueue> = emptyList(),
)

/** Drops an earlier (finished) queue of the same season, so a new one replaces its card. */
private fun List<SeasonDownloadQueue>.withoutSeason(parentMetaId: String, seasonNumber: Int) =
    filterNot { it.parentMetaId == parentMetaId && it.seasonNumber == seasonNumber }

data class SeasonSpaceEstimate(
    val neededBytes: Long?,
    val freeBytes: Long?,
) {
    val isShort: Boolean
        get() = neededBytes != null && freeBytes != null && neededBytes > freeBytes
}
