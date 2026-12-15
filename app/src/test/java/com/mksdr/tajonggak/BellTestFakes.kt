package com.mksdr.tajonggak

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class InMemoryBellDao : BellDao {
    data class Snapshot(val rows: Map<Long, BellEntity>, val nextId: Long)

    private var nextId = 1L
    private val rows = LinkedHashMap<Long, BellEntity>()
    private val stream = MutableStateFlow<List<BellEntity>>(emptyList())

    private fun publish() {
        stream.value = rows.values.sortedWith(compareBy({ it.hour }, { it.minute }, { it.id }))
    }

    fun snapshot(): Snapshot = synchronized(rows) { Snapshot(LinkedHashMap(rows), nextId) }

    fun restore(snapshot: Snapshot) = synchronized(rows) {
        rows.clear()
        rows.putAll(snapshot.rows)
        nextId = snapshot.nextId
        publish()
    }

    fun seed(entity: BellEntity): Long = synchronized(rows) {
        val id = if (entity.id == 0L) nextId++ else entity.id
        if (id >= nextId) nextId = id + 1
        rows[id] = entity.copy(id = id)
        publish()
        id
    }

    override fun observeAll(): Flow<List<BellEntity>> = stream

    override suspend fun find(id: Long): BellEntity? = synchronized(rows) { rows[id] }

    override suspend fun enabled(): List<BellEntity> =
        synchronized(rows) { rows.values.filter { it.isEnabled } }

    override suspend fun activeOrFailedWith(reason: ScheduleFailureReason): List<BellEntity> =
        synchronized(rows) { rows.values.filter { it.isEnabled || it.failureReason == reason } }

    override suspend fun findByAudioAssetId(audioAssetId: Long): List<BellEntity> =
        synchronized(rows) {
            rows.values
                .filter { it.audioAssetId == audioAssetId }
                .sortedWith(compareBy({ it.hour }, { it.minute }, { it.id }))
        }

    override suspend fun countByAudioAssetId(audioAssetId: Long): Int =
        synchronized(rows) { rows.values.count { it.audioAssetId == audioAssetId } }

    override suspend fun clearAudioAssetReference(audioAssetId: Long): Int = synchronized(rows) {
        var cleared = 0
        for ((id, bell) in rows.entries.toList()) {
            if (bell.audioAssetId == audioAssetId) {
                rows[id] = bell.copy(audioAssetId = null)
                cleared += 1
            }
        }
        if (cleared > 0) publish()
        cleared
    }

    override suspend fun insert(bell: BellEntity): Long = synchronized(rows) {
        val id = if (bell.id == 0L) nextId++ else bell.id
        if (id >= nextId) nextId = id + 1
        rows[id] = bell.copy(id = id)
        publish()
        id
    }

    override suspend fun update(bell: BellEntity) = synchronized(rows) {
        rows[bell.id] = bell
        publish()
    }

    override suspend fun delete(id: Long) = synchronized(rows) {
        rows.remove(id)
        publish()
    }
}

internal class FakeBellAlarmScheduler : AlarmScheduler {
    val active: MutableMap<Pair<Long, Long>, Long> = ConcurrentHashMap()
    @Volatile var accept = true
    @Volatile var permission = true
    @Volatile var forcedResult: ScheduleResult? = null
    @Volatile var onSchedule: ((Long, Long) -> Unit)? = null

    override fun canSchedule() = permission

    override fun schedule(id: Long, revision: Long, triggerAtMillis: Long): ScheduleResult {
        forcedResult?.let { return it }
        if (!permission) return ScheduleResult.PERMISSION_DENIED
        if (!accept) return ScheduleResult.FAILED
        active[id to revision] = triggerAtMillis
        onSchedule?.invoke(id, revision)
        return ScheduleResult.SCHEDULED
    }

    override fun cancel(id: Long, revision: Long) {
        active.remove(id to revision)
    }
}

internal class FakeAudioMetadataProbe : AudioMetadataProbe {
    @Volatile var result: AudioProbeResult = AudioProbeResult.Valid(5_000L, "audio/mpeg")
    @Volatile var onProbe: (suspend (File) -> Unit)? = null

    override suspend fun probe(file: File): AudioProbeResult {
        onProbe?.invoke(file)
        return result
    }
}

internal class InMemoryAudioAssetDao : AudioAssetDao {
    private var nextId = 1L
    private val rows = LinkedHashMap<Long, AudioAssetEntity>()
    private val stream = MutableStateFlow<List<AudioAssetEntity>>(emptyList())

    @Volatile var failOnInsert: (() -> Throwable)? = null
    @Volatile var failOnDelete: (() -> Throwable)? = null
    @Volatile var onInsertBeforeStore: (suspend (AudioAssetEntity) -> Unit)? = null
    @Volatile var onInsertAfterStore: (suspend (AudioAssetEntity) -> Unit)? = null

    private fun publish() {
        stream.value = rows.values.sortedWith(
            compareByDescending<AudioAssetEntity> { it.createdAt }.thenByDescending { it.id }
        )
    }

    fun snapshot(): Map<Long, AudioAssetEntity> = synchronized(rows) { LinkedHashMap(rows) }

    fun restore(snapshot: Map<Long, AudioAssetEntity>) = synchronized(rows) {
        rows.clear()
        rows.putAll(snapshot)
        publish()
    }

