package com.maxrave.media3.service.mediasourcefactory

import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Player
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.maxrave.domain.data.player.GenericMediaItem
import com.maxrave.domain.data.player.GenericMediaMetadata
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.extension.plusSeconds
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.media3.exoplayer.CrossfadeExoPlayerAdapter
import com.maxrave.media3.waveform.WaveformReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.flowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.extension.toGenericMediaItem
import com.maxrave.domain.repository.TrackUnavailable
import com.maxrave.domain.utils.toSongEntity
import com.maxrave.media3.exoplayer.AutomaticAdvance
import com.maxrave.media3.extension.toMediaItem
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Only for the 44.1 kHz PCM switch fixture. ShadowAudioTrack normally reports
// ALL bytes written as already played, even for a paused preload. Bound the head
// by elapsed playback time without blocking writes on the Media3 playback thread.
@Implements(android.media.AudioTrack::class)
class ClockedPcmTrack : ShadowAudioTrack() {
    @Volatile private var startMs: Long? = null

    @Implementation
    override fun play() {
        super.play()
        if (startMs == null) startMs = android.os.SystemClock.elapsedRealtime()
    }

    @Implementation
    override fun getPlaybackHeadPosition(): Int {
        val start = startMs ?: return 0
        val frames = (android.os.SystemClock.elapsedRealtime() - start) * 44100 / 1000
        return minOf(super.getPlaybackHeadPosition(), frames.toInt())
    }

    @Implementation
    override fun flush() {
        startMs = null
        super.flush()
    }
}

