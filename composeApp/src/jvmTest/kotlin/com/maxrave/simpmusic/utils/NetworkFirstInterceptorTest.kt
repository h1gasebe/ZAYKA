package com.maxrave.simpmusic.utils

import coil3.Canvas
import coil3.Image
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.decode.DataSource
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.disk.DiskCache
import coil3.intercept.Interceptor
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.Path.Companion.toPath
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame

class NetworkFirstInterceptorTest {
    @Test
    fun blankLegacyKeysMustNotShareArtworkBetweenSongs() = withFixture(ttlMillis = DAY_MS) { fixture ->
        fun request(id: String) = fixture.request.newBuilder()
            .data(trackArtwork(id, " ")).diskCacheKey(" ").build()
        fixture.request = request("Ab12_CD-345")
        assertIs<SuccessResult>(fixture.load())
        fixture.client.body = "cover:second"
        fixture.request = request("Xy98_AB-765")
        val second = assertIs<SuccessResult>(fixture.load())
        assertEquals("second", assertIs<TestImage>(second.image).label)
        assertEquals(2, fixture.client.requests.size)

        fixture.loader.memoryCache?.clear()
        for ((id, label) in listOf("Ab12_CD-345" to "old", "Xy98_AB-765" to "second")) {
            fixture.request = request(id).newBuilder().networkCachePolicy(CachePolicy.DISABLED).build()
            val disk = assertIs<SuccessResult>(fixture.load())
            assertEquals(DataSource.DISK, disk.dataSource)
            assertEquals(label, assertIs<TestImage>(disk.image).label)
        }
        assertEquals(2, fixture.client.requests.size)
        assertEquals(null, fixture.diskBody(" "))
    }

    @Test
    fun realJpegBackupDecodesAndSurvivesOfflineReload() = withFixture(ttlMillis = DAY_MS, realDecoder = true) { fixture ->
        val output = java.io.ByteArrayOutputStream()
        val cover = java.awt.image.BufferedImage(128, 96, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 128) for (y in 0 until 96) cover.setRGB(x, y, (x shl 16) or (y shl 8) or 63)
        check(javax.imageio.ImageIO.write(cover, "jpg", output))
        fixture.client.jpeg = output.toByteArray()
        fixture.client.failFirst = true
        fixture.request = fixture.request.newBuilder().size(128, 96)
            .data(trackArtwork("Ab12_CD-345", "https://lh3.googleusercontent.com/absent"))
            .build()
        val initial = assertIs<SuccessResult>(fixture.load())
        assertEquals(128, initial.image.width)
        assertEquals(96, initial.image.height)
        assertEquals(2, fixture.client.requests.size)
        fixture.loader.memoryCache?.clear()
        fixture.request = fixture.request.newBuilder().networkCachePolicy(CachePolicy.DISABLED).build()
        val cached = assertIs<SuccessResult>(fixture.load())
        assertEquals(DataSource.DISK, cached.dataSource)
        assertEquals(128, cached.image.width)
        assertEquals(96, cached.image.height)
        assertEquals(2, fixture.client.requests.size)
    }

    @Test
    fun missingAlbumArtUsesIndependentVideoCacheEntry() = withFixture { fixture ->
        val id = "Ab12_CD-345"
        val album = "https://lh3.googleusercontent.com/cover"
        val fallback = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        fixture.client.failFirst = true
        fixture.request = fixture.request.newBuilder().data(trackArtwork(id, album)).diskCacheKey(album).build()
        assertIs<SuccessResult>(fixture.load())
        assertEquals(listOf(album, fallback), fixture.client.requests.map { it.url.toString() })
        assertEquals(null, fixture.diskBody(album))
        assertEquals("cover:old", fixture.diskBody(fallback))
        fixture.client.body = "cover:real"
        val recovered = assertIs<SuccessResult>(fixture.load())
        assertEquals("real", assertIs<TestImage>(recovered.image).label)
    }

