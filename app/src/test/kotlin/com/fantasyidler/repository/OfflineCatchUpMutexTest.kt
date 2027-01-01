package com.fantasyidler.repository

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fantasyidler.data.db.AppDatabase
import com.fantasyidler.data.model.QueuedAction
import com.fantasyidler.data.model.SessionFrame
import com.fantasyidler.data.model.SkillSession
import com.fantasyidler.data.model.Skills
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Offline queue fast-forward must hold playerMutex
 * around its internal mutex, matching startNextQueued()'s lock hierarchy
 * (playerMutex -> QueuedSessionStarter.mutex), and must not re-enter playerMutex.
 */
@RunWith(AndroidJUnit4::class)
@Config(manifest = Config.NONE, sdk = [34])
class OfflineCatchUpMutexTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var playerRepo: PlayerRepository
    private lateinit var sessionRepo: SessionRepository
    private lateinit var starter: QueuedSessionStarter

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val json = Json { ignoreUnknownKeys = true }
        val gameData = GameDataRepository(context, json)
        val dailyQuestRepo = DailyQuestRepository(gameData)
        val weeklyQuestRepo = WeeklyQuestRepository(gameData)
        val boostRepo = BoostRepository(gameData)
        playerRepo = PlayerRepository(
            BatchPlayerDao(db.playerDao()),
            db.questProgressDao(),
            db.farmingPatchDao(),
            json,
            dailyQuestRepo,
            weeklyQuestRepo,
            BuffNotificationScheduler(context),
            gameData,
            boostRepo,
            db,
        )
        sessionRepo = SessionRepository(db.skillSessionDao(), context, json, gameData, db.playerDao(), playerRepo, StoryRepository(playerRepo))
        val questRepo = QuestRepository(db.questProgressDao(), gameData)
        val townRepo = TownRepository(gameData, playerRepo, questRepo, boostRepo)
        val mercRepo = MercenaryRepository(playerRepo, gameData)
        starter = QueuedSessionStarter(
            boostRepo, context, playerRepo, sessionRepo, townRepo, gameData, mercRepo, BlueprintRepository(playerRepo, sessionRepo, gameData, boostRepo, townRepo, json), json,
        )
        runBlocking { playerRepo.getOrCreatePlayer() }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `insertNextQueuedAsOffline serializes on playerMutex without re-entering it`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val holder = launch { playerRepo.withLock { gate.await() } }
        var waited = 0
        while (!playerRepo.playerMutex.isLocked && waited < 2_000) { delay(5); waited += 5 }
        assertTrue("holder never acquired playerMutex", playerRepo.playerMutex.isLocked)

        val ranWhileLocked = withTimeoutOrNull(300) { starter.insertNextQueuedAsOffline(1_000L); true }
        assertNull("offline catch-up ran while playerMutex was held elsewhere", ranWhileLocked)

        gate.complete(Unit)
        val finishedAfterRelease = withTimeoutOrNull(3_000) { starter.insertNextQueuedAsOffline(1_000L); true }
        assertNotNull("offline catch-up did not finish after lock release (re-entry deadlock)", finishedAfterRelease)

        holder.cancel()
    }

    @Test
    fun `startNextQueued starts a queued action without re-entering playerMutex`() = runBlocking {
        // Regression for the 1.14.5 deadlock: startNextQueued holds playerMutex while
        // startSession stamps heirloom mirror targets, which must use the unlocked variant.
        playerRepo.enqueueAction(
            QueuedAction(
                skillName        = Skills.MINING,
                activityKey      = "copper_ore",
                skillDisplayName = "Mining",
            )
        )
        val started = withTimeoutOrNull(10_000) { starter.startNextQueued() }
        assertNotNull("startNextQueued deadlocked (playerMutex re-entry via heirloom stamp)", started)
        assertTrue("queued action failed to start", started == true)
    }

    private fun completed(i: Int) = SkillSession(
        sessionId = "session-$i", skillName = "boss", startedAt = i.toLong(),
        endsAt = i + 1L, completed = true,
    )

    @Test
    fun `collection checkpoints 1000 plus rows in order and rolls back interrupted page`() = runBlocking {
        db.withTransaction {
            for (i in 1..1037) sessionRepo.insertSession(completed(i))
        }
        val coins = playerRepo.getOrCreatePlayer().coins
        val progress = mutableListOf<Int>()
        val failed = runCatching {
            collectSessionBatches(playerRepo, sessionRepo, sessionRepo.completedIds(), { progress.add(it) }) { rows ->
                rows.forEach { playerRepo.addCoins(1) }
                if (rows.first().sessionId == "session-101") error("interrupted")
            }
        }
        assertEquals("interrupted", failed.exceptionOrNull()?.message)
        assertEquals(listOf(100), progress)
        assertEquals(coins + 100, db.playerDao().getPlayer()!!.coins)
        assertEquals(937, sessionRepo.completedIds().size)
        val sizes = mutableListOf<Int>()
        collectSessionBatches(playerRepo, sessionRepo, sessionRepo.completedIds(), {}) { rows ->
            sizes.add(rows.size)
            rows.forEach { playerRepo.addCoins(1) }
        }
        assertEquals(List(9) { 100 } + 37, sizes)
        assertEquals(coins + 1037, db.playerDao().getPlayer()!!.coins)
        assertTrue(sessionRepo.completedIds().isEmpty())
    }

    @Test
    fun `catch-up across checkpoint writes ordinary sessions and rejects stale alarm`() = runBlocking {
        val action = QueuedAction(Skills.MINING, "copper_ore", "Mining")
        playerRepo.updateFlags(playerRepo.getFlags().copy(sessionQueue = List(101) { action }))
        val end = System.currentTimeMillis() - 102L * 3600000
        val first = completed(0).copy(startedAt = end - 1, endsAt = end, skillName = Skills.MINING)
        sessionRepo.insertSession(first)
        starter.catchUp(first.sessionId, end)
        val rows = db.skillSessionDao().getAllCompletedSessions()
        assertEquals(102, rows.size)
        assertEquals(first, rows.first())
        assertEquals(end, rows[1].startedAt)
        assertTrue(rows.drop(1).all { it.frames.isNotBlank() && it.frames != "[]" })
        assertTrue(rows.drop(1).zipWithNext().all { (a, b) -> a.endsAt == b.startedAt })
        assertTrue(playerRepo.getQueue().isEmpty())
        playerRepo.enqueueAction(action)
        starter.catchUp(first.sessionId, end)
        assertEquals(1, playerRepo.getQueue().size)
        assertEquals(102, sessionRepo.completedIds().size)
    }

    @Test
    fun `real dungeon and boss keep original frame format and do not replay deaths`() = runBlocking {
        val actions = listOf(
            QueuedAction("combat", "farm", "Farm"),
            QueuedAction("boss", "obsidian_colossus", "Obsidian Colossus", repeatCount = 100),
        )
        playerRepo.updateFlags(playerRepo.getFlags().copy(sessionQueue = actions))
        val end = System.currentTimeMillis() - 10L * 3600000
        val first = completed(0).copy(startedAt = end - 1, endsAt = end, skillName = Skills.MINING)
        sessionRepo.insertSession(first)
        starter.catchUp(first.sessionId, end)
        val rows = db.skillSessionDao().getAllCompletedSessions().drop(1)
        assertEquals(listOf("combat", "boss"), rows.map { it.skillName })
        val frames = rows.map { Json.decodeFromString<List<SessionFrame>>(it.frames) }
        assertTrue(frames.all { it.isNotEmpty() })
        assertTrue(frames.last().last().died)
        assertNull(playerRepo.getFlags().activeBossRepeatSnapshot)
        // The unbatched path can read and remove the very same rows after a switch.
        collectSessionBatches(playerRepo, sessionRepo, rows.map { it.sessionId }, {}, batching = false) {
            assertEquals(rows, it)
            playerRepo.addCoins(1)
        }
        assertEquals(listOf(first), sessionRepo.getAllCompletedSessions())
    }

    @Test
    fun `pending combat reserves food for player only and excludes removed heirlooms`() = runBlocking {
        val dao = db.skillSessionDao()
        val cache = PendingCombat()
        val keys = setOf("unique")
        val row = completed(1).copy(frames = """[{"minute":1,"xp_gain":0,"xp_before":0,"xp_after":0,"level_before":1,"level_after":1,"food_consumed":{"fish":3},"items":{"unique":1}}]""")
        dao.insert(row)
        cache.load(dao, Json, keys)
        assertEquals(mapOf("fish" to 3), cache.food)
        assertEquals(keys, cache.heirlooms)
        val next = row.copy(sessionId = "next", frames = row.frames.replace("unique", "ordinary"))
        dao.insert(next)
        cache.inserted(next, Json, keys)
        assertEquals(6, cache.food["fish"])
        dao.delete(row.sessionId)
        dao.moveCompleted(next.sessionId, 1)
        cache.beginPage()
        cache.load(dao, Json, keys)
        assertTrue(cache.food.isEmpty())
        assertTrue(cache.heirlooms.isEmpty())
    }

    @Test
    fun `1037 safe dungeon repeats catch up and collect in bounded pages`() = runBlocking {
        val action = QueuedAction("combat", "farm", "Farm", repeatCount = 1037)
        playerRepo.enqueueAction(action)
        val end = System.currentTimeMillis() - 1040L * 3600000
        val first = completed(0).copy(startedAt = end - 1, endsAt = end, skillName = Skills.MINING)
        sessionRepo.insertSession(first)
        starter.catchUp(first.sessionId, end)
        val ids = sessionRepo.completedIds().drop(1)
        assertEquals(1037, ids.size)
        val progress = mutableListOf<Int>()
        collectSessionBatches(playerRepo, sessionRepo, ids, { progress.add(it) }) { rows ->
            for (row in rows) {
                assertEquals("farm", row.activityKey)
                val frames = Json.decodeFromString<List<SessionFrame>>(row.frames)
                assertTrue(frames.isNotEmpty())
                playerRepo.recordHiddenSessionStats(row, frames)
                playerRepo.applyMultiSkillResults(emptyMap(), mapOf("copper_ore" to 1), sessionId = row.sessionId)
            }
        }
        assertEquals((100..1000 step 100).toList() + 1037, progress)
        assertEquals(1037, playerRepo.getInventory()["copper_ore"])
        assertEquals(listOf(first), db.skillSessionDao().getAllCompletedSessions())
    }

    @Test
    fun `batch waits outside Room when another player action needs the database`() = runBlocking {
        withTimeout(5000) {
            val coins = playerRepo.getOrCreatePlayer().coins
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val action = launch {
                playerRepo.withLock {
                    held.complete(Unit)
                    release.await()
                    db.withTransaction { playerRepo.addCoinsUnlocked(1) }
                }
            }
            held.await()
            val batch = async { playerRepo.sessionBatch { playerRepo.addCoins(2) } }
            delay(100)
            assertTrue(batch.isActive)
            release.complete(Unit)
            action.join()
            batch.await()
            assertEquals(coins + 3, playerRepo.getOrCreatePlayer().coins)
        }
    }

    @Test
    fun `heirloom on fight 100 stays blocked and even duplicate loot on 101 cannot stack`() = runBlocking {
        val key = "heirloom_pickaxe"
        val combat = PendingCombat()
        val loot = """[{"minute":1,"xp_gain":0,"xp_before":0,"xp_after":0,"level_before":1,"level_after":1,"items":{"heirloom_pickaxe":1}}]"""
        playerRepo.sessionBatch {
            checkNotNull(kotlinx.coroutines.currentCoroutineContext()[SessionBatch]).combat = combat
            for (i in 1..99) sessionRepo.insertSession(completed(i))
            assertTrue(key !in sessionRepo.pendingHeirloomKeys())
            sessionRepo.startSession(
                "boss", "obsidian_colossus", loot, skillDisplayName = "Boss",
                insertAsCompleted = true, playerMutexHeld = true, backdateMs = 1000,
            )
            assertTrue(key in sessionRepo.pendingHeirloomKeys())
        }
        playerRepo.sessionBatch {
            combat.beginPage()
            checkNotNull(kotlinx.coroutines.currentCoroutineContext()[SessionBatch]).combat = combat
            assertTrue(key in sessionRepo.pendingHeirloomKeys())
            // Bypass the simulator's exclusion to exercise the inventory safeguard too.
            sessionRepo.startSession(
                "boss", "obsidian_colossus", loot, skillDisplayName = "Boss",
                insertAsCompleted = true, playerMutexHeld = true,
            )
        }
        assertTrue(key in sessionRepo.pendingHeirloomKeys())
        val checkpoints = mutableListOf<Int>()
        val receipt = mutableMapOf<String, Int>()
        collectSessionBatches(playerRepo, sessionRepo, sessionRepo.completedIds(), { checkpoints.add(it) }) { rows ->
            for (row in rows) {
                val frame = Json.decodeFromString<List<SessionFrame>>(row.frames).singleOrNull() ?: continue
                playerRepo.applyMultiSkillResults(emptyMap(), frame.items, sessionId = row.sessionId, grantedItems = receipt)
            }
            assertEquals(1, playerRepo.getInventory()[key])
        }
        assertEquals(listOf(100, 101), checkpoints)
        assertEquals(mapOf(key to 1), receipt)
        assertEquals(1, playerRepo.getInventory()[key])
        assertTrue(sessionRepo.pendingHeirloomKeys().isEmpty())
    }

    @Test
    fun `refund is committed once when next queued session cannot fit`() = runBlocking {
        val rejected = QueuedAction(Skills.MINING, "iron_ore", "Iron", consumedMaterials = mapOf("copper_ore" to 3))
        val next = QueuedAction(Skills.SMITHING, "test", "Smithing", qty = 1000)
        playerRepo.updateFlags(playerRepo.getFlags().copy(sessionQueue = listOf(rejected, next)))
        repeat(2) {
            assertEquals(0L, playerRepo.sessionBatch { starter.insertNextQueuedAsOffline(3600000L) })
            assertEquals(listOf(next), playerRepo.getQueue())
            assertEquals(3, playerRepo.getInventory()["copper_ore"])
        }
    }

    @Test
    fun `missing boss cannot bill previous fight or stamp a repeat`() = runBlocking {
        val missing = QueuedAction("boss", "missing_boss", "Missing", repeatCount = 100)
        val next = QueuedAction(Skills.MINING, "copper_ore", "Mining")
        playerRepo.updateFlags(playerRepo.getFlags().copy(sessionQueue = listOf(missing, next)))
        val end = System.currentTimeMillis() - 7200000L
        val first = completed(0).copy(startedAt = end - 1, endsAt = end, skillName = Skills.MINING)
        sessionRepo.insertSession(first)
        starter.catchUp(first.sessionId, end)
        assertEquals(end, sessionRepo.getActiveSession()!!.startedAt)
        assertEquals(2, sessionRepo.completedIds().size)
        assertNull(playerRepo.getFlags().activeBossRepeatSnapshot)
        assertTrue(playerRepo.getQueue().isEmpty())
    }
}