/** Real TCP on loopback. No YouTube credentials, live service, device or VPN required. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaOpenIntegrationTest {
    private val policy = LiveStreamAwareLoadErrorHandlingPolicy()
    private val client = OkHttpClient.Builder().retryOnConnectionFailure(false)
        .readTimeout(PlaybackNetworkPolicy.READ_MS, TimeUnit.MILLISECONDS).build()

    private fun exercise(status: Int?, sent: Int = 0) {
        val loop = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loop).use { server ->
            val spec = DataSpec.Builder().setUri("http://127.0.0.1:${server.localPort}/music")
                .setLength(32768L).build()
            var gotRange = false
            var closed = false
            val peer = thread(isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 14000
                    val input = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.equals("Range: bytes=0-32767", true)) gotRange = true
                    }
                    val out = socket.getOutputStream()
                    if (status != null) {
                        if (status == 206) {
                            out.write(("HTTP/1.1 206 Partial Content\r\n" +
                                "Content-Length: 32768\r\nContent-Range: bytes 0-32767/32768\r\n\r\n").toByteArray())
                            out.write(ByteArray(sent) { 42 })
                        } else {
                            out.write("HTTP/1.1 $status Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                        out.flush()
                    }
                    closed = try { input.read() == -1 } catch (_: java.net.SocketException) { true }
                }
            }
            val source = OkHttpDataSource.Factory(client).createDataSource()
            var loaded = 0
            val start = System.nanoTime()
            try {
                source.open(spec)
                val buf = ByteArray(4096)
                while (true) {
                    val n = source.read(buf, 0, buf.size)
                    if (n < 0) break
                    loaded += n
                }
                assertEquals(32768, loaded)
                assertEquals(sent, loaded)
            } catch (error: HttpDataSource.HttpDataSourceException) {
                val duration = (System.nanoTime() - start) / 1000000
                val event = LoadEventInfo(1L, spec, spec.uri, emptyMap(), duration, duration, loaded.toLong())
                fun retry(count: Int) = policy.getRetryDelayMsFor(
                    LoadErrorInfo(event, MediaLoadData(C.DATA_TYPE_MEDIA), error, count),
                )
                val open = error.type == HttpDataSource.HttpDataSourceException.TYPE_OPEN
                assertEquals(status != 206, open)
                assertEquals(sent, loaded)
                if (status == null || status == 206) {
                    assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is SocketTimeoutException })
                    assertTrue(duration >= 7900)
                } else {
                    assertEquals(status, (error as HttpDataSource.InvalidResponseCodeException).responseCode)
                }
                val first = retry(1)
                val previous = PlaybackNetworkPolicy.retryDelay(error, status?.takeUnless { it == 206 }, 1, true)
                println("MEDIA_TEST code=$status open=$open loaded=$loaded ms=$duration previous=$previous retry=$first")
                if (status == null) assertEquals(350L, previous)
                assertEquals(if (status == 206 || status == 503) 350L else C.TIME_UNSET, first)
                val url = spec.uri.toString()
                // A fast 503 still gets exactly one retry. If it also fails, the next
                // explicit open must discard that URL instead of repeating it forever.
                if (status == 503) assertFalse(PlaybackNetworkPolicy.refreshStalled(url, 0, false))
                assertEquals(C.TIME_UNSET, retry(2))
                assertEquals(status == null || status == 503, PlaybackNetworkPolicy.refreshStalled(url, 0, false))
                assertFalse(PlaybackNetworkPolicy.refreshStalled(url, 0, false))
            } finally {
                source.close()
                client.connectionPool.evictAll()
                peer.join(2500)
            }
            assertTrue(gotRange)
            assertTrue("socket not closed", closed)
        }
    }

    @Test fun trackArtworkSurvivesAllThreeConversions() {
        val id = "Ab12_CD-345"
        val base = "https://i.ytimg.com/vi/$id/"
        val hq = base + "hqdefault.jpg"
        val sd = base + "sddefault.jpg"
        fun check(images: List<Thumbnail>?, expected: String) {
            val track = Track(
                album = null, artists = emptyList(), duration = "216", durationSeconds = 216,
                isAvailable = true, isExplicit = false, likeStatus = null, thumbnails = images,
                title = "test", videoId = id, videoType = null, category = null, feedbackTokens = null, resultType = null,
            )
            assertEquals(expected, track.toSongEntity().thumbnails)
            assertEquals(expected, track.toGenericMediaItem().metadata.artworkUri)
            assertEquals(expected, track.toMediaItem().mediaMetadata.artworkUri.toString())
        }
        check(emptyList(), hq)
        check(null, hq)
        check(listOf(Thumbnail(360, sd, 480)), sd)
        check(listOf(Thumbnail(360, sd, 480), Thumbnail(0, " ", 0)), sd)
    }

    @Test fun media3KeepsExplicitRefusalSeparateFromTransportErrors() {
        val advance = AutomaticAdvance()
        advance.begin("a", "b")
        fun failure(e: java.io.IOException) =
            androidx.media3.exoplayer.ExoPlaybackException.createForSource(
                e, androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            )
        assertNull(advance.skip(failure(SocketTimeoutException()), "b", "c"))
        val refused = ResolutionFailed(TrackUnavailable("LOGIN_REQUIRED"))
        assertEquals(-1L, PlaybackNetworkPolicy.retryDelay(refused, null, 1, false))
        assertEquals("LOGIN_REQUIRED", advance.skip(failure(refused), "b", "c"))
        assertNull(advance.skip(failure(refused), "c", "a"))
    }

    /** Inject only the outgoing EOF. The next source actually fails on ExoPlayer's loader
     * thread and the unmodified adapter, player listener and Media3 policy must handle it. */
    @Test fun refusedAutomaticEntryStartsFollowingItem() = repeat(10) { runQueue(true, true, 2) }

    @Test fun manualSelectionNeverSkips() = runQueue(false, true, 1)

    @Test fun twoStalledAudioOpensAdvanceOnce() = runQueue(true, false, 2, playable = true, stalled = true)
    @Test fun manuallySelectedStalledTrackIsKept() = runQueue(false, false, 1, stalled = true)
    @Test fun ordinaryNetworkErrorNeverSkips() = runQueue(true, false, 1)

    @Test fun availablePcmAfterRefusalReachesPlayback() = runQueue(true, true, 2, playable = true)

    private fun pcmWave(seconds: Int = 2, level: Int = 512): ByteArray {
        val rate = 44100
        val samples = rate * seconds
        val size = samples * 2
        return java.nio.ByteBuffer.allocate(44 + size).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(size + 36)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(rate)
            putInt(rate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(size)
            repeat(samples) { putShort((if (it % 100 < 50) level else -level).toShort()) }
        }.array()
    }

    private inline fun <reified T> stub(crossinline call: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            call(method.name)
        } as T

    private fun runQueue(automatic: Boolean, unavailable: Boolean, expected: Int, playable: Boolean = false, stalled: Boolean = false) {
        val app = RuntimeEnvironment.getApplication()
        val settings = stub<DataStoreManager> { getter ->
            if (getter == "getCrossfadeDuration") flowOf(0) else flowOf("FALSE")
        }
        val repository = stub<StreamRepository> { null }
        val opened = ConcurrentLinkedQueue<String>()
        val bytes = if (playable) pcmWave() else byteArrayOf(0)
        val source = ResolvingDataSource.Factory(DataSource.Factory { ByteArrayDataSource(bytes) }) { spec ->
            val id = spec.key ?: spec.uri.lastPathSegment
            opened.add(id.orEmpty())
            if (id == "second" && stalled) throw AudioOpenExhausted(AudioHeaderTimeout(), AudioHeaderTimeout())
            if (id == "second" && unavailable) throw ResolutionFailed(TrackUnavailable("LOGIN_REQUIRED"))
            if (id == "third" && playable) spec else throw ResolutionFailed()
        }
        val base = DefaultMediaSourceFactory(source).apply { setLoadErrorHandlingPolicy(LiveStreamAwareLoadErrorHandlingPolicy()) }
        val factory = MergingMediaSourceFactory(base, base, settings, app, stub<Cache> { null })
        val adapter = CrossfadeExoPlayerAdapter(
            app, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), settings,
            factory, AudioAttributes.DEFAULT, repository, WaveformReader(app, source, repository),
        )
        val klass = adapter.javaClass
        fun field(name: String) = klass.getDeclaredField(name).apply { isAccessible = true }
        val main = shadowOf(Looper.getMainLooper())
        try {
            // A speculative open of the third entry must not count as a transition.
            field("precacheEnabled").setBoolean(adapter, false)
            listOf("first", "second", "third").forEach { id ->
                adapter.addMediaItem(GenericMediaItem(id, "https://example.invalid/$id", GenericMediaMetadata.EMPTY, id))
            }
            if (automatic) {
                val player = field("currentPlayer").get(adapter) as ExoPlayer
                klass.getDeclaredMethod("setupPlayerListenerInternal", ExoPlayer::class.java, java.lang.Boolean.TYPE)
                    .apply { isAccessible = true }.invoke(adapter, player, false)
                (field("activePlayerListener").get(adapter) as Player.Listener)
                    .onPlaybackStateChanged(Player.STATE_ENDED)
            } else {
                adapter.seekTo(1, 0)
            }
            fun describe(stage: String) {
                val player = field("currentPlayer").get(adapter) as ExoPlayer
                val advance = field("automaticAdvance").get(adapter)
                val target = advance.javaClass.getDeclaredField("target").apply { isAccessible = true }.get(advance)
                val error = generateSequence<Throwable>(player.playerError) { it.cause }.take(8)
                    .joinToString(",") { it.javaClass.simpleName }
                val mode = field("internalState").get(adapter)
                println("MEDIA_TEST queue $stage auto=$automatic refusal=$unavailable mode=$mode target=$target " +
                    "next=${adapter.hasNextMediaItem()} ready=${adapter.playWhenReady} error=$error")
            }
            describe("begin")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            fun playing(): Boolean = (field("currentPlayer").get(adapter) as ExoPlayer).isPlaying
            while (System.nanoTime() < deadline) {
                main.idleFor(java.time.Duration.ofMillis(10))
                if (playable && adapter.currentMediaItemIndex == 2 && playing()) break
                if (opened.isNotEmpty() && field("internalState").get(adapter).toString() == "ERROR") break
                Thread.sleep(10)
            }
            describe("end")
            if (adapter.currentMediaItemIndex != expected || (playable && !playing())) {
                org.robolectric.shadows.ShadowLog.getLogs().takeLast(20).forEach {
                    println("MEDIA_TEST queue log " + it.msg.take(160) + " " + it.throwable?.javaClass?.simpleName)
                }
            }
            println("MEDIA_TEST queue auto=$automatic refusal=$unavailable opened=$opened index=${adapter.currentMediaItemIndex}")
            assertEquals(expected, adapter.currentMediaItemIndex)
            assertEquals(if (expected == 2) listOf("second", "third") else listOf("second"), opened.toList())
            if (playable) {
                val player = field("currentPlayer").get(adapter) as ExoPlayer
                println("MEDIA_TEST queue pcm state=${player.playbackState} playing=${player.isPlaying} duration=${player.duration}")
                assertTrue(player.isPlaying)
                assertEquals(Player.STATE_READY, player.playbackState)
                assertEquals(2000L, player.duration)
            } else {
                assertEquals("ERROR", field("internalState").get(adapter).toString())
            }
        } finally {
            adapter.release()
            main.idle()
        }
    }

    // Same main dispatcher as Media3ServiceModule. Use the actual ExoPlayer isPlaying
    // flag, not the adapter's optimistic PLAYING state or a successful HTTP open.
    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun switchOnLoopback() {
        for (scenario in listOf("cold", "slowPrefs", "ready", "pending", "double", "indexed", "shared", "doublePending", "doubleReady")) {
            repeat(9) { switchTrial(scenario, it) }
        }
    }

    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun z13ReadyDoesNotRearmSourceRefresh() = switchTrial("repeat403", 0)
    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun explicitPlayAfterStalledOpenRetriesSameTrackOnce() = switchTrial("manualRetry", 0)

    private fun switchTrial(scenario: String, sample: Int) {
        val manualRetry = scenario == "manualRetry"
        val app = RuntimeEnvironment.getApplication()
        val main = shadowOf(Looper.getMainLooper())
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val settings = stub<DataStoreManager> { getter ->
            when (getter) {
                "getCrossfadeDuration" -> flowOf<Int>(0)
                "getWatchVideoInsteadOfPlayingAudio" -> kotlinx.coroutines.flow.flow<String> {
                    reads.incrementAndGet()
                    if (scenario == "slowPrefs") kotlinx.coroutines.delay(80)
                    emit("FALSE")
                }
                else -> flowOf("FALSE")
            }
        }
        val repository = stub<StreamRepository> { null }
        val waves = listOf("a", "b", "c").mapIndexed { i, id -> id to pcmWave(30, 512 * (i + 1)) }.toMap()
        // Verify distinct PCM samples at the sink for both the outgoing and selected tracks.
        val pcm = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        val sink = ShadowAudioTrack.OnAudioDataWrittenListener { _, data, _ ->
            if (data.size >= 2) {
                val value = (data[0].toInt() and 255) or (data[1].toInt() shl 8)
                pcm.add(kotlin.math.abs(value))
            }
        }
        val opened = ConcurrentLinkedQueue<String>()
        val bOpen = java.util.concurrent.atomic.AtomicLong()
        val bSent = java.util.concurrent.atomic.AtomicBoolean()
        // One paced link for both upcoming streams. Each active sender gets one
        // 8 KiB block per turn. The outgoing A stream is already buffered.
        val link = java.util.concurrent.locks.ReentrantLock(true)
        val shared = scenario == "shared"
        val twice = scenario.startsWith("double")
        val pending = scenario == "pending" || scenario == "doublePending"
        val overlapped = java.util.concurrent.atomic.AtomicBoolean()
        val workers = java.util.concurrent.Executors.newFixedThreadPool(5)
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val peer = thread(isDaemon = true) {
            while (!server.isClosed) {
                val request = try { server.accept() } catch (_: java.net.SocketException) { break }
                workers.submit {
                    request.use { socket ->
                        socket.soTimeout = 3000
                        val input = socket.getInputStream().bufferedReader()
                        val id = input.readLine()?.substringAfter("GET /")?.substringBefore(" ") ?: return@use
                        while (!input.readLine().isNullOrEmpty()) Unit
                        val wave = waves.getValue(id)
                        if (id == "b") bOpen.compareAndSet(0L, System.nanoTime())
                        opened.add(id)
                        if (manualRetry && id == "b" && opened.count { it == "b" } == 1) {
                            socket.soTimeout = 13000
                            input.read() // No headers. Wait for the timed-out client to disconnect.
                            return@use
                        }
                        if (id == "c" && !bSent.get()) overlapped.set(true)
                        if (id == "c" && scenario == "doublePending") Thread.sleep(220L)
                        if (id == "b" || (id == "c" && shared)) {
                            Thread.sleep(if (pending) 420L else 160L)
                            if (id == "b") bSent.set(true)
                        }
                        socket.getOutputStream().apply {
                            write(("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\n" +
                                "Content-Length: ${wave.size}\r\nConnection: close\r\n\r\n").toByteArray())
                            var offset = 0
                            if (shared && id != "a") {
                                while (offset < wave.size) {
                                    val bytes = minOf(8192, wave.size - offset)
                                    link.lockInterruptibly()
                                    try {
                                        Thread.sleep(10)
                                        write(wave, offset, bytes)
                                        flush()
                                        offset += bytes
                                    } finally {
                                        link.unlock()
                                    }
                                }
                            } else {
                                write(wave)
                            }
                            flush()
                        }
                    }
                }
            }
        }
        val http = client.newBuilder().proxy(java.net.Proxy.NO_PROXY).build()
        val source = OkHttpDataSource.Factory(http)
        val base = DefaultMediaSourceFactory(source).apply { setLoadErrorHandlingPolicy(LiveStreamAwareLoadErrorHandlingPolicy()) }
        val factory = MergingMediaSourceFactory(base, base, settings, app, stub<Cache> { null })
        val adapter = CrossfadeExoPlayerAdapter(
            app, CoroutineScope(SupervisorJob() + Dispatchers.Main), settings,
            factory, AudioAttributes.DEFAULT, repository, WaveformReader(app, source, repository),
        )
        fun field(name: String) = adapter.javaClass.getDeclaredField(name).apply { isAccessible = true }
        fun current() = field("currentPlayer").get(adapter) as ExoPlayer
        fun playerFor(id: String): ExoPlayer? {
            val entry = (field("precachedPlayers").get(adapter) as Map<*, *>)[id] ?: return null
            return entry.javaClass.getDeclaredField("player").apply { isAccessible = true }.get(entry) as ExoPlayer
        }
        fun until(phase: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (manualRetry) 14L else 8L)
            do {
                main.idleFor(java.time.Duration.ofMillis(1))
                if (condition()) return
                Thread.sleep(1)
            } while (System.nanoTime() < deadline)
            error("switch $scenario $phase timed out, opened=$opened pcm=${pcm.take(8)} pos=${current().currentPosition} buffered=${current().bufferedPosition} state=${current().playbackState} index=${adapter.currentMediaItemIndex}")
        }
        try {
            ShadowAudioTrack.addAudioDataListener(sink)
            val warm = scenario in listOf("ready", "pending", "indexed", "shared", "doublePending", "doubleReady")
            field("precacheEnabled").setBoolean(adapter, warm)
            for (id in listOf("a", "b", "c")) {
                adapter.addMediaItem(GenericMediaItem(id, "http://127.0.0.1:${server.localPort}/$id", GenericMediaMetadata.EMPTY, id))
            }
            adapter.seekTo(0, 0)
            until("start") { current().isPlaying && 512 in pcm }
            if (scenario == "repeat403") {
                val refused = HttpDataSource.InvalidResponseCodeException(
                    403, "Forbidden", null, emptyMap(), DataSpec.Builder().setUri("https://a.invalid/a").setKey("a").build(),
                    byteArrayOf(),
                )
                val error = androidx.media3.common.PlaybackException(
                    "synthetic", refused, androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                )
                fun refuse() = (field("activePlayerListener").get(adapter) as Player.Listener).onPlayerError(error)
                refuse()
                until("renewed once") { opened.count { it == "a" } >= 2 && current().isPlaying }
                assertEquals(1, field("retryCount").getInt(adapter))
                refuse()
                main.idle()
                assertEquals("ERROR", field("internalState").get(adapter).toString())
                assertEquals(listOf("a", "a"), opened.toList())
                assertFalse(field("cachedIsLoading").getBoolean(adapter))
                println("MEDIA_TEST repeat403 opens=$opened state=ERROR loading=false")
                return
            }
            if (warm) {
                until("preload") { opened.contains("b") }
                if (pending || shared) {
                    // Time relative to the server seeing B. A fixed number of sleeps
                    // plus main-thread work gives a busier build an unfair head start.
                    val deadline = bOpen.get() + TimeUnit.MILLISECONDS.toNanos(150)
                    while (System.nanoTime() < deadline) {
                        main.idleFor(java.time.Duration.ofMillis(1))
                        java.util.concurrent.locks.LockSupport.parkNanos(minOf(1000000L, deadline - System.nanoTime()))
                    }
                } else until("prepared") { playerFor("b")?.playbackState == Player.STATE_READY }
            }
            if (scenario == "doubleReady") until("both prepared") { playerFor("c")?.playbackState == Player.STATE_READY }
            val cached = playerFor(if (twice) "c" else "b")
            assertEquals("outgoing item ended before the command", 0, adapter.currentMediaItemIndex)
            val beforeReads = reads.get()
            val start = System.nanoTime()
            val leadMs = if (warm) (start - bOpen.get()) / 1000000 else 0
            if (scenario == "indexed") {
                adapter.seekTo(1, 0)
                adapter.prepare()
                adapter.playWhenReady = true
            } else {
                adapter.seekToNext()
                if (twice) adapter.seekToNext()
            }
            if (scenario == "doublePending" && System.getenv("SWITCH_CONTROL") != "v8") {
                until("selected request") { opened.contains("c") }
                assertNull("skipped preload survived until the next response", playerFor("b"))
            }
            if (manualRetry) {
                until("stalled open") { opened.contains("b") }
                // The socket timeout uses real time. Media3 accounts for that same
                // budget on Robolectric's virtual clock.
                main.idleFor(java.time.Duration.ofMillis(PlaybackNetworkPolicy.READ_MS + 1L))
                until("reported failure") { field("internalState").get(adapter).toString() == "ERROR" }
                assertEquals(listOf("a", "b"), opened.toList())
                assertEquals(1, adapter.currentMediaItemIndex)
                assertFalse(current().isPlaying)
                adapter.play()
                adapter.play()
            }
            until("switch") { adapter.currentMediaItemIndex > 0 && current().isPlaying && current().currentMediaItem?.mediaId != "a" }
            val ms = (System.nanoTime() - start) / 1000000
            val index = adapter.currentMediaItemIndex
            until("incoming PCM") { (index + 1) * 512 in pcm }
            println("MEDIA_TEST switch name=$scenario trial=$sample ms=$ms index=$index opens=$opened " +
                "reuse=${cached === current()} overlap=${overlapped.get()} prefReads=${reads.get() - beforeReads} leadMs=$leadMs pcmLevel=${(index + 1) * 512}")
            assertTrue(current().isPlaying)
            assertEquals(listOf("a", "b", "c")[index], current().currentMediaItem?.mediaId)
            assertEquals(30000L, current().duration)
            // The pinned control is measured with the same server and playback assertions.
            if (System.getenv("SWITCH_CONTROL") == "v8") return
            assertEquals(if (twice) 2 else 1, index)
            if (warm && scenario != "doublePending") assertSame("prepared player replaced", cached, current())
            if (manualRetry) assertEquals(listOf("a", "b", "b"), opened.toList())
            else assertEquals(if (scenario == "double") 0 else 1, opened.count { it == "b" })
            if (scenario == "pending" || shared) assertFalse("second preload raced the requested one", overlapped.get())
            if (twice) assertEquals(1, opened.count { it == "c" })
            if (scenario == "slowPrefs") assertEquals(0, reads.get() - beforeReads)
            if (warm && !twice) until("following prefetch") { opened.contains("c") }
        } finally {
            ShadowAudioTrack.removeAudioDataListener(sink)
            adapter.release()
            server.close()
            peer.join(1000)
            workers.shutdownNow()
            http.connectionPool.evictAll()
            main.idle()
        }
    }

    @Test fun stalledOpusOpensAacOnceWithinBudget() = alternative(null, true)
    @Test fun temporaryFailureOpensAac() = alternative(503, true)
    @Test fun forbiddenNeverTriesAac() = alternative(403, false)
    @Test fun rateLimitNeverTriesAac() = alternative(429, false)
    @Test fun retryAfterNeverTriesAac() = alternative(503, false, retryAfter = true)
    @Test fun partialCacheNeverChangesEncoding() = alternative(503, false, cached = true)
    @Test fun dualStallHasNoThirdAttempt() = alternative(null, true, alsoStall = true)

    @Test fun expiredEdgeWithCachedUrlRefreshesOnce() = alternative(null, true, refresh = true)
    @Test fun cachedUrlRespectsRetryAfter() = alternative(503, false, retryAfter = true, refresh = true)
    @Test fun cachedUrlNeverRefreshesOverExistingBytes() = alternative(503, false, cached = true, refresh = true)
    @Test fun identicalLinkIsNotOpenedTwice() = alternative(503, false, refresh = true, identical = true)
    @Test fun slowRefreshConsumesRemainingBudget() = alternative(null, false, refresh = true, slow = true)
    @Test fun cachedUrlHasNoThirdAttempt() = alternative(null, true, refresh = true, alsoStall = true)
    @Test fun successfulCachedOpenNeedsNoPlayerCall() {
        val source = FirstAudioSource(ByteArrayDataSource(byteArrayOf(1, 2, 3)), { true })
        source.refresh = { error("unexpected resolution") }
        val spec = DataSpec.Builder().setKey("test").setUri("https://example.invalid/audio").build()
        try {
            assertEquals(3L, source.open(spec))
            assertNull(source.refresh)
        } finally {
            source.close()
        }
    }

    private fun alternative(
        code: Int?,
        fallback: Boolean,
        cached: Boolean = false,
        retryAfter: Boolean = false,
        alsoStall: Boolean = false,
        refresh: Boolean = false,
        slow: Boolean = false,
        identical: Boolean = false,
    ) {
        val deadline = 1800L
        val local = client.newBuilder().addInterceptor(AudioHeaderDeadline()).build()
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val base = "http://127.0.0.1:"+server.localPort
            val requests = ConcurrentLinkedQueue<String>()
            val accepted = mutableListOf<Thread>()
            val listener = thread(isDaemon = true) {
                repeat(if (fallback) 2 else 1) { index ->
                    val sock = server.accept()
                    accepted.add(thread(isDaemon = true) {
                        sock.use {
                            it.soTimeout = 4500
                            val reader = it.getInputStream().bufferedReader()
                            requests.add(reader.readLine())
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("X-Simp", true)) requests.add("leaked internal header")
                            }
                            if ((index == 0 && code == null) || (index == 1 && alsoStall)) {
                                try { reader.read() } catch (_: java.io.IOException) { }
                            } else {
                                val extra = if (retryAfter) "Retry-After: 30\r\n" else ""
                                val msg = if (index == 0)
                                    "HTTP/1.1 $code Busy\r\n"+extra+"Content-Length: 0\r\nConnection: close\r\n\r\n"
                                else "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nabcd"
                                it.getOutputStream().write(msg.toByteArray())
                            }
                        }
                    })
                }
            }
            val spec = DataSpec.Builder().setKey("test").setUri("$base/opus").build()
            val source = FirstAudioSource(OkHttpDataSource.Factory(local).createDataSource(), { !cached }, deadline)
            var switched = 0
            if (refresh) {
                source.refresh = {
                    switched++
                    if (slow) kotlinx.coroutines.delay(deadline * 4)
                    if (identical) "$base/opus" else "$base/aac"
                }
            } else {
                source.alternate = { switched++; "$base/aac" }
            }
            val started = System.nanoTime()
            try {
                source.open(spec)
                assertTrue(fallback && !alsoStall)
                val data = ByteArray(4)
                var n = 0
                while (n < 4) {
                    val count = source.read(data, n, 4 - n)
                    assertTrue(count > 0)
                    n += count
                }
                assertArrayEquals("abcd".toByteArray(), data)
            } catch (e: java.io.IOException) {
                if (alsoStall || slow || identical) {
                    assertTrue(e is AudioOpenExhausted)
                    assertEquals(alsoStall && code == null, (e as AudioOpenExhausted).bothHeadersTimedOut)
                    val event = LoadEventInfo(1L, spec, spec.uri, emptyMap(), deadline, deadline, 0)
                    assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(
                        LoadErrorInfo(event, MediaLoadData(C.DATA_TYPE_MEDIA), e, 1),
                    ))
                } else {
                    assertFalse(fallback)
                    assertEquals(code, (e as HttpDataSource.InvalidResponseCodeException).responseCode)
                }
            } finally {
                source.close()
            }
            val ms = (System.nanoTime() - started) / 1_000_000L
            assertTrue("budget $ms", ms < deadline + 1200L)
            listener.join(2500)
            assertFalse(listener.isAlive)
            accepted.forEach { it.join(1000) }
            assertEquals(if (fallback || slow || identical) 1 else 0, switched)
            val paths = requests.map { it.substringBefore(" HTTP") }
            assertEquals(if (fallback) listOf("GET /opus", "GET /aac") else listOf("GET /opus"), paths)
        }
    }

    @Test fun expiredRangeGetsOneRetryEvenBeforeFirstByte() {
        val spec = DataSpec.Builder().setUri("https://media.invalid/old")
            .setKey("track").setPosition(32768L).build()
        fun retry(spec: DataSpec, count: Int): Long {
            val failure = HttpDataSource.HttpDataSourceException(
                SocketTimeoutException(), spec, androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
            val event = LoadEventInfo(7L, spec, spec.uri, emptyMap(), 9000L, 8100L, 0L)
            return policy.getRetryDelayMsFor(LoadErrorInfo(event, MediaLoadData(C.DATA_TYPE_MEDIA), failure, count))
        }
        assertEquals(350L, retry(spec, 1))
        assertEquals(C.TIME_UNSET, retry(spec, 2))
        assertEquals(C.TIME_UNSET, retry(spec.buildUpon().setPosition(0).build(), 1))
        assertEquals(C.TIME_UNSET, retry(spec.buildUpon().setKey("Videotrack").build(), 1))
    }

    @Test fun resumeAfterTruncated206() = resumePartial(false, false, truncated = true)
    @Test fun resumeAfterBodyTimeout() = resumePartial(false, false)
    @Test fun resumeAfterCacheHole503() = resumePartial(true, false)
    @Test fun respectRetryAfterAtCacheHole() = resumePartial(true, true)

    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun playerCompletesCachedPrefix() = resumePartial(true, false, playerTrial = true, control = true)

    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun playerRecoversAfterCacheHole503() = resumePartial(true, false, playerTrial = true)

    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun z13ExoPlayerRenewsAfterShortWindowAndFinishes() =
        resumePartial(true, false, playerTrial = true, shortWindow = true)

    private fun resumePartial(
        prefixOnDisk: Boolean, reject: Boolean, playerTrial: Boolean = false, control: Boolean = false,
        truncated: Boolean = false, shortWindow: Boolean = false,
    ) {
        val app = RuntimeEnvironment.getApplication()
        val database = androidx.media3.database.StandaloneDatabaseProvider(app)
        fun cache() = androidx.media3.datasource.cache.SimpleCache(
            java.io.File(app.cacheDir, java.util.UUID.randomUUID().toString()),
            androidx.media3.datasource.cache.NoOpCacheEvictor(), database,
        )
        val offline = cache()
        val disk = cache()
        val key = "test-audio"
        val seconds = if (shortWindow) 25 else 2
        val bytes = pcmWave(seconds)
        val suffix = if (shortWindow) "?itag=251&clen=" + bytes.size else ""
        val boundary = 32768
        val cut = 2 * AudioWindows.WINDOW.toInt() - 16
        val requests = ConcurrentLinkedQueue<String>()
        val ranges = ConcurrentLinkedQueue<String>()
        val local = OkHttpClient.Builder().retryOnConnectionFailure(false)
            .readTimeout(650, TimeUnit.MILLISECONDS).build()
        try {
            if (prefixOnDisk) {
                val hole = disk.startReadWrite(key, 0L, boundary.toLong())
                try {
                    val file = disk.startFile(key, 0L, boundary.toLong())
                    file.outputStream().use { it.write(bytes, 0, boundary) }
                    disk.commitFile(file, boundary.toLong())
                } finally {
                    disk.releaseHoleSpan(hole)
                }
            }
            ServerSocket(0, 3, InetAddress.getByName("127.0.0.1")).use { server ->
                val base = "http://127.0.0.1:" + server.localPort
                server.soTimeout = 5000
                val peer = thread(isDaemon = true) {
                    repeat(if (shortWindow) 3 else if (reject || control) 1 else 2) {
                        server.accept().use { socket ->
                            socket.soTimeout = 4000
                            val input = socket.getInputStream().bufferedReader()
                            val path = input.readLine().split(" ")[1].substringBefore('?')
                            requests.add(path)
                            var range = ""
                            while (true) {
                                val line = input.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", true)) range = line.substringAfter(":").trim()
                            }
                            ranges.add(range)
                            val out = socket.getOutputStream()
                            if (shortWindow) {
                                val from = range.substringAfter("bytes=").substringBefore('-').toInt()
                                val last = range.substringAfter('-').toIntOrNull() ?: bytes.lastIndex
                                val end = minOf(last, bytes.lastIndex)
                                val short = path == "/old" && from > boundary
                                val length = if (short) "" else "Content-Length: " + (end - from + 1) + "\r\n"
                                out.write(("HTTP/1.1 206 Partial Content\r\nConnection: close\r\n" + length +
                                    "Content-Range: bytes $from-$end/" + bytes.size + "\r\n\r\n").toByteArray())
                                out.write(bytes, from, if (short) cut - from else end - from + 1)
                                out.flush()
                            } else if (path == "/old" && prefixOnDisk && !control) {
                                val hint = if (reject) "Retry-After: 60\r\n" else ""
                                out.write(("HTTP/1.1 503 Service Unavailable\r\n" + hint +
                                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                            } else {
                                val start = if (path == "/new" || control) boundary else 0
                                out.write(("HTTP/1.1 206 Partial Content\r\nConnection: close\r\n" +
                                    "Content-Length: " + (bytes.size-start) + "\r\nContent-Range: bytes " +
                                    start + "-" + (bytes.size-1) + "/" + bytes.size + "\r\n\r\n").toByteArray())
                                out.write(bytes, start, if (path == "/new" || control) bytes.size-start else boundary)
                                out.flush()
                                if (path == "/old" && !control && !truncated) try { input.read() } catch (_: java.io.IOException) { }
                            }
                        }
                    }
                }
                val http = OkHttpDataSource.Factory(local)
                val net = if (shortWindow) DataSource.Factory { AudioWindows(http.createDataSource()) { true } } else http
                val inner = androidx.media3.datasource.cache.CacheDataSource.Factory()
                    .setCache(disk).setUpstreamDataSourceFactory(net)
                val outer = androidx.media3.datasource.cache.CacheDataSource.Factory()
                    .setCache(offline).setCacheWriteDataSinkFactory(null)
                    .setUpstreamDataSourceFactory(inner)
                    .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                if (playerTrial) {
                    val format = com.maxrave.domain.data.entities.NewFormatEntity(
                        videoId = key, itag = 251, mimeType = "audio/wav", codecs = "pcm",
                        bitrate = 705600, sampleRate = 44100, contentLength = bytes.size.toLong(),
                        loudnessDb = null, lengthSeconds = seconds, playbackTrackingVideostatsPlaybackUrl = null,
                        playbackTrackingAtrUrl = null, playbackTrackingVideostatsWatchtimeUrl = null,
                        expiredTime = com.maxrave.domain.extension.now().plusSeconds(120L),
                        cpn = null, audioUrl = base + "/old" + suffix,
                    )
                    val renewals = java.util.concurrent.atomic.AtomicInteger()
                    // Stub only catalogue and settings. The resolver, caches, renderer and loader are real.
                    val repo = Proxy.newProxyInstance(
                        StreamRepository::class.java.classLoader, arrayOf(StreamRepository::class.java),
                    ) { _, method, args ->
                        when (method.name) {
                            "getNewFormat" -> flowOf(format)
                            "getStream" -> {
                                check(args?.contains(format) == true)
                                renewals.incrementAndGet()
                                flowOf(base + "/new" + suffix)
                            }
                            else -> error("unexpected repository call " + method.name)
                        }
                    } as StreamRepository
                    val real = com.maxrave.media3.di.provideResolvingDataSourceFactory(
                        outer, offline, disk, stub<DataStoreManager> { null }, repo,
                        CoroutineScope(SupervisorJob() + Dispatchers.IO),
                    )
                    val player = ExoPlayer.Builder(app)
                        .setMediaSourceFactory(DefaultMediaSourceFactory(real).apply { setLoadErrorHandlingPolicy(policy) })
                        .build()
                    val main = shadowOf(Looper.getMainLooper())
                    val loads = ConcurrentLinkedQueue<Int>()
                    val fatal = ConcurrentLinkedQueue<Int>()
                    try {
                        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                            override fun onLoadError(
                                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                                loadEventInfo: LoadEventInfo,
                                mediaLoadData: MediaLoadData,
                                error: java.io.IOException,
                                wasCanceled: Boolean,
                            ) {
                                loads.add((error as? HttpDataSource.InvalidResponseCodeException)?.responseCode ?: -1)
                            }
                        })
                        player.addListener(object : Player.Listener {
                            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                                fatal.add(error.errorCode)
                            }
                        })
                        player.setMediaItem(androidx.media3.common.MediaItem.Builder()
                            .setUri(base + "/old").setMediaId(key).setCustomCacheKey(key).build())
                        player.prepare()
                        player.play()
                        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (shortWindow) 32L else 12L)
                        while (System.nanoTime() < until && player.playbackState != Player.STATE_ENDED &&
                            player.playerError == null) {
                            main.idleFor(java.time.Duration.ofMillis(10))
                            Thread.sleep(5)
                        }
                        println("MEDIA_TEST playerRange control=$control loads=$loads fatal=$fatal " +
                            "requests=$requests ranges=$ranges renewals=$renewals state=" +
                            player.playbackState + " duration=" + player.duration)
                        assertTrue(fatal.isEmpty())
                        assertNull(player.playerError)
                        assertEquals(if (control) 0 else 1, renewals.get())
                        if (shortWindow) {
                            assertEquals(listOf(-1), loads.toList())
                            assertEquals(listOf("/old", "/old", "/new"), requests.toList())
                            assertEquals(listOf(boundary, boundary + AudioWindows.WINDOW.toInt(), cut),
                                ranges.map { it.substringAfter("bytes=").substringBefore('-').toInt() })
                        } else {
                            assertEquals(if (control) emptyList<Int>() else listOf(503), loads.toList())
                            assertEquals(if (control) listOf("/old") else listOf("/old", "/new"), requests.toList())
                            assertTrue(ranges.all { it.startsWith("bytes=" + boundary + "-") })
                        }
                        assertEquals(seconds * 1000L, player.duration)
                        assertEquals(Player.STATE_ENDED, player.playbackState)
                        assertTrue(disk.isCached(key, 0L, bytes.size.toLong()))
                    } finally {
                        player.release()
                        main.idle()
                    }
                    peer.join(2500)
                    assertFalse(peer.isAlive)
                    return
                }
                val layered = outer.createDataSource()
                val wrapped = AudioContinuation(FirstAudioSource(layered, { disk.getCachedSpans(it).isEmpty() }))
                var renewals = 0
                val source = ResolvingDataSource(wrapped) { s ->
                    if (wrapped.takeFailure(key, s.position) != null) {
                        renewals++
                        s.withUri(android.net.Uri.parse(base + "/new"))
                    } else s
                }
                val received = java.io.ByteArrayOutputStream()
                fun consume() {
                    val spec = DataSpec.Builder().setUri(base + "/old").setKey(key)
                        .setPosition(received.size().toLong()).setLength((bytes.size-received.size()).toLong()).build()
                    try {
                        source.open(spec)
                        val buf = ByteArray(4096)
                        while (true) {
                            val n = source.read(buf, 0, buf.size)
                            if (n < 0) break
                            received.write(buf, 0, n)
                        }
                    } finally {
                        source.close()
                    }
                }
                val failure = runCatching { consume() }.exceptionOrNull()
                assertTrue("expected HTTP error: " + failure?.javaClass?.simpleName,
                    failure is HttpDataSource.HttpDataSourceException)
                if (truncated) {
                    assertTrue(generateSequence<Throwable>(failure) { it.cause }
                        .any { it is java.net.ProtocolException && it.message == "unexpected end of stream" })
                    assertTrue(AudioContinuation.canRestart(failure!!, key, 1000))
                }
                assertEquals(boundary, received.size())
                if (reject) {
                    assertNull(wrapped.takeFailure(key, boundary.toLong()))
                    assertEquals(1, requests.size)
                } else {
                    consume()
                    assertEquals(1, renewals)
                    assertArrayEquals(bytes, received.toByteArray())
                    assertEquals(listOf("/old","/new"), requests.toList())
                    assertTrue(ranges.last().startsWith("bytes=" + boundary + "-"))
                    assertNull(wrapped.takeFailure(key, boundary.toLong()))
                }
                peer.join(2500)
                assertFalse(peer.isAlive)
                println("MEDIA_TEST continuation disk=$prefixOnDisk reject=$reject truncated=$truncated " +
                    "received=" + received.size() + " requests=" + requests.size + " renewals=" + renewals)
            }
        } finally {
            disk.release()
            offline.release()
            database.close()
            local.connectionPool.evictAll()
        }
    }

    @Test fun noHeaders() = exercise(null)
    @Test fun partialRange() = exercise(206, 16384)
    @Test fun completeRange() = exercise(206, 32768)
    @Test fun rejected() = exercise(403)
    @Test fun limited() = exercise(429)
    @Test fun transient() = exercise(503)

    @Test fun exhaustedRangeIsDifferentFromReadFailureAndInitialOpen() {
        val spec = DataSpec.Builder().setUri("https://a.invalid/music").setKey("test").build()
        fun timeout(start: Long, kind: Int) = HttpDataSource.HttpDataSourceException(
            SocketTimeoutException(), spec.subrange(start),
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, kind,
        )
        val open = HttpDataSource.HttpDataSourceException.TYPE_OPEN
        assertTrue(AudioContinuation.exhaustedRange(timeout(100L, open)))
        assertFalse(AudioContinuation.exhaustedRange(timeout(0L, open)))
        assertFalse(AudioContinuation.exhaustedRange(timeout(100L, HttpDataSource.HttpDataSourceException.TYPE_READ)))
        assertFalse(AudioContinuation.exhaustedRange(java.io.InterruptedIOException()))
    }

    @Test fun onlyTransientErrorsMayRestartAnActiveTrack() {
        val spec = DataSpec.Builder().setUri("https://a.invalid/music")
            .setKey("test").setPosition(80000L).build()
        fun timeout(spec: DataSpec) = HttpDataSource.HttpDataSourceException(
            SocketTimeoutException(), spec, androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            HttpDataSource.HttpDataSourceException.TYPE_READ,
        )
        assertTrue(AudioContinuation.canRestart(timeout(spec), "test", 1000))
        assertFalse(AudioContinuation.canRestart(timeout(spec), "test", 0))
        assertFalse(AudioContinuation.canRestart(timeout(spec), "other", 1000))
        val retry = spec.buildUpon().setKey(AudioContinuation.AUDIO_RECOVERY + "test").build()
        assertFalse(AudioContinuation.canRestart(timeout(retry), "test", 1000))
        assertFalse(AudioContinuation.canRestart(java.io.InterruptedIOException(), "test", 1000))
        assertFalse(AudioContinuation.canRestart(AudioOpenExhausted(timeout(spec)), "test", 1000))
        val badProtocol = HttpDataSource.HttpDataSourceException(
            java.net.ProtocolException("unexpected status line"), spec,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            HttpDataSource.HttpDataSourceException.TYPE_READ,
        )
        assertFalse(AudioContinuation.canRestart(badProtocol, "test", 1000))
    }

    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun activePlaybackRecoversAtItsTimestamp() = recoverActiveTrack(false)

    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun failedAlternateDoesNotLoop() = recoverActiveTrack(true)

    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun audioWithVideoArtworkReopensWithoutChangingFormats() =
        recoverActiveTrack(false, true)

    @Test fun retryRequiresRealForwardProgressAndHasACap() {
        val budget = AudioContinuation.Progress()
        assertFalse(budget.take(0L))
        assertTrue(budget.take(124893L))
        assertFalse(budget.take(124893L))
        assertFalse(budget.take(124894L))
        assertFalse(budget.take(1000L))
        assertTrue(budget.take(253514L))
        assertTrue(budget.take(310000L))
        assertFalse(budget.take(450000L))
    }

    @Config(shadows = [ClockedPcmTrack::class])
    @Test fun anExhaustedRangeSkipsTheRedundantPrepare() =
        recoverActiveTrack(false, exhaustedOpen = true)

    private fun recoverActiveTrack(failAlternate: Boolean, sameFormat: Boolean = false, exhaustedOpen: Boolean = false) {
        val app = RuntimeEnvironment.getApplication()
        val settings = stub<DataStoreManager> { getter ->
            if (getter == "getCrossfadeDuration") flowOf(0) else flowOf("FALSE")
        }
        val repository = stub<StreamRepository> { null }
        val key = "test-audio"
        val backup = AudioContinuation.AUDIO_RECOVERY + key
        val primary = pcmWave(12)
        val alternate = pcmWave(12, 1024)
        val boundary = 44100 * 2 * 3 + 44
        val calls = ConcurrentLinkedQueue<String>()
        val generations = java.util.concurrent.atomic.AtomicInteger()
        val source = DataSource.Factory {
            val generation = generations.incrementAndGet()
            val first = ByteArrayDataSource(primary)
            val second = ByteArrayDataSource(alternate)
            object : DataSource by first {
                private lateinit var request: DataSpec
                private var pos = 0L
                private var alt = false
                override fun open(dataSpec: DataSpec): Long {
                    request = dataSpec
                    pos = dataSpec.position
                    alt = dataSpec.key == backup
                    calls.add(dataSpec.key.orEmpty())
                    if (alt && failAlternate) throw ResolutionFailed()
                    return (if (alt) second else first).open(dataSpec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (alt) return second.read(buffer, offset, length)
                    if (sameFormat && generation > 1) return first.read(buffer, offset, length)
                    if (pos >= boundary) throw HttpDataSource.HttpDataSourceException(
                        SocketTimeoutException(), if (exhaustedOpen) request.buildUpon().setPosition(boundary.toLong()).build() else request,
                        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                        if (exhaustedOpen) HttpDataSource.HttpDataSourceException.TYPE_OPEN else HttpDataSource.HttpDataSourceException.TYPE_READ,
                    )
                    val n = first.read(buffer, offset, minOf(length, boundary - pos.toInt()))
                    if (n > 0) pos += n
                    return n
                }
                override fun getUri() = (if (alt) second else first).uri
                override fun close() { first.close(); second.close() }
            }
        }
        val base = DefaultMediaSourceFactory(source).apply { setLoadErrorHandlingPolicy(policy) }
        val factory = MergingMediaSourceFactory(base, base, settings, app, stub<Cache> { null })
        val adapter = CrossfadeExoPlayerAdapter(
            app, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), settings,
            factory, AudioAttributes.DEFAULT, repository, WaveformReader(app, source, repository),
        )
        val main = shadowOf(Looper.getMainLooper())
        fun field(name: String) = adapter.javaClass.getDeclaredField(name).apply { isAccessible = true }
        try {
            field("precacheEnabled").setBoolean(adapter, false)
            listOf("first", key, "next").forEach { id ->
                val art = if (sameFormat) GenericMediaMetadata(description = "Video") else GenericMediaMetadata.EMPTY
                adapter.addMediaItem(GenericMediaItem(id, "https://a.invalid/$id", art, id))
            }
            adapter.seekTo(1, 0)
            var resumedAt = -1L
            val before = System.nanoTime()
            val until = before + TimeUnit.SECONDS.toNanos(16)
            while (System.nanoTime() < until) {
                main.idleFor(java.time.Duration.ofMillis(10))
                val player = field("currentPlayer").get(adapter) as? ExoPlayer
                if (field("internalState").get(adapter).toString() == "ERROR") break
                if (sameFormat && player?.isPlaying == true && generations.get() >= 2 &&
                    player.currentPosition > 3200L && calls.none { it == backup }
                ) {
                    resumedAt = player.currentPosition
                    break
                }
                if (player != null && player.currentMediaItem?.localConfiguration?.customCacheKey == backup &&
                    player.isPlaying && calls.contains(backup)) {
                    resumedAt = player.currentPosition
                    break
                }
                Thread.sleep(6)
            }
            val state = field("internalState").get(adapter).toString()
            println("MEDIA_TEST restart fail=$failAlternate same=$sameFormat opens=$calls position=$resumedAt state=$state index=" +
                adapter.currentMediaItemIndex)
            assertEquals(1, adapter.currentMediaItemIndex)
            assertTrue(calls.first() == key)
            if (sameFormat) {
                assertTrue(calls.all { it == key })
                assertTrue(generations.get() >= 2)
                assertTrue("playback crossed the original boundary", resumedAt in 3200L..4300L)
                return
            }
            assertTrue(calls.contains(backup))
            if (exhaustedOpen) assertEquals(2, generations.get())
            assertTrue(calls.dropWhile { it == key }.all { it == backup })
            if (failAlternate) {
                assertEquals("ERROR", state)
                assertEquals(1, calls.count { it == backup })
            } else {
                assertTrue("should retain the timestamp", resumedAt in 2000L..4000L)
            }
        } finally {
            adapter.release()
            main.idle()
        }
    }

    @Test fun fullTrackIsNotTruncatedAtAWindowBoundary() = windows(0L, -1L)
    @Test fun seekAndExactEndArePreservedAcrossWindows() = windows(13515L, 1451000L)
    @Test fun malformedContinuationIsNotAppended() = windows(0L, -1L, corrupt = true)
    @Test fun unsupportedRangesFallBackOnce() = windows(0L, -1L, unsupported = true)

    @Test fun z13EarlyEofIsARecoverableRangeRead() = windows(0L, -1L, short = true)

    private fun windows(offset: Long, length: Long, corrupt: Boolean = false, unsupported: Boolean = false, short: Boolean = false) {
        val count = 2 * 1024 * 1024 + 65743
        val bytes = ByteArray(count).also { java.util.Random(643L).nextBytes(it) }
        val wanted = if (length < 0L) bytes.size - offset.toInt() else length.toInt()
        val requests = ConcurrentLinkedQueue<String>()
        val network = OkHttpClient.Builder().retryOnConnectionFailure(false)
            .readTimeout(3, TimeUnit.SECONDS).build()
        val source = AudioContinuation(AudioWindows(OkHttpDataSource.Factory(network).createDataSource()) { true })
        val totalCalls = if (corrupt || unsupported || short) 2 else ((wanted + AudioWindows.WINDOW - 1) / AudioWindows.WINDOW).toInt()
        ServerSocket(0, 3, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val peer = thread(isDaemon = true) {
                repeat(totalCalls) { call ->
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        var range = ""
                        val path = reader.readLine()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", true)) range = line.substringAfter(":").trim()
                        }
                        requests.add(range)
                        val start = offset.toInt() + call * AudioWindows.WINDOW.toInt()
                        val size = minOf(AudioWindows.WINDOW.toInt(), wanted - call * AudioWindows.WINDOW.toInt())
                        val out = socket.getOutputStream()
                        if (unsupported) {
                            val payload = if (call == 0) 0 else count
                            out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " +
                                payload + "\r\n\r\n").toByteArray())
                            if (payload > 0) out.write(bytes)
                        } else if (short && call == 1) {
                            out.write(("HTTP/1.1 206 Partial Content\r\nConnection: close\r\n" +
                                "Content-Range: bytes $start-" + (start + size - 1) + "/$count\r\n\r\n").toByteArray())
                            out.write(bytes, start, size - 16)
                        } else {
                            check(!path.contains("&range=0-"))
                            val from = if (corrupt && call == 1) start - 1 else start
                            out.write(("HTTP/1.1 206 Partial Content\r\nConnection: close\r\n" +
                                "Content-Length: $size\r\nContent-Range: bytes $from-" + (start + size - 1) +
                                "/$count\r\n\r\n").toByteArray())
                            if (!corrupt || call == 0) out.write(bytes, start, size)
                        }
                    }
                }
            }
            val spec = DataSpec.Builder()
                .setUri("http://127.0.0.1:" + server.localPort + "/audio?itag=251&clen=$count&range=0-$count")
                .setKey("test").setPosition(offset).setLength(length).build()
            val received = java.io.ByteArrayOutputStream()
            try {
                assertEquals(wanted.toLong(), source.open(spec))
                val error = runCatching {
                    val buf = ByteArray(8137)
                    while (true) {
                        val n = source.read(buf, 0, buf.size)
                        if (n < 0) break
                        received.write(buf, 0, n)
                    }
                }.exceptionOrNull()
                if (short) {
                    assertEquals(2 * AudioWindows.WINDOW.toInt() - 16, received.size())
                    assertTrue(error is HttpDataSource.HttpDataSourceException)
                    assertTrue(AudioContinuation.recoverable(error as HttpDataSource.HttpDataSourceException))
                    assertNotNull(source.takeFailure("test", received.size().toLong()))
                    assertNull(source.takeFailure("test", received.size().toLong()))
                } else if (corrupt) {
                    assertTrue(error is java.net.ProtocolException)
                    assertEquals(AudioWindows.WINDOW.toInt(), received.size())
                } else {
                    if (error != null) throw error
                    assertArrayEquals(bytes.copyOfRange(offset.toInt(), offset.toInt() + wanted), received.toByteArray())
                }
                peer.join(2000)
                assertFalse(peer.isAlive)
                val expected = (0 until totalCalls).map { call ->
                    if (unsupported && call == 1) "" else {
                        val from = offset + call * AudioWindows.WINDOW
                        "bytes=$from-" + (minOf(offset + wanted, from + AudioWindows.WINDOW) - 1)
                    }
                }
                assertEquals(expected, requests.toList())
                println("MEDIA_TEST windows offset=$offset corrupt=$corrupt unsupported=$unsupported " +
                    "received=" + received.size() + " requests=$requests")
            } finally {
                source.close()
                network.connectionPool.evictAll()
            }
        }
    }

