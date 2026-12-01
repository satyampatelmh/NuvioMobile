package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SeasonStreamMatcherTest {
    private fun torrentio(
        name: String,
        title: String,
        bingeGroup: String? = null,
        url: String? = "https://torrentio.example/resolve/torbox/key/hash/null/0/file.mkv",
        size: Long? = null,
    ) = StreamItem(
        name = name,
        title = title,
        url = url,
        addonName = "Torrentio",
        addonId = "addon:torrentio:https://torrentio.example/manifest.json",
        behaviorHints = StreamBehaviorHints(bingeGroup = bingeGroup, videoSize = size),
    )

    private val reference = SeasonStreamMatcher.fingerprint(
        torrentio(
            name = "Torrentio\n1080p",
            title = "Show.S01E01.1080p.WEB-DL.DDP5.1.H.264-NTb.mkv\n👤 40 💾 2.1 GB",
            bingeGroup = "torrentio|1080p|WEB-DL|NTb",
            size = 2_100_000_000,
        ),
    )

    @Test
    fun prefersSameBingeGroup() {
        val other = torrentio("Torrentio\n2160p", "Show.S01E02.2160p.WEB-DL.DV.HEVC-FLUX.mkv", "torrentio|2160p|FLUX")
        val same = torrentio("Torrentio\n1080p", "Show.S01E02.1080p.WEB-DL.DDP5.1.H.264-NTb.mkv", "torrentio|1080p|WEB-DL|NTb")
        assertEquals(same, SeasonStreamMatcher.pickClosest(reference, listOf(other, same)) { true })
    }

    @Test
    fun fallsBackToSameQualityAndGroup() {
        val fourK = torrentio("Torrentio\n2160p", "Show.S01E02.2160p.WEB-DL.DV.HEVC-FLUX.mkv")
        val hd720 = torrentio("Torrentio\n720p", "Show.S01E02.720p.WEB-DL.H.264-NTb.mkv")
        val hd1080 = torrentio("Torrentio\n1080p", "Show.S01E02.1080p.WEB-DL.H.264-NTb.mkv")
        assertEquals(hd1080, SeasonStreamMatcher.pickClosest(reference, listOf(fourK, hd720, hd1080)) { true })
    }

    @Test
    fun skipsStreamsThatCannotBeDownloaded() {
        val magnetOnly = torrentio("Torrentio\n1080p", "Show.S01E02.1080p.WEB-DL.H.264-NTb.mkv", url = null)
        assertNull(SeasonStreamMatcher.pickClosest(reference, listOf(magnetOnly)) { it.url != null })
    }

    @Test
    fun readsReleaseGroupAndTraits() {
        assertEquals("NTb", SeasonStreamMatcher.releaseGroupOf("Show.S01E01.1080p.WEB-DL.H.264-NTb.mkv"))
        assertNull(SeasonStreamMatcher.releaseGroupOf("Show S01E01 1080p"))
        val traits = SeasonStreamMatcher.traitsOf(reference)
        assertEquals("1080p", traits.resolution)
        assertEquals("webdl", traits.source)
        assertEquals("avc", traits.codec)
    }
}
