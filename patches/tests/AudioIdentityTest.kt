package com.maxrave.data.repository

import com.maxrave.domain.data.entities.NewFormatEntity
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class AudioIdentityTest {
    private val saved = NewFormatEntity(
        videoId = "test", itag = 251, mimeType = "audio/webm", codecs = "opus",
        bitrate = 128000, sampleRate = 48000, contentLength = 45678L, loudnessDb = null,
        lengthSeconds = 3, playbackTrackingVideostatsPlaybackUrl = null,
        playbackTrackingAtrUrl = null, playbackTrackingVideostatsWatchtimeUrl = null,
        cpn = null, audioUrl = "https://a.invalid/music?lmt=7",
    )
    private fun eligible(
        tag: Int = 251, size: Long? = 45678L, codec: String = "opus", rate: Int = 48000,
        id: String = "test", revision: String = "7",
    ) = saved.matchesContinuation(id, tag, size, "audio/webm; codecs=\"$codec\"", rate, "https://b.invalid/audio?lmt=$revision")
    @Test fun sameRepresentationCanMove() = assertTrue(eligible())
    @Test fun differentRepresentationsCannotMix() {
        assertFalse(eligible(tag = 140))
        assertFalse(eligible(tag = 250))
        assertFalse(eligible(size = null))
        assertFalse(eligible(size = 45677L))
        assertFalse(eligible(codec = "vorbis"))
        assertFalse(eligible(rate = 44100))
        assertFalse(eligible(id = "another"))
        assertFalse(eligible(revision = "8"))
    }

    @Test fun newPeriodOnlyUsesMatchingTrackAndAac() {
        fun accept(key: String = "test", tag: Int = 140, length: Long? = 567L, url: String? = "https://a.invalid/music") =
            saved.canRecoverWithAac(key, tag, length, "audio/mp4; codecs=\"mp4a.40.2\"", url)
        assertTrue(accept())
        assertFalse(accept(key = "other"))
        assertFalse(accept(tag = 251))
        assertFalse(accept(length = null))
        assertFalse(accept(url = null))
        assertFalse(saved.copy(itag = 140).canRecoverWithAac("test", 140, 123, "audio/mp4; codecs=mp4a", "https://a.invalid/music"))
    }
}