@Test fun oneCompactResponseSurvivesExtractorSeeks() = compactTrial(false, false)
    @Test fun wrongCompactRangeCannotReachTheExtractor() = compactTrial(true, false)
    @Test fun truncatedCompactResponseIsNeverPublished() = compactTrial(false, true)

    private fun compactTrial(badRange: Boolean, truncated: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val database = androidx.media3.database.StandaloneDatabaseProvider(app)
        val cache = androidx.media3.datasource.cache.SimpleCache(
            java.io.File(app.cacheDir, java.util.UUID.randomUUID().toString()),
            androidx.media3.datasource.cache.NoOpCacheEvictor(), database,
        )
        val size = 2 * 1024 * 1024 + 551
        val content = ByteArray(size).also { java.util.Random(487L).nextBytes(it) }
        val network = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(2, TimeUnit.SECONDS).build()
        val requests = ConcurrentLinkedQueue<String>()
        val source = androidx.media3.datasource.cache.CacheDataSource.Factory().setCache(cache)
            .setUpstreamDataSourceFactory(DataSource.Factory {
                AudioWindows(OkHttpDataSource.Factory(network).createDataSource()) { true }
            }).createDataSource()
        val key = AudioContinuation.AUDIO_RECOVERY + "demo/period"
        try {
            ServerSocket(0, 3, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 4000
                val uri = "http://127.0.0.1:${server.localPort}/file?itag=250&clen=$size"
                val spec = DataSpec.Builder().setUri(uri).setKey(key).build()
                val peer = thread(isDaemon = true) {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", true)) requests.add(line.substringAfter(":").trim())
                        }
                        val output = socket.getOutputStream()
                        val start = if (badRange) 1 else 0
                        output.write(("HTTP/1.1 206 Partial Content\r\nConnection: close\r\n" +
                            "Content-Length: $size\r\nContent-Range: bytes $start-${size-1}/$size\r\n\r\n").toByteArray())
                        if (!badRange) output.write(content, 0, if (truncated) size - 37 else size)
                    }
                }
                val result = runCatching { source.open(spec) }
                if (truncated || badRange) {
                    assertTrue(result.exceptionOrNull() is java.io.IOException)
                    source.close()
                    assertTrue(cache.getCachedSpans(key).isEmpty())
                } else {
                    assertEquals(size.toLong(), result.getOrThrow())
                    fun checkBlock(position: Int, count: Int) {
                        val bytes = ByteArray(count)
                        var used = 0
                        while (used < count) {
                            val n = source.read(bytes, used, count - used)
                            assertTrue(n > 0)
                            used += n
                        }
                        assertArrayEquals(content.copyOfRange(position, position + count), bytes)
                        source.close()
                    }
                    checkBlock(0, 912)
                    peer.join(2000)
                    server.close()
                    for (pos in listOf(size - 256, size / 2, 0)) {
                        source.open(spec.subrange(pos.toLong()))
                        checkBlock(pos, if (pos == 0) size else 256)
                    }
                    assertTrue(cache.isCached(key, 0L, size.toLong()))
                }
                peer.join(2000)
                assertFalse(peer.isAlive)
                assertEquals(listOf("bytes=0-${size - 1}"), requests.toList())
            }
        } finally {
            source.close()
            cache.release()
            database.close()
            network.connectionPool.evictAll()
        }
    }

    @Test
    fun z13RedirectsRejectCyclesAndStopAfterFiveHops() {
        fun link(n: Int, suffix: String = "") = okhttp3.Request.Builder()
            .url("https://media.googlevideo.com/path/$n$suffix").build().url
        val route = MediaRedirectGuard.Route()
        assertTrue(route.accepts(link(0), link(1)))
        assertFalse(route.accepts(link(1), link(0, "#fragment")))
        val chain = MediaRedirectGuard.Route()
        repeat(5) { assertTrue(chain.accepts(link(it), link(it + 1))) }
        assertFalse(chain.accepts(link(5), link(6)))
    }

    @Test
    fun z13CancelledAlternateDoesNotPoisonNextOpen() {
        val link = "https://media.googlevideo.com/backup?itag=250&clen=1024"
        val spec = DataSpec.Builder().setKey("z13").setUri(link.replace("backup", "first")).build()
        var attempts = 0
        var active = false
        val raw = object : DataSource by ByteArrayDataSource(byteArrayOf(42)) {
            override fun open(dataSpec: DataSpec): Long {
                assertFalse(active)
                active = true
                if (++attempts == 2) throw java.io.InterruptedIOException("cancel")
                throw HttpDataSource.HttpDataSourceException(
                    SocketTimeoutException(), dataSpec,
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }

            override fun close() { active = false }
        }
        val source = FirstAudioSource(raw, { true })
        source.alternate = { link }
        try {
            source.open(spec)
            fail("Expected interruption")
        } catch (e: AudioOpenExhausted) {
            assertFalse(e.bothHeadersTimedOut)
        } finally {
            source.close()
        }
        assertEquals(2, attempts)
        assertFalse(active)
        assertFalse(PlaybackNetworkPolicy.refreshStalled(link, 0L, false))
    }
}
