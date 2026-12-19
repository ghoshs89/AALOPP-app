package com.puzzlequest.app

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.SvgDecoder
import coil.memory.MemoryCache
import com.puzzlequest.app.data.db.PuzzleQuestDatabase
import com.puzzlequest.app.data.repository.LearnerRepository
import com.puzzlequest.app.sync.SecureTokenStore
import com.puzzlequest.app.sync.SupabaseAuthManager
import com.puzzlequest.app.sync.SyncRepository
import com.puzzlequest.app.sync.SyncWorker

class PuzzleQuestApplication : Application(), ImageLoaderFactory {
    val database: PuzzleQuestDatabase by lazy { PuzzleQuestDatabase(this) }
    val authManager: SupabaseAuthManager by lazy { SupabaseAuthManager(SecureTokenStore(this)) }
    val syncRepository: SyncRepository by lazy {
        SyncRepository(
            context = this,
            db = database,
            authManager = authManager,
            onDataChanged = { repository.notifyExternalSync() },
        )
    }
    val repository: LearnerRepository by lazy {
        LearnerRepository(
            context = this,
            db = database,
            syncRepository = syncRepository,
        )
    }

    override fun onCreate() {
        super.onCreate()
        CrashStore.install(this)
        SyncWorker.schedulePeriodic(this)
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .components { add(SvgDecoder.Factory()) }
            .networkObserverEnabled(false)
            .allowHardware(false)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.15)
                    .build()
            }
            .build()
}