    @Test
    fun noThumbnailAndBrokenMaxresUseHqExactlyOnce() = withFixture(ttlMillis = DAY_MS) { fixture ->
        val id = "Ab12_CD-345"
        val fallback = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        fixture.request = fixture.request.newBuilder().data(trackArtwork(id, null)).build()
        assertIs<SuccessResult>(fixture.load())
        assertEquals(fallback, fixture.client.requests.single().url.toString())
        fixture.request = fixture.request.newBuilder().data(fallback.replace("hqdefault", "maxresdefault")).build()
        fixture.client.code = 404
        assertIs<SuccessResult>(fixture.load())
        assertEquals(2, fixture.client.requests.size)
    }

    @Test
    fun missingBothSourcesDoesNotRecurseOrPoisonDisk() = withFixture { fixture ->
        val id = "Ab12_CD-345"
        val album = "https://lh3.googleusercontent.com/cover"
        fixture.client.code = 404
        fixture.request = fixture.request.newBuilder().data(trackArtwork(id, album)).build()
        assertIs<ErrorResult>(fixture.load())
        assertEquals(2, fixture.client.requests.size)
        assertEquals(null, fixture.diskBody(album))
        assertEquals(null, fixture.diskBody("https://i.ytimg.com/vi/$id/hqdefault.jpg"))
    }

    @Test
    fun noCrossHostRetryForUnrelatedOrOfflineRequests() = withFixture { fixture ->
        fixture.client.code = 404
        fixture.request = fixture.request.newBuilder().data(trackArtwork("Ab12_CD-345", URL)).build()
        assertIs<ErrorResult>(fixture.load())
        fixture.request = fixture.request.newBuilder()
            .data(trackArtwork("Ab12_CD-345", "https://lh3.googleusercontent.com/cover"))
            .networkCachePolicy(CachePolicy.DISABLED).build()
        assertIs<ErrorResult>(fixture.load())
        assertEquals(1, fixture.client.requests.size)
    }

    @Test
    fun memoryHitWithin24HoursDoesNotCallTheNetwork() = withFixture(ttlMillis = DAY_MS) { fixture ->
        fixture.prime()
        fixture.client.nowMillis += DAY_MS - 1
        fixture.client.body = "cover:new"

        val result = assertIs<SuccessResult>(fixture.load())

        assertEquals("old", assertIs<TestImage>(result.image).label)
        assertEquals(DataSource.MEMORY_CACHE, result.dataSource)
        assertEquals(0, fixture.client.requests.size)
        assertEquals("cover:old", fixture.diskBody())
        fixture.assertNoTemporaryEntries()
    }

    @Test
    fun freshDiskCacheKeepsItsAgeAfterMemoryIsCleared() = withFixture(ttlMillis = DAY_MS) { fixture ->
        fixture.prime()
        fixture.loader.memoryCache?.clear()
        fixture.client.nowMillis += DAY_MS - 1
        fixture.client.body = "cover:new"

        val diskResult = assertIs<SuccessResult>(fixture.load())

        assertEquals("old", assertIs<TestImage>(diskResult.image).label)
        assertEquals(DataSource.DISK, diskResult.dataSource)
        assertEquals(0, fixture.client.requests.size)

        // A disk hit must warm RAM without resetting the original response's TTL.
        fixture.client.nowMillis += 1
        val refreshedResult = assertIs<SuccessResult>(fixture.load())
        assertEquals("new", assertIs<TestImage>(refreshedResult.image).label)
        assertEquals(DataSource.NETWORK, refreshedResult.dataSource)
        assertEquals(1, fixture.client.requests.size)
        fixture.assertNoTemporaryEntries()
    }

    @Test
    fun cacheExpiresAt24HoursAndSuccessfulRefreshStartsANewTtl() = withFixture(ttlMillis = DAY_MS) { fixture ->
        fixture.prime()
        fixture.client.nowMillis += DAY_MS
        fixture.client.body = "cover:new"

        val refreshedResult = assertIs<SuccessResult>(fixture.load())

        assertEquals("new", assertIs<TestImage>(refreshedResult.image).label)
        assertEquals(DataSource.NETWORK, refreshedResult.dataSource)
        assertEquals(1, fixture.client.requests.size)
        assertEquals("cover:new", fixture.diskBody())

        fixture.client.requests.clear()
        fixture.client.nowMillis += DAY_MS - 1
        val cachedResult = assertIs<SuccessResult>(fixture.load())
        assertEquals("new", assertIs<TestImage>(cachedResult.image).label)
        assertEquals(DataSource.MEMORY_CACHE, cachedResult.dataSource)
        assertEquals(0, fixture.client.requests.size)
        fixture.assertNoTemporaryEntries()
    }

