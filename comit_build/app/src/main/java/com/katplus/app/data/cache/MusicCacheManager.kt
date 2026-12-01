package com.katplus.app.data.cache

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

object MusicCacheManager {
    @Volatile
    private var simpleCache: SimpleCache? = null

    @Volatile
    private var databaseProvider: StandaloneDatabaseProvider? = null

    fun getDatabaseProvider(context: Context): StandaloneDatabaseProvider {
        return databaseProvider ?: synchronized(this) {
            databaseProvider ?: StandaloneDatabaseProvider(context).also { databaseProvider = it }
        }
    }

    /**
     * Releases the SimpleCache instance so its files can be deleted from disk.
     * Subsequent [getCache] calls will rebuild a fresh instance against the
     * (now-empty) directory. Safe to call when no playback is active; if a
     * data source still holds the cache reference it may throw on next read.
     */
    fun releaseCache() {
        synchronized(this) {
            try { simpleCache?.release() } catch (_: Throwable) { /* already released */ }
            simpleCache = null
        }
    }

    fun getCache(context: Context): SimpleCache {
        return simpleCache ?: synchronized(this) {
            // NoOp evictor = unbounded growth. Explicit user downloads (☁️ tap)
            // must never disappear silently — with LRU + a 15 GB library the
            // cache would constantly cycle, leaving tracks marked isCached=true
            // in Room while their bytes had been evicted, so playback would
            // randomly fall through to network and fail offline. Disk space
            // is the new ceiling; if the user wants to trim they can clear
            // app data or remove specific tracks via the UI.
            simpleCache ?: SimpleCache(
                File(context.cacheDir, "media3_cache"),
                NoOpCacheEvictor(),
                getDatabaseProvider(context)
            ).also { simpleCache = it }
        }
    }

    /**
     * Builds a Media3 cache factory that transparently handles every URI scheme
     * we ever pass to ExoPlayer:
     *  - http(s) → cached via [SimpleCache], upstream [DefaultHttpDataSource]
     *  - file:// → handled by [DefaultDataSource]'s file source (offline playback
     *    of tracks downloaded by [DownloadManager])
     *  - content://, asset://, rtmp://, etc. → covered by [DefaultDataSource]
     *
     * Uses [DefaultDataSource.Factory] as the upstream so file:// URIs do NOT go
     * through the HTTP data source — that was the missing wire that made offline
     * playback fail on cached tracks.
     */
    fun createCacheDataSourceFactory(context: Context): CacheDataSource.Factory {
        val cache = getCache(context)
        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
        // DefaultDataSource fans out by scheme: file/asset/content/data → local
        // sources; http(s) → the http factory we provide.
        val upstream = DefaultDataSource.Factory(context, httpDataSourceFactory)

        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }
}
