package com.katplus.app.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.graphics.drawable.toBitmap
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import coil.imageLoader
import coil.request.ImageRequest
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.katplus.app.data.cache.CoverCacheKey
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Routes MediaSession artwork (notification shade, BT/Android Auto displays)
 * through Coil instead of Media3's network-only DataSourceBitmapLoader.
 *
 * Why: the app's covers live in Coil's disk cache under stable identity keys
 * ("vkart:<id>" — see [CoverCacheKey]) because VK rotates the signed cover
 * URLs. The default loader fetches the raw URL over the network, so offline
 * the shade lost its artwork even though the exact image sat on disk. The
 * track id arrives tagged in the uri fragment (set by artworkUriFor in the VM
 * and by HeadlessQueueController); we strip it before the fetch and use it as
 * the disk key, so shade artwork shares one cache entry with the UI.
 */
@UnstableApi
class CoilBitmapLoader(private val context: Context) : BitmapLoader {

    private companion object {
        // decodeBitmap is only hit when artworkData bytes are set (we never set
        // them), but keep the decode off the main thread regardless. Shared
        // per process: a per-instance executor was never shut down, so every
        // service re-creation leaked one idle thread.
        val decodeExecutor: ExecutorService by lazy { Executors.newSingleThreadExecutor() }
    }

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
        val future = SettableFuture.create<Bitmap>()
        decodeExecutor.execute {
            try {
                val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size)
                    ?: throw IllegalArgumentException("Could not decode image data")
                future.set(bitmap)
            } catch (t: Throwable) {
                future.setException(t)
            }
        }
        return future
    }

    // The session stack calls the (Uri)-only default, which forwards null
    // options. Coil owns the decode, so custom BitmapFactory.Options can't be
    // honoured — nothing in media3-session 1.2.1 passes non-null ones.
    override fun loadBitmap(uri: Uri, options: BitmapFactory.Options?): ListenableFuture<Bitmap> {
        val future = SettableFuture.create<Bitmap>()
        val trackId = CoverCacheKey.trackIdFromArtworkUri(uri)
        val clean = CoverCacheKey.strippedArtworkUri(uri)
        val request = ImageRequest.Builder(context)
            .data(if (clean.scheme == "file") java.io.File(clean.path ?: clean.toString()) else clean)
            // Notification RemoteViews cannot render hardware bitmaps.
            .allowHardware(false)
            // Cap decode: VK covers are often 600+ px natives; the shade needs
            // far less and the large-icon copy is made by the framework anyway.
            .size(720)
            .apply { trackId?.let { diskCacheKey(CoverCacheKey.track(it)) } }
            .target(
                onSuccess = { drawable -> future.set(drawable.toBitmap()) },
                onError = { future.setException(java.io.IOException("artwork load failed: $clean")) }
            )
            .build()
        context.imageLoader.enqueue(request)
        return future
    }
}