    @Test
    fun failedRefreshForcesExpiredCacheWithoutExtendingItsTtl() = withFixture(ttlMillis = DAY_MS) { fixture ->
        fixture.prime()
        fixture.loader.memoryCache?.clear()
        fixture.client.nowMillis += DAY_MS
        fixture.client.failure = IOException("offline")

        val fallbackResult = assertIs<SuccessResult>(fixture.load())

        assertEquals("old", assertIs<TestImage>(fallbackResult.image).label)
        assertEquals(DataSource.DISK, fallbackResult.dataSource)
        assertEquals(1, fixture.client.requests.size)
        assertEquals("cover:old", fixture.diskBody())

        fixture.client.requests.clear()
        fixture.client.nowMillis += 1
        fixture.client.failure = null
        fixture.client.body = "cover:new"
        val refreshedResult = assertIs<SuccessResult>(fixture.load())
        assertEquals("new", assertIs<TestImage>(refreshedResult.image).label)
        assertEquals(DataSource.NETWORK, refreshedResult.dataSource)
        assertEquals(1, fixture.client.requests.size)
        fixture.assertNoTemporaryEntries()
    }

    @Test
    fun networkReplacesAnImageAlreadyInMemoryAndOnDisk() = withFixture { fixture ->
        fixture.prime()
        fixture.client.body = "cover:new"

        val result = assertIs<SuccessResult>(fixture.load())

        assertEquals("new", assertIs<TestImage>(result.image).label)
        assertEquals(DataSource.NETWORK, result.dataSource)
        assertEquals(1, fixture.client.requests.size)
        assertEquals(URL, result.diskCacheKey)
        assertEquals("cover:new", fixture.diskBody())
        assertEquals(fixture.request, result.request)
        fixture.assertNoTemporaryEntries()

        fixture.loader.memoryCache?.clear()
        fixture.client.failure = IOException("offline")
        assertEquals("new", assertIs<TestImage>(assertIs<SuccessResult>(fixture.load()).image).label)
    }

    @Test
    fun offlineFallsBackToMemoryWithoutAnotherNetworkAttempt() = withFixture { fixture ->
        fixture.prime()
        fixture.client.failure = IOException("offline")

        val result = assertIs<SuccessResult>(fixture.load())

        assertEquals("old", assertIs<TestImage>(result.image).label)
        assertEquals(DataSource.MEMORY_CACHE, result.dataSource)
        assertEquals(URL, result.diskCacheKey)
        assertEquals(1, fixture.client.requests.size)
        assertEquals("cover:old", fixture.diskBody())
        fixture.assertNoTemporaryEntries()
    }

    @Test
    fun httpErrorsDoNotOverwriteTheDiskFallback() = withFixture { fixture ->
        fixture.prime()
        for (code in listOf(403, 404, 500)) {
            fixture.loader.memoryCache?.clear()
            fixture.client.requests.clear()
            fixture.client.code = code
            fixture.client.body = "error:$code"

            val result = assertIs<SuccessResult>(fixture.load())

            assertEquals("old", assertIs<TestImage>(result.image).label)
            assertEquals(DataSource.DISK, result.dataSource)
            assertEquals(1, fixture.client.requests.size)
            assertEquals("cover:old", fixture.diskBody())
            fixture.assertNoTemporaryEntries()
        }
    }

    @Test
    fun undecodableSuccessfulResponseDoesNotOverwriteTheDiskFallback() = withFixture { fixture ->
        fixture.prime()
        fixture.loader.memoryCache?.clear()
        fixture.client.body = "not an image"

        val result = assertIs<SuccessResult>(fixture.load())

        assertEquals("old", assertIs<TestImage>(result.image).label)
        assertEquals(DataSource.DISK, result.dataSource)
        assertEquals(1, fixture.client.requests.size)
        assertEquals("cover:old", fixture.diskBody())
        fixture.assertNoTemporaryEntries()
    }

