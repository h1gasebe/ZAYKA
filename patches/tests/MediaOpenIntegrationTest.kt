package com.maxrave.media3.service.mediasourcefactory

import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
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

/** Real TCP on loopback. No YouTube credentials, live service, device or VPN required. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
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
                assertEquals(C.TIME_UNSET, retry(2))
                val url = spec.uri.toString()
                assertEquals(status == null, PlaybackNetworkPolicy.refreshStalled(url, 0, false))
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

    @Test fun noHeaders() = exercise(null)
    @Test fun partialRange() = exercise(206, 16384)
    @Test fun completeRange() = exercise(206, 32768)
    @Test fun rejected() = exercise(403)
    @Test fun limited() = exercise(429)
    @Test fun transient() = exercise(503)
}