    override fun observeAll(): Flow<List<AudioAssetEntity>> = stream

    override suspend fun getAll(): List<AudioAssetEntity> = synchronized(rows) {
        rows.values.sortedWith(
            compareByDescending<AudioAssetEntity> { it.createdAt }.thenByDescending { it.id }
        )
    }

    override suspend fun find(id: Long): AudioAssetEntity? = synchronized(rows) { rows[id] }

    override suspend fun findByStorageKey(storageKey: String): AudioAssetEntity? = synchronized(rows) {
        rows.values.firstOrNull { it.storageKey == storageKey }
    }

    override suspend fun allStorageKeys(): List<String> = synchronized(rows) {
        rows.values.map { it.storageKey }
    }

    override suspend fun insert(asset: AudioAssetEntity): Long {
        onInsertBeforeStore?.invoke(asset)
        failOnInsert?.let { throw it() }
        val stored = synchronized(rows) {
            require(rows.values.none { it.storageKey == asset.storageKey }) {
                "Duplicate storageKey: ${asset.storageKey}"
            }
            val id = if (asset.id == 0L) nextId++ else asset.id
            if (id >= nextId) nextId = id + 1
            val entity = asset.copy(id = id)
            rows[id] = entity
            publish()
            entity
        }
        onInsertAfterStore?.invoke(stored)
        return stored.id
    }

    override suspend fun update(asset: AudioAssetEntity): Int = synchronized(rows) {
        if (!rows.containsKey(asset.id)) return@synchronized 0
        rows[asset.id] = asset
        publish()
        1
    }

    override suspend fun deleteById(id: Long): Int {
        failOnDelete?.let { throw it() }
        return synchronized(rows) {
            val removed = rows.remove(id) != null
            if (removed) publish()
            if (removed) 1 else 0
        }
    }
}

internal class FakeTransactionRunner(
    private val audioAssetDao: InMemoryAudioAssetDao,
    private val bellDao: InMemoryBellDao
) : DatabaseTransactionRunner {
    override suspend fun <T> runInTransaction(block: suspend () -> T): T {
        val audioSnapshot = audioAssetDao.snapshot()
        val bellsSnapshot = bellDao.snapshot()
        return try {
            block()
        } catch (error: Throwable) {
            audioAssetDao.restore(audioSnapshot)
            bellDao.restore(bellsSnapshot)
            throw error
        }
    }
}

internal class FakeBellMediaPlayer(
    private val onConfigure: (String) -> Unit = {},
    private val onPrepareAsync: (FakeBellMediaPlayer) -> Unit = { it.triggerPrepared() },
    private val onStart: () -> Unit = {},
    private val onStop: () -> Unit = {},
    private val onRelease: () -> Unit = {},
    private val onSeek: (FakeBellMediaPlayer, Long) -> Unit = { player, _ -> player.triggerSeekComplete() }
) : BellMediaPlayer<String> {
    var configuredSource: String? = null
        private set
    var configuredLooping: Boolean = false
        private set
    var gain: Pair<Float, Float>? = null
        private set
    var seekPositionMillis: Long? = null
        private set
    val startCount = AtomicInteger(0)
    val stopCount = AtomicInteger(0)
    val releaseCount = AtomicInteger(0)
    val prepareAsyncCount = AtomicInteger(0)

    private var onPreparedListener: (() -> Unit)? = null
    private var onSeekCompleteListener: (() -> Unit)? = null
    private var onErrorListener: ((Int, Int) -> Boolean)? = null
    private var onCompletionListener: (() -> Unit)? = null

    override fun configure(source: String, looping: Boolean) {
        configuredSource = source
        configuredLooping = looping
        onConfigure(source)
    }

    override fun configureCustom(file: File, looping: Boolean) = configure(file.path, looping)

    override fun setVolume(leftGain: Float, rightGain: Float) {
        gain = leftGain to rightGain
    }

    override fun setOnPreparedListener(listener: () -> Unit) {
        onPreparedListener = listener
    }

    override fun setOnSeekCompleteListener(listener: () -> Unit) {
        onSeekCompleteListener = listener
    }

    override fun setOnErrorListener(listener: (what: Int, extra: Int) -> Boolean) {
        onErrorListener = listener
    }

    override fun setOnCompletionListener(listener: () -> Unit) {
        onCompletionListener = listener
    }

    override fun prepareAsync() {
        prepareAsyncCount.incrementAndGet()
        onPrepareAsync(this)
    }

    override fun seekTo(positionMillis: Long) {
        seekPositionMillis = positionMillis
        onSeek(this, positionMillis)
    }

    override fun start() {
        startCount.incrementAndGet()
        onStart()
    }

    override fun stop() {
        stopCount.incrementAndGet()
        onStop()
    }

    override fun release() {
        releaseCount.incrementAndGet()
        onRelease()
    }

    fun triggerPrepared() {
        onPreparedListener?.invoke()
    }

    fun triggerSeekComplete() {
        onSeekCompleteListener?.invoke()
    }

    fun triggerError(what: Int = 1, extra: Int = -1) {
        onErrorListener?.invoke(what, extra)
    }

    fun triggerCompletion() {
        onCompletionListener?.invoke()
    }
}
