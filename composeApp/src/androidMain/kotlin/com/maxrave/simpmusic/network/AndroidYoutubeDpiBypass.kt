package com.maxrave.simpmusic.network

import android.content.Context
import android.util.Log
import io.github.oviron.libbyedpi.ByeDpi
import io.github.oviron.libbyedpi.ByeDpiConfig
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI

/**
 * App-scoped YouTube DPI workaround. ByeDPI listens on loopback as a SOCKS5 proxy; this does not
 * create an Android VPN and does not route traffic belonging to other apps.
 */
class AndroidYoutubeDpiBypass(context: Context) {
    private val appContext = context.applicationContext
    private val mutex = Mutex()

    private val proxySelector = YouTubeProxySelector(ProxySelector.getDefault())
    private var port = 0

    fun installProxySelector() {
        synchronized(selectorInstallLock) {
            if (!installed) {
                ProxySelector.setDefault(proxySelector)
                installed = true
            }
        }
    }

    suspend fun setEnabled(shouldEnable: Boolean) = mutex.withLock {
        installProxySelector()
        if (shouldEnable) {
            try {
                if (!ByeDpi.isLoaded()) {
                    ByeDpi.load(appContext.applicationInfo.nativeLibraryDir)
                }
                val current = ByeDpi.state.value
                if (current !is ByeDpi.State.Running) {
                    if (current !is ByeDpi.State.Idle && current !is ByeDpi.State.Failed) {
                        ByeDpi.stop()
                    }
                    // Coexist with other installations. Publish the endpoint only after JNI binds.
                    port = ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { it.localPort }
                    ByeDpi.start(
                        ByeDpiConfig(
                            listOf(
                                "-i", LOOPBACK,
                                "-p", port.toString(),
                                // Force IPv4 for the upstream connection: emulators and some
                                // providers have an unusable IPv6 route that otherwise times out.
                                "--no-ipv6",
                                // The media clients use TCP. Apply the tested incremental split
                                // on the first attempt instead of waiting for a reset.
                                "--no-udp", "-d1", "-s1+s", "-s3+s", "-s6+s",
                                "-s9+s", "-s12+s", "-s15+s", "-s20+s", "-s30+s",
                            ),
                        ),
                    )
                }
                check(port > 0 && ByeDpi.state.value is ByeDpi.State.Running)
                proxySelector.endpoint = Proxy(Proxy.Type.SOCKS, InetSocketAddress(LOOPBACK, port))
                Logger.i(TAG, "ByeDPI is RUNNING on loopback for YouTube traffic")
                Log.i(TAG, "YouTube DPI bypass is running on loopback")
            } catch (cancelled: CancellationException) {
                proxySelector.endpoint = null
                throw cancelled
            } catch (error: Exception) {
                proxySelector.endpoint = null
                Logger.e(TAG, "ByeDPI START FAILED: ${error.stackTraceToString()}")
                Log.e(TAG, "Could not start the local ByeDPI proxy; YouTube requests will use the normal route", error)
            }
        } else {
            // Stop routing through the proxy before shutting down its listener.
            proxySelector.endpoint = null
            if (ByeDpi.isLoaded() && ByeDpi.state.value !is ByeDpi.State.Idle) {
                try {
                    ByeDpi.stop()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "Could not stop the local ByeDPI proxy cleanly", failure)
                }
            }
        }
    }

    private class YouTubeProxySelector(private val fallback: ProxySelector?) : ProxySelector() {
        @Volatile
        var endpoint: Proxy? = null

        override fun select(uri: URI): List<Proxy> {
            val host = uri.host?.lowercase() ?: return fallback?.select(uri) ?: listOf(Proxy.NO_PROXY)
            val local = endpoint
            if (local == null || ByeDpi.state.value !is ByeDpi.State.Running || !YOUTUBE_HOSTS.any { host == it || host.endsWith(".$it") }) {
                return fallback?.select(uri) ?: listOf(Proxy.NO_PROXY)
            }
            if (reportedRoute.compareAndSet(false, true)) {
                Logger.i(TAG, "Selected local SOCKS5 for media traffic")
            }
            // A second direct route re-enters the same stalled handshake after a proxy failure.
            return listOf(local)
        }

        override fun connectFailed(uri: URI, socketAddress: SocketAddress, exception: java.io.IOException) {
            Logger.w(TAG, "Proxy connection failed: ${exception.javaClass.simpleName}")
            fallback?.connectFailed(uri, socketAddress, exception)
        }
    }

    private companion object {
        const val TAG = "YouTubeDpiBypass"
        const val LOOPBACK = "127.0.0.1"
        val YOUTUBE_HOSTS = setOf(
            "youtube.com",
            "youtube-nocookie.com",
            "youtube.googleapis.com",
            "youtubei.googleapis.com",
            "googlevideo.com",
            "ytimg.com",
            "yt3.googleusercontent.com",
            "youtu.be",
        )
        val selectorInstallLock = Any()
        val reportedRoute = java.util.concurrent.atomic.AtomicBoolean(false)

        @Volatile
        var installed = false
    }
}
