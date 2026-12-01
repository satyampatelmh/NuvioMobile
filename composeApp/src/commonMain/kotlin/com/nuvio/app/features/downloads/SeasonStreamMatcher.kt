package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamDebridCacheState
import com.nuvio.app.features.streams.StreamItem
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Picks, for another episode, the stream closest to the one the user chose: the same addon
 * release line (Stremio's `bingeGroup`), then the same quality, release group, source and codec.
 */
internal object SeasonStreamMatcher {

    fun fingerprint(stream: StreamItem): SeasonStreamFingerprint {
        val filename = stream.behaviorHints.filename
            ?: stream.clientResolve?.filename
            ?: stream.clientResolve?.stream?.raw?.filename
        return SeasonStreamFingerprint(
            addonId = stream.addonId,
            addonName = stream.addonName,
            name = stream.name,
            title = stream.title,
            description = stream.description,
            filename = filename,
            bingeGroup = stream.behaviorHints.bingeGroup?.trim()?.takeIf { it.isNotEmpty() },
            infoHash = stream.p2pInfoHash?.lowercase(),
            videoSize = stream.behaviorHints.videoSize ?: stream.clientResolve?.stream?.raw?.size,
            releaseGroup = stream.clientResolve?.stream?.raw?.parsed?.group?.trim()?.takeIf { it.isNotEmpty() }
                ?: releaseGroupOf(filename)
                ?: releaseGroupOf(firstLine(stream.title))
                ?: releaseGroupOf(firstLine(stream.description)),
        )
    }

    /** What a finished or running download was made from, when the stream itself is gone. */
    fun fingerprint(item: DownloadItem): SeasonStreamFingerprint = SeasonStreamFingerprint(
        addonId = item.providerAddonId.orEmpty(),
        addonName = item.providerName,
        name = item.streamTitle,
        description = item.streamSubtitle,
        videoSize = item.totalBytes,
        releaseGroup = releaseGroupOf(firstLine(item.streamSubtitle)) ?: releaseGroupOf(firstLine(item.streamTitle)),
    )

    /** The best downloadable stream, or null when none is. Earlier streams win ties (addon order). */
    fun pickClosest(
        reference: SeasonStreamFingerprint,
        streams: List<StreamItem>,
        isDownloadable: (StreamItem) -> Boolean,
    ): StreamItem? {
        var best: StreamItem? = null
        var bestScore = Int.MIN_VALUE
        for (stream in streams) {
            if (!isDownloadable(stream)) continue
            val score = score(reference, stream)
            if (score > bestScore) {
                best = stream
                bestScore = score
            }
        }
        return best
    }

    fun score(reference: SeasonStreamFingerprint, stream: StreamItem): Int {
        val candidate = fingerprint(stream)
        val refTraits = traitsOf(reference)
        val candidateTraits = traitsOf(candidate)
        var score = 0

        if (reference.bingeGroup != null && reference.bingeGroup == candidate.bingeGroup) score += 100
        if (reference.infoHash != null && reference.infoHash == candidate.infoHash) score += 60
        if (reference.addonId == candidate.addonId) score += 30

        val refRes = refTraits.resolution
        val candidateRes = candidateTraits.resolution
        if (refRes != null && candidateRes != null) {
            score += if (refRes == candidateRes) 40 else -10 * abs(rank(refRes) - rank(candidateRes))
        }
        if (reference.releaseGroup != null &&
            reference.releaseGroup.equals(candidate.releaseGroup, ignoreCase = true)
        ) score += 25
        if (refTraits.source != null && refTraits.source == candidateTraits.source) score += 15
        if (refTraits.codec != null && refTraits.codec == candidateTraits.codec) score += 10
        if (refTraits.hdr == candidateTraits.hdr) score += if (refTraits.hdr.isEmpty()) 2 else 8

        // Instantly downloadable sources first; a torrent the debrid service doesn't have can't start.
        when {
            stream.playableDirectUrl != null || stream.isDirectDebridStream -> score += 20
            stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED -> score += 20
            stream.debridCacheStatus?.state == StreamDebridCacheState.NOT_CACHED -> score -= 50
        }

        val refSize = reference.videoSize
        val candidateSize = candidate.videoSize
        if (refSize != null && candidateSize != null && refSize > 0 && candidateSize > 0) {
            score += (10.0 * min(refSize, candidateSize) / max(refSize, candidateSize)).roundToInt()
        }
        return score
    }

    internal data class Traits(
        val resolution: String?,
        val source: String?,
        val codec: String?,
        val hdr: Set<String>,
    )

    internal fun traitsOf(fingerprint: SeasonStreamFingerprint): Traits {
        val text = listOfNotNull(fingerprint.name, fingerprint.title, fingerprint.description, fingerprint.filename)
            .joinToString(" ")
            .lowercase()
        val resolution = when {
            Regex("""\b(2160p|4k|uhd)\b""").containsMatchIn(text) -> "2160p"
            Regex("""\b1440p\b""").containsMatchIn(text) -> "1440p"
            Regex("""\b1080[pi]\b""").containsMatchIn(text) -> "1080p"
            Regex("""\b720p\b""").containsMatchIn(text) -> "720p"
            Regex("""\b(576p|480p|sd)\b""").containsMatchIn(text) -> "480p"
            else -> null
        }
        val source = when {
            "remux" in text -> "remux"
            Regex("""\b(blu-?ray|bdrip|brrip|bdremux)\b""").containsMatchIn(text) -> "bluray"
            Regex("""\bweb-?dl\b""").containsMatchIn(text) -> "webdl"
            Regex("""\bwebrip\b""").containsMatchIn(text) -> "webrip"
            Regex("""\bweb\b""").containsMatchIn(text) -> "webdl"
            Regex("""\bhdtv\b""").containsMatchIn(text) -> "hdtv"
            else -> null
        }
        val codec = when {
            Regex("""\b(x265|h\.?265|hevc)\b""").containsMatchIn(text) -> "hevc"
            Regex("""\bav1\b""").containsMatchIn(text) -> "av1"
            Regex("""\b(x264|h\.?264|avc)\b""").containsMatchIn(text) -> "avc"
            else -> null
        }
        val hdr = buildSet {
            if (Regex("""\b(dv|dovi|dolby[ .]?vision)\b""").containsMatchIn(text)) add("dv")
            if (Regex("""\bhdr10(\+|plus)""").containsMatchIn(text)) add("hdr10+")
            else if (Regex("""\bhdr(10)?\b""").containsMatchIn(text)) add("hdr")
        }
        return Traits(resolution, source, codec, hdr)
    }

    private fun rank(resolution: String): Int = when (resolution) {
        "2160p" -> 4
        "1440p" -> 3
        "1080p" -> 2
        "720p" -> 1
        else -> 0
    }

    private fun firstLine(text: String?): String? =
        text?.lineSequence()?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    /** "Show.S01E02.1080p.WEB.h264-GROUP.mkv" → "GROUP". */
    internal fun releaseGroupOf(name: String?): String? {
        val trimmed = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val withoutExtension = trimmed.replace(Regex("""\.(mkv|mp4|avi|m4v|ts|webm)$""", RegexOption.IGNORE_CASE), "")
        val match = Regex("""-([A-Za-z0-9]{2,20})(\[[^\]]*])?$""").find(withoutExtension) ?: return null
        return match.groupValues[1].takeUnless { it.all(Char::isDigit) }
    }
}
