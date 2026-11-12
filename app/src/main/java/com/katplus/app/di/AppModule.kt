package com.katplus.app.di

import android.content.Context
import androidx.room.Room
import com.katplus.app.data.cache.MusicCacheManager
import com.katplus.app.data.local.AppDatabase
import com.katplus.app.data.local.dao.TrackDao
import com.katplus.app.data.remote.NativeVkClient
import com.katplus.app.data.repository.MusicRepositoryImpl
import com.katplus.app.data.repository.MusicRepository
import com.katplus.app.data.session.UserSession
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import androidx.media3.datasource.cache.CacheDataSource
import okhttp3.OkHttpClient
import javax.inject.Singleton
import java.util.concurrent.TimeUnit

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideContext(@ApplicationContext context: Context): Context {
        return context
    }

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase {
        return Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            "music_db"
        )
            // Explicit migrations only — never destructive. Wiping the DB
            // orphans the user's downloaded MP3s in SimpleCache (only the
            // metadata rows are gone; the bytes are still on disk).
            .addMigrations(
                AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8,
                AppDatabase.MIGRATION_8_9,
                AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11,
                AppDatabase.MIGRATION_11_12,
                AppDatabase.MIGRATION_12_13,
                AppDatabase.MIGRATION_13_14
            )
            // Versions 1–5 were pre-release internal builds. If anyone is
            // still on one of those, fall back to wipe rather than crashing
            // the first launch with IllegalStateException.
            .fallbackToDestructiveMigrationFrom(1, 2, 3, 4, 5)
            .build()
    }

    @Provides
    @Singleton
    fun provideTrackDao(db: AppDatabase): TrackDao {
        return db.trackDao()
    }

    @Provides
    @Singleton
    fun provideDownloadQueueDao(db: AppDatabase): com.katplus.app.data.local.dao.DownloadQueueDao {
        return db.downloadQueueDao()
    }

    @Provides
    @Singleton
    fun providePlaylistTrackDao(db: AppDatabase): com.katplus.app.data.local.dao.PlaylistTrackDao {
        return db.playlistTrackDao()
    }

    @Provides
    @Singleton
    fun provideLibraryTrackDao(db: AppDatabase): com.katplus.app.data.local.dao.LibraryTrackDao {
        return db.libraryTrackDao()
    }

    @Provides
    @Singleton
    fun provideLikedTrackDao(db: AppDatabase): com.katplus.app.data.local.dao.LikedTrackDao {
        return db.likedTrackDao()
    }

    @Provides
    @Singleton
    fun providePlaylistDao(db: AppDatabase): com.katplus.app.data.local.dao.PlaylistDao {
        return db.playlistDao()
    }

    @Provides
    @Singleton
    fun provideEqProfileDao(db: AppDatabase): com.katplus.app.data.local.dao.EqProfileDao {
        return db.eqProfileDao()
    }

    @Provides
    @Singleton
    fun providePendingUploadDao(db: AppDatabase): com.katplus.app.data.local.dao.PendingUploadDao {
        return db.pendingUploadDao()
    }

    @Provides
    @Singleton
    fun provideSearchHistoryDao(db: AppDatabase): com.katplus.app.data.local.dao.SearchHistoryDao {
        return db.searchHistoryDao()
    }

    @Provides
    @Singleton
    fun providePendingPlaylistOpDao(db: AppDatabase): com.katplus.app.data.local.dao.PendingPlaylistOpDao {
        return db.pendingPlaylistOpDao()
    }

    @Provides
    @Singleton
    fun provideNativeVkClient(): NativeVkClient {
        return NativeVkClient()
    }

    // K-34: the redundant `provideUserSession` @Provides that used to live here
    // is gone — UserSession has an @Inject constructor and that is the single
    // source of truth. `provideContext` above stays: it is the qualifier
    // several bindings need.

    @Provides
    @Singleton
    fun provideMusicRepository(
        @ApplicationContext context: Context,
        // Lazy so the native .so loads only on first real use (see MusicRepositoryImpl).
        nativeClient: dagger.Lazy<NativeVkClient>,
        userSession: UserSession,
        tokenRefresher: com.katplus.app.data.session.VkTokenRefresher,
        authRefreshClient: com.katplus.app.data.session.VkAuthRefreshClient,
        appSettings: com.katplus.app.data.session.AppSettings,
        trackDao: TrackDao,
        playlistTrackDao: com.katplus.app.data.local.dao.PlaylistTrackDao,
        libraryTrackDao: com.katplus.app.data.local.dao.LibraryTrackDao,
        likedTrackDao: com.katplus.app.data.local.dao.LikedTrackDao,
        okHttpClient: okhttp3.OkHttpClient,
        appLogger: com.katplus.app.data.log.AppLogger,
        playlistDao: com.katplus.app.data.local.dao.PlaylistDao,
        deviceIdProvider: com.katplus.app.data.session.VkDeviceIdProvider,
        userAgentProvider: com.katplus.app.data.session.VkUserAgentProvider,
        esm: com.katplus.app.data.storage.ExternalStorageManager,
        pendingPlaylistOpDao: com.katplus.app.data.local.dao.PendingPlaylistOpDao
    ): MusicRepository {
        return MusicRepositoryImpl(
            context, nativeClient, userSession, tokenRefresher, authRefreshClient, appSettings,
            trackDao, playlistTrackDao, libraryTrackDao, likedTrackDao,
            okHttpClient, appLogger, playlistDao, deviceIdProvider, userAgentProvider, esm,
            pendingPlaylistOpDao
        )
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS) // disable overall timeout — large downloads can be slow
            .apply {
                // Only log in debug builds to avoid leaking access_token/sig in URLs
                if (com.vkontakte.music.BuildConfig.DEBUG) {
                    addInterceptor { chain ->
                        val req = chain.request()
                        val safeUrl = "${req.url.scheme}://${req.url.host}${req.url.encodedPath}"
                        val t0 = System.nanoTime()
                        val resp = chain.proceed(req)
                        val dt = (System.nanoTime() - t0) / 1_000_000
                        android.util.Log.d("OkHttp", "${req.method} $safeUrl → ${resp.code} (${dt}ms)")
                        resp
                    }
                }
            }
            .build()
    }

    @Provides
    @Singleton
    fun provideCacheDataSourceFactory(@ApplicationContext context: Context): androidx.media3.datasource.cache.CacheDataSource.Factory {
        return MusicCacheManager.createCacheDataSourceFactory(context)
    }
}
