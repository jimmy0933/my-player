package com.jimmy0933.myplayer

import android.content.Context
import coil.ImageLoader
import coil.request.ImageRequest
import okhttp3.OkHttpClient

/**
 * Image loading for Drive photos. Google answers with no-cache headers, so the
 * default loader downloaded a full photo again every time it was opened. This
 * loader keeps them in its disk cache, and adds a token on the network thread
 * (never the UI thread), so a photo opened before its token was ready still loads.
 */
object CloudImages {
    private const val ACCOUNT_HEADER = "X-MyPlayer-Account"
    @Volatile private var loader: ImageLoader? = null

    fun loader(context: Context): ImageLoader = loader ?: synchronized(this) {
        loader ?: run {
            val app = context.applicationContext
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val original = chain.request()
                val account = original.header(ACCOUNT_HEADER)
                    ?: return@addInterceptor chain.proceed(original)
                val token = runCatching { CloudDrive.tokenBlocking(app, account) }.getOrNull()
                    ?: CloudDrive.cachedToken(account)
                chain.proceed(original.newBuilder().removeHeader(ACCOUNT_HEADER).apply {
                    if (token != null) header("Authorization", "Bearer $token")
                }.build())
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

    /** Loads the item into the caches ahead of time (photos and video starts). */
    fun prefetch(context: Context, media: LocalMedia) {
        if (!CloudDrive.isCloud(media)) return
        if (media.isVideo) CloudDrive.prefetchVideo(context, media)
        else loader(context).enqueue(request(context, media))
    }
}
