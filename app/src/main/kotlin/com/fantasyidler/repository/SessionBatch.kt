package com.fantasyidler.repository

import com.fantasyidler.data.db.dao.PlayerDao
import com.fantasyidler.data.db.dao.SkillSessionDao
import com.fantasyidler.data.model.Player
import com.fantasyidler.data.model.SessionFrame
import com.fantasyidler.data.model.SkillSession
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * Fork-only optimization. Set this to false and rebuild to use the one-at-a-time
 * queue and unbatched collection. Both paths use the same saves and session rows.
 *
 * When replacing with upstream code, revert this change as a unit before merging.
 * Keep upstream queue advancement, Collect, and alarm handling together. Restore
 * the ordinary PlayerDao binding and Mutex when removing the transaction scope.
 * No database migration or save conversion is needed. See OfflineCatchUpMutexTest.
 */
internal const val SESSION_BATCHING_ENABLED = true
internal const val SESSION_BATCH_SIZE = 100

// Only installed inside a sequential Room transaction, after acquiring the player lock.
// Never launch parallel work in this scope. Discard all cached state on rollback.
internal class SessionBatch(val owner: PlayerLock) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SessionBatch>
    var latest: SkillSession? = null
    var timelineNow: Long? = null
    var combat: PendingCombat? = null
    var arena: ArenaCheckpoint? = null
    var player: Player? = null
    var dirty = false
}

// An arena queue has a single slot. Only its final state belongs in Room.
// A null current session means the previous fight has been paid out.
internal class ArenaCheckpoint(val initial: SkillSession?) {
    var current: SkillSession? = initial
}

class PlayerLock {
    @PublishedApi internal val mutex = Mutex()
    val isLocked get() = mutex.isLocked

    @PublishedApi internal suspend fun ownedByBatch() = coroutineContext[SessionBatch]?.owner === this

    // Reward helpers already acquire this lock. Only the transaction holding it
    // may call those helpers without waiting on itself.
    suspend inline fun <T> withLock(action: () -> T): T =
        if (ownedByBatch()) action() else mutex.withLock { action() }
}

// Expose the latest player to every repository in a batch, flushing once at commit.
// Outside a batch all operations go directly to Room.
internal class BatchPlayerDao(private val room: PlayerDao) : PlayerDao by room {
    override suspend fun getPlayer(): Player? {
        val batch = coroutineContext[SessionBatch] ?: return room.getPlayer()
        return batch.player ?: room.getPlayer()?.also { batch.player = it }
    }

    override suspend fun upsert(player: Player) {
        val batch = coroutineContext[SessionBatch] ?: return room.upsert(player)
        batch.player = player
        batch.dirty = true
    }

    override suspend fun updateFlags(flags: String): Int {
        if (coroutineContext[SessionBatch] == null) return room.updateFlags(flags)
        val player = getPlayer() ?: return 0
        upsert(player.copy(flags = flags))
        return 1
    }

    override suspend fun updateFeatureState(featureState: String): Int {
        if (coroutineContext[SessionBatch] == null) return room.updateFeatureState(featureState)
        val player = getPlayer() ?: return 0
        upsert(player.copy(featureState = featureState))
        return 1
    }
}

// Keep the orchestration here so upstream reward rules stay in HomeViewModel.
internal suspend fun collectSessionBatches(
    player: PlayerRepository,
    sessions: SessionRepository,
    ids: List<String>,
    progress: (Int) -> Unit,
    batching: Boolean = SESSION_BATCHING_ENABLED,
    applyRewards: suspend (List<SkillSession>) -> Unit,
) {
    if (!batching) {
        val wanted = ids.toSet()
        val rows = sessions.getAllCompletedSessions().filter { it.sessionId in wanted }
        check(rows.size == ids.size)
        applyRewards(rows)
        for (row in rows) sessions.deleteSession(row.sessionId)
        return
    }
    var processed = 0
    for (page in ids.chunked(SESSION_BATCH_SIZE)) {
        val started = System.nanoTime()
        player.sessionBatch {
            val rows = sessions.completedBatch(page)
            applyRewards(rows)
            sessions.deleteCollected(page)
        }
        processed += page.size
        progress(processed)
        android.util.Log.d("SessionBatch", "Collect ${page.size} in ${(System.nanoTime() - started) / 1_000_000} ms")
        kotlinx.coroutines.yield()
    }
}

// One catch-up pass owns this cache. Only small summaries survive a checkpoint.
// Frames never change while queued. Workers and blueprints may move or delete
// sessions between transactions, so reconcile membership by ID on each page.
internal class PendingCombat {
    private data class Summary(val food: Map<String, Int>, val heirlooms: Set<String>)
    private val known = mutableMapOf<String, Summary>()
    val food = mutableMapOf<String, Int>()
    val heirlooms = mutableSetOf<String>()
    private var ready = false

    fun beginPage() { ready = false }

    suspend fun load(dao: SkillSessionDao, json: Json, keys: Set<String>) {
        if (ready) return
        val ids = dao.allIds().toSet()
        known.keys.retainAll(ids)
        for (page in ids.filterNot(known::containsKey).chunked(SESSION_BATCH_SIZE)) {
            for (row in dao.byIds(page)) known[row.sessionId] = summarize(row, json, keys)
        }
        food.clear()
        heirlooms.clear()
        val completed = dao.completedIds().toSet()
        for ((id, summary) in known) include(summary, id in completed)
        ready = true
    }

    fun inserted(row: SkillSession, json: Json, keys: Set<String>) {
        if (!ready) return
        val summary = summarize(row, json, keys)
        known[row.sessionId] = summary
        include(summary, row.completed && row.workerSlot == 0)
    }

    private fun include(summary: Summary, reserve: Boolean) {
        heirlooms.addAll(summary.heirlooms)
        if (reserve) for ((key, qty) in summary.food) food[key] = (food[key] ?: 0) + qty
    }

    private fun summarize(row: SkillSession, json: Json, keys: Set<String>): Summary {
        val frames = try {
            json.decodeFromString<List<SessionFrame>>(row.frames)
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
        return Summary(
            if (row.skillName in FoodReservation.FOOD_SKILLS) FoodReservation.sumConsumed(frames) else emptyMap(),
            frames.flatMapTo(mutableSetOf()) { frame -> frame.items.keys.filter { it in keys } },
        )
    }
}
