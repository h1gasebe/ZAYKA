package com.maxrave.simpmusic.network

import android.content.Context
import android.util.Log
import io.github.oviron.libbyedpi.ByeDpi
import io.github.oviron.libbyedpi.ByeDpiConfig
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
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
                    ByeDpi.start(
                        ByeDpiConfig(
                            listOf(
                                "-i", LOOPBACK,
                                "-p", PORT.toString(),
                                // Force IPv4 for the upstream connection: emulators and some
                                // providers have an unusable IPv6 route that otherwise times out.
                                "--no-ipv6",
                                // --auto only defines when the following strategy group is used;
                                // include actual packet obfuscation strategies (upstream example).
                                "--disorder", "1",
                                "--auto=torst",
                                "--tlsrec", "1+s",
                            ),
                        ),
                    )
                }
                proxySelector.enabled = true
                Logger.i(TAG, "ByeDPI is RUNNING on $LOOPBACK:$PORT; YouTube-family traffic is routed through local SOCKS5")
                Log.i(TAG, "YouTube DPI bypass is running on $LOOPBACK:$PORT")
            } catch (cancelled: CancellationException) {
                proxySelector.enabled = false
                throw cancelled
            } catch (error: Exception) {
                proxySelector.enabled = false
                Logger.e(TAG, "ByeDPI START FAILED: ${error.stackTraceToString()}")
                Log.e(TAG, "Could not start the local ByeDPI proxy; YouTube requests will use the normal route", error)
            }
        } else {
            // Stop routing through the proxy before shutting down its listener.
            proxySelector.enabled = false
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
        var enabled: Boolean = false

        override fun select(uri: URI): List<Proxy> {
            val host = uri.host?.lowercase() ?: return fallback?.select(uri) ?: listOf(Proxy.NO_PROXY)
            if (!enabled || ByeDpi.state.value !is ByeDpi.State.Running || !YOUTUBE_HOSTS.any { host == it || host.endsWith(".$it") }) {
                return fallback?.select(uri) ?: listOf(Proxy.NO_PROXY)
            }
            if (reportedRoute.compareAndSet(false, true)) {
                Logger.i(TAG, "Selected local SOCKS5 for media traffic")
            }
            return listOf(LOCAL_SOCKS, Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI, socketAddress: SocketAddress, exception: java.io.IOException) {
            Logger.w(TAG, "Proxy connection failed: ${exception.javaClass.simpleName}")
            fallback?.connectFailed(uri, socketAddress, exception)
        }
    }

    private companion object {
        const val TAG = "YouTubeDpiBypass"
        const val LOOPBACK = "127.0.0.1"
        const val PORT = 10808
        val LOCAL_SOCKS = Proxy(Proxy.Type.SOCKS, InetSocketAddress(LOOPBACK, PORT))
        val YOUTUBE_HOSTS = setOf(
            "youtube.com",
            "youtube-nocookie.com",
            "youtube.googleapis.com",
            "youtubei.googleapis.com",
            "googlevideo.com",
            "ytimg.com",
            "youtu.be",
        )
        val selectorInstallLock = Any()
        val reportedRoute = java.util.concurrent.atomic.AtomicBoolean(false)

        @Volatile
        var installed = false
    }
}
