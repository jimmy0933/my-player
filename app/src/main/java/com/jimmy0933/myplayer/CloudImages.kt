package com.jimmy0933.myplayer

import android.content.Context
import coil.ImageLoader
import coil.request.ImageRequest
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Image loading for Drive photos. Google answers with no-cache headers, so the
 * default loader downloaded a full photo again every time it was opened. This
 * loader keeps them in its disk cache, and adds a token on the network thread
 * (never the UI thread), so a photo opened before its token was ready still loads.
 */
object CloudImages {
    private const val ACCOUNT_HEADER = "X-MyPlayer-Account"
    @Volatile private var loader: ImageLoader? = null

    /** Shared HTTP client. Pings find a dead connection soon after Wi-Fi/mobile changes. */
    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS)
            .dns(RememberingDns)
            .build()
    }

    /**
     * Phones sometimes fail a single name lookup while online. The last good
     * addresses are used then, so a video does not wait for the next retry.
     */
    private object RememberingDns : okhttp3.Dns {
        private val known = java.util.concurrent.ConcurrentHashMap<String, List<java.net.InetAddress>>()
        override fun lookup(hostname: String): List<java.net.InetAddress> = try {
            okhttp3.Dns.SYSTEM.lookup(hostname).also { known[hostname] = it }
        } catch (e: java.net.UnknownHostException) {
            known[hostname] ?: throw e
        }
    }

    /** The video on screen is still filling its buffer: preloading must wait. */
    @Volatile var playerBusy = false

    /** False while the app is not visible: nothing is loaded ahead then. */
    @Volatile var appVisible = true

    /** Blocking: background transfers pause (up to [maxMs]) while a video needs the network. */
    fun yieldToPlayer(maxMs: Long) {
        var waited = 0L
        while (playerBusy && waited < maxMs) { Thread.sleep(100); waited += 100 }
    }

    fun loader(context: Context): ImageLoader = loader ?: synchronized(this) {
        loader ?: run {
            val app = context.applicationContext
            val client = http.newBuilder().addInterceptor { chain ->
                val original = chain.request()
                val account = original.header(ACCOUNT_HEADER)
                    ?: return@addInterceptor chain.proceed(original)
                val token = runCatching { CloudDrive.tokenBlocking(app, account) }.getOrNull()
                    ?: CloudDrive.cachedToken(account)
                fun send(value: String?) = chain.proceed(
                    original.newBuilder().removeHeader(ACCOUNT_HEADER).apply {
                        if (value != null) header("Authorization", "Bearer $value")
                    }.build())
                val response = send(token)
                if (response.code != 401 || token == null) return@addInterceptor response
                // Rejected token: get a new one and try once more.
                CloudDrive.forgetToken(token)
                val renewed = runCatching { CloudDrive.tokenBlocking(app, account) }.getOrNull()
                    ?: return@addInterceptor response
                response.close()
                send(renewed)
            }.build()
            ImageLoader.Builder(app)
                .okHttpClient(client)
                .respectCacheHeaders(false)
                .build()
        }.also { loader = it }
    }

    /** Full-screen request for a Drive photo; the disk cache key is the file's URL. */
    fun request(context: Context, media: LocalMedia): ImageRequest =
        ImageRequest.Builder(context).data(media.uri).crossfade(false).apply {
            (media.cloudAccount ?: CloudDrive.accounts(context).firstOrNull())
                ?.let { addHeader(ACCOUNT_HEADER, it) }
        }.build()

    /**
     * Loads the item into the caches ahead of time (photos and [seconds] of a video).
     * False when [keepGoing] stopped it before the end.
     */
    fun prefetch(context: Context, media: LocalMedia, seconds: Int, keepGoing: () -> Boolean): Boolean {
        if (!CloudDrive.isCloud(media)) return true
        if (media.isVideo) return CloudDrive.prefetchVideo(context, media, seconds, keepGoing)
        loader(context).enqueue(request(context, media))
        return true
    }
}