    @Test
    fun missingCacheReturnsTheOriginalNetworkFailure() = withFixture { fixture ->
        val failure = SocketTimeoutException("network timed out")
        fixture.client.failure = failure

        val result = assertIs<ErrorResult>(fixture.load())

        assertSame(failure, result.throwable)
        assertEquals(fixture.request, result.request)
        assertEquals(1, fixture.client.requests.size)
        fixture.assertNoTemporaryEntries(expectedEntries = 0)
    }

    @Test
    fun explicitCacheKeysAreKeptForNetworkAndMemoryFallback() = withFixture { fixture ->
        fixture.request = fixture.request.newBuilder()
            .diskCacheKey(URL + "BIGGER")
            .memoryCacheKey("header-cover")
            .build()
        fixture.prime()
        fixture.client.body = "cover:new"

        val networkResult = assertIs<SuccessResult>(fixture.load())

        assertEquals(URL + "BIGGER", networkResult.diskCacheKey)
        assertEquals("header-cover", networkResult.memoryCacheKey?.key)
        assertEquals("cover:new", fixture.diskBody(URL + "BIGGER"))
        fixture.client.failure = IOException("offline")

        val cachedResult = assertIs<SuccessResult>(fixture.load())

        assertEquals(DataSource.MEMORY_CACHE, cachedResult.dataSource)
        assertEquals("new", assertIs<TestImage>(cachedResult.image).label)
        assertEquals(URL + "BIGGER", cachedResult.diskCacheKey)
        fixture.assertNoTemporaryEntries()
    }

    @Test
    fun localFilesAreNotSentThroughTheNetworkFirstPath() = withFixture { fixture ->
        val file = fixture.directory.resolve("local.img").toFile()
        file.writeText("cover:local")
        val request = fixture.request.newBuilder().data(file.toURI().toString()).build()

        val result = assertIs<SuccessResult>(fixture.loader.execute(request))

        assertEquals("local", assertIs<TestImage>(result.image).label)
        assertEquals(0, fixture.client.requests.size)
    }

    @Test
    fun explicitlyCacheOnlyRequestsDoNotTryTheNetwork() = withFixture { fixture ->
        fixture.prime()
        val request = fixture.request.newBuilder()
            .networkCachePolicy(CachePolicy.DISABLED)
            .build()

        val result = assertIs<SuccessResult>(fixture.loader.execute(request))

        assertEquals("old", assertIs<TestImage>(result.image).label)
        assertEquals(0, fixture.client.requests.size)
    }

    @Test
    fun cancellationPropagatesInsteadOfFallingBack() = withFixture { fixture ->
        fixture.prime()
        fixture.loader.memoryCache?.clear()
        fixture.client.failure = CancellationException("request cancelled")

        assertFailsWith<CancellationException> { fixture.load() }

        assertEquals(1, fixture.client.requests.size)
        assertEquals("cover:old", fixture.diskBody())
        fixture.assertNoTemporaryEntries()
    }

    @Test
    fun cancellationAfterDecodingDoesNotLeaveADeadStagingKeyInMemory() = withFixture { fixture ->
        fixture.prime()
        fixture.client.body = "cover:new"
        fixture.client.cancelAfterDecode = true

        assertFailsWith<CancellationException> { fixture.load() }

        assertEquals("cover:old", fixture.diskBody())
        fixture.assertNoTemporaryEntries()
        fixture.client.cancelAfterDecode = false
        fixture.client.failure = IOException("offline")
        val result = assertIs<SuccessResult>(fixture.load())
        assertEquals("old", assertIs<TestImage>(result.image).label)
    }

    private fun withFixture(
        ttlMillis: Long = 0L,
        realDecoder: Boolean = false,
        block: suspend (Fixture) -> Unit,
    ) = runBlocking {
        val fixture = Fixture(ttlMillis, realDecoder)
        try {
            block(fixture)
        } finally {
            fixture.loader.shutdown()
            fixture.diskCache.shutdown()
            fixture.directory.toFile().deleteRecursively()
        }
    }

