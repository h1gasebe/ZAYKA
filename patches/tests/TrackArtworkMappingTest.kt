package com.maxrave.data.mapping

import com.maxrave.domain.extension.toGenericMediaItem
import com.maxrave.domain.utils.toSongEntity
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.VideoItem
import kotlin.test.Test
import kotlin.test.assertEquals

class TrackArtworkMappingTest {
    private val id = "Ab12_CD-345"
    private val single = "https://lh3.googleusercontent.com/cover=w544-h544?test=1"
    private val fallback = "https://i.ytimg.com/vi/$id/hqdefault.jpg"

    @Test
    fun songAndVideoWithOnlyTheSingularThumbnailRetainIt() {
        val song = SongItem(id = id, title = "test", artists = emptyList(), thumbnail = single)
        val video = VideoItem(id = id, title = "test", artists = emptyList(), thumbnail = single)
        listOf(song.toTrack(), video.toTrack()).forEach {
            assertEquals(single, it.thumbnails?.single()?.url)
            assertEquals(single, it.toSongEntity().thumbnails)
            assertEquals(single, it.toGenericMediaItem().metadata.artworkUri)
        }
    }

    @Test
    fun invalidRemoteThumbnailsUseVideoIdWithoutRewritingLocalIds() {
        for (invalid in listOf("", " ", "null", "http://i.ytimg.com/vi/null/maxresdefault.jpg")) {
            val song = SongItem(id = id, title = "test", artists = emptyList(), thumbnail = invalid)
            assertEquals(fallback, song.toTrack().toSongEntity().thumbnails)
            assertEquals(null, song.copy(id = "local:file").toTrack().toGenericMediaItem().metadata.artworkUri)
        }
    }
}
