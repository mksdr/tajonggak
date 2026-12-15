package com.mksdr.tajonggak

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class InMemoryBellDao : BellDao {
    private var nextId = 1L
    private val rows = LinkedHashMap<Long, BellEntity>()
    private val stream = MutableStateFlow<List<BellEntity>>(emptyList())

    private fun publish() {
        stream.value = rows.values.sortedWith(compareBy({ it.hour }, { it.minute }, { it.id }))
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