    private class Fixture(ttlMillis: Long, realDecoder: Boolean) {
        val directory = Files.createTempDirectory("coil-network-first-test")
        val diskCache = DiskCache.Builder()
            .directory(directory.resolve("cache").toString().toPath())
            .maxSizeBytes(1024L * 1024)
            .build()
        val client = TestNetworkClient()
        lateinit var loader: ImageLoader
            private set
        var request = ImageRequest.Builder(PlatformContext.INSTANCE)
            .data(URL)
            .size(1, 1)
            .build()

        init {
            loader = ImageLoader.Builder(PlatformContext.INSTANCE)
                .mainCoroutineContext(Dispatchers.Unconfined)
                .diskCache(diskCache)
                .components {
                    add(NetworkFirstInterceptor(ttlMillis = ttlMillis, nowMillis = { client.nowMillis }) { loader })
                    add(Interceptor { chain ->
                        val result = chain.proceed()
                        if (client.cancelAfterDecode && result is SuccessResult && result.dataSource == DataSource.NETWORK) {
                            throw CancellationException("cancelled after decoding")
                        }
                        result
                    })
                    add(NetworkFetcher.Factory(networkClient = { client }))
                    if (!realDecoder) add(Decoder.Factory { result, _, _ ->
                        Decoder {
                            val body = result.source.source().readUtf8()
                            if (!body.startsWith("cover:")) throw IOException("Image could not be decoded")
                            DecodeResult(TestImage(body.removePrefix("cover:")), isSampled = false)
                        }
                    })
                }
                .build()
        }

        suspend fun load() = loader.execute(request)

        suspend fun prime() {
            assertIs<SuccessResult>(load())
            client.requests.clear()
        }

        fun diskBody(key: String = URL): String? = diskCache.openSnapshot(key)?.use { snapshot ->
            diskCache.fileSystem.read(snapshot.data) { readUtf8() }
        }

        fun assertNoTemporaryEntries(expectedEntries: Int = 1) {
            val entryFiles = diskCache.fileSystem.list(diskCache.directory)
                .filter { it.name.endsWith(".0") || it.name.endsWith(".1") }
            assertEquals(expectedEntries * 2, entryFiles.size)
            loader.memoryCache?.keys?.forEach { key ->
                val value = loader.memoryCache?.get(key)
                assertFalse(value?.extras?.values?.any { it.toString().startsWith("coil-network-first:") } == true)
            }
        }
    }

    private class TestNetworkClient : NetworkClient {
        val requests = mutableListOf<NetworkRequest>()
        var code = 200
        var failFirst = false
        var jpeg: ByteArray? = null
        var body = "cover:old"
        var failure: Exception? = null
        var cancelAfterDecode = false
        var nowMillis = 1_800_000_000_000L

        override suspend fun <T> executeRequest(
            request: NetworkRequest,
            block: suspend (NetworkResponse) -> T,
        ): T {
            // Match OkHttp's only-if-cached behaviour without a socket or an HTTP cache.
            if (request.headers["Cache-Control"]?.contains("only-if-cached") == true) {
                return block(NetworkResponse(code = 504))
            }
            requests += request
            failure?.let { throw it }
            val response = NetworkResponse(
                code = if (failFirst && requests.size == 1) 404 else code,
                requestMillis = nowMillis,
                responseMillis = nowMillis,
                headers = NetworkHeaders.Builder().set("Content-Type", if (jpeg == null) "image/test" else "image/jpeg").build(),
                body = NetworkResponseBody(Buffer().write(jpeg ?: body.encodeToByteArray())),
            )
            try {
                return block(response)
            } finally {
                response.body?.close()
            }
        }
    }

    private class TestImage(val label: String) : Image {
        override val size = 4L
        override val width = 1
        override val height = 1
        override val shareable = true

        override fun draw(canvas: Canvas) = error("These cache tests do not draw images")
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val URL = "https://example.test/cover.img"
    }
}
