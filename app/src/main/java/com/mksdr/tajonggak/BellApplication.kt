package com.mksdr.tajonggak

import android.app.Application
import android.os.Handler
import android.os.HandlerThread
import androidx.room.Room
import java.io.File
import java.time.ZonedDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex

class BellApplication : Application() {
    private val bellMutationLock = Mutex()
    internal val playbackCoordinator = PlaybackCoordinator()

    // MediaPlayer operations and callbacks share a Looper off the UI thread.
    private val audioDispatcher by lazy {
        val audioThread = HandlerThread("BellAudio").apply { start() }
        Handler(audioThread.looper).asCoroutineDispatcher("BellAudio")
    }

    internal fun createBellAudioPlayer(): BellAudioPlayer = createAndroidBellAudioPlayer(this, audioDispatcher)

    internal val audioPreviewPlayer by lazy {
        AudioPreviewPlayer(
            audioPlayer = createBellAudioPlayer(),
            coordinator = playbackCoordinator,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        )
    }

    internal val database: BellDatabase by lazy {
        Room.databaseBuilder(this, BellDatabase::class.java, "bells.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .build()
    }

    // The receiver can be the first component in a new process.
    internal val repository by lazy {
        BellRepository(
            dao = database.bells(),
            alarms = BellScheduler(this),
            monotonicNowMillis = { System.nanoTime() / 1_000_000L },
            changes = bellMutationLock,
            now = { ZonedDateTime.now() }
        )
    }

    internal val audioAssetRepository by lazy {
        AudioAssetRepository(
            audioAssetDao = database.audioAssets(),
            bellDao = database.bells(),
            transactionRunner = RoomDatabaseTransactionRunner(database),
            fileStore = AudioFileStore(File(filesDir, AUDIO_ASSETS_DIRECTORY)),
            metadataProbe = AndroidAudioMetadataProbe(),
            uriOpener = ContentResolverAudioUriOpener(contentResolver),
            bellMutationLock = bellMutationLock
        )
    }
}
