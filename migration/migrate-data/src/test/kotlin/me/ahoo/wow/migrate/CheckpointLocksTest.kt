/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.migrate

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds

/** One run of each role on a checkpoint at a time: the file's locks, the target's leases and their fence. */
class CheckpointLocksTest {
    @TempDir
    lateinit var directory: Path

    private val tail = CheckpointHolder("tail", "migrate-tail-0", 1, "run-a")
    private val import = CheckpointHolder("import", "migrate-import-0", 1, "run-b")

    @Test
    fun `a file checkpoint's role should be held by one run, naming it to the next, and freed when it ends`(): Unit =
        runBlocking {
            val file = directory.resolve("migrate-data.checkpoint.json")
            FileCheckpointLocks(file, tail).holding(setOf(CheckpointRole.IMPORT)) {
                val refused = assertThrows<MigrationException> {
                    runBlocking { FileCheckpointLocks(file, import).holding(setOf(CheckpointRole.IMPORT)) { } }
                }
                refused.message.assert().startsWith(
                    "The checkpoint $file is in use: tail on migrate-tail-0 (pid 1, run run-a), since ",
                ).contains(
                    "holds its import lock ($file.import.lock). One import, import --final, tail or export runs on a checkpoint at a time"
                )
                // Another role shares the checkpoint: a comparison beside the tail.
                FileCheckpointLocks(file, import).holding(setOf(CheckpointRole.COMPARE)) { "compared" }
                    .assert().isEqualTo("compared")
            }
            FileCheckpointLocks(
                file,
                import
            ).holding(setOf(CheckpointRole.IMPORT, CheckpointRole.EXPORT)) { "exported" }
                .assert().isEqualTo("exported")
            Files.readString(directory.resolve("migrate-data.checkpoint.json.export.lock"))
                .assert().startsWith("import on migrate-import-0 (pid 1, run run-b), since ")
        }

    @Test
    fun `file checkpoint locks release all remaining locks and channels without masking primary failure`(): Unit =
        runBlocking {
            val file = directory.resolve("migrate-data.checkpoint.json")
            val released = mutableListOf<String>()
            val releaseBoom = IOException("release failed")
            val primaryBoom = IllegalStateException("block failed")
            val locks = FileCheckpointLocks(file, tail) { lockPath ->
                val label = lockPath.fileName.toString()
                val channel = mockk<FileChannel>(relaxed = true)
                val lock = mockk<FileLock>(relaxed = true)
                every { channel.tryLock() } returns lock
                every { lock.close() } answers {
                    released += "lock:$label"
                    if (label.endsWith(".export.lock")) throw releaseBoom
                }
                every { channel.close() } answers { released += "channel:$label" }
                channel
            }

            val thrown = assertThrows<IllegalStateException> {
                locks.holding(setOf(CheckpointRole.IMPORT, CheckpointRole.EXPORT)) {
                    throw primaryBoom
                }
            }
            thrown.assert().isSameAs(primaryBoom)
            thrown.suppressed.map { it }.assert().containsExactly(releaseBoom)
            released.assert().containsExactly(
                "lock:migrate-data.checkpoint.json.export.lock",
                "channel:migrate-data.checkpoint.json.export.lock",
                "lock:migrate-data.checkpoint.json.import.lock",
                "channel:migrate-data.checkpoint.json.import.lock",
            )
        }

    @Test
    fun `file checkpoint locks propagate cleanup failure when block succeeds and still close remaining locks`(): Unit =
        runBlocking {
            val file = directory.resolve("migrate-data.checkpoint.json")
            val released = mutableListOf<String>()
            val releaseBoom = IOException("release failed")
            val locks = FileCheckpointLocks(file, tail) { lockPath ->
                val label = lockPath.fileName.toString()
                val channel = mockk<FileChannel>(relaxed = true)
                val lock = mockk<FileLock>(relaxed = true)
                every { channel.tryLock() } returns lock
                every { lock.close() } answers {
                    released += "lock:$label"
                    if (label.endsWith(".export.lock")) throw releaseBoom
                }
                every { channel.close() } answers { released += "channel:$label" }
                channel
            }

            val thrown = assertThrows<IOException> {
                locks.holding(setOf(CheckpointRole.IMPORT, CheckpointRole.EXPORT)) { Unit }
            }
            thrown.message.assert().isEqualTo("release failed")
            released.assert().containsExactly(
                "lock:migrate-data.checkpoint.json.export.lock",
                "channel:migrate-data.checkpoint.json.export.lock",
                "lock:migrate-data.checkpoint.json.import.lock",
                "channel:migrate-data.checkpoint.json.import.lock",
            )
        }

    @Test
    fun `file checkpoint lock closes channel if tryLock throws IOException`(): Unit = runBlocking {
        val file = directory.resolve("migrate-data.checkpoint.json")
        val channel = mockk<FileChannel>(relaxed = true)
        val ioBoom = IOException("nfs lock failed")
        every { channel.tryLock() } throws ioBoom
        val locks = FileCheckpointLocks(file, tail) { channel }

        val thrown = assertThrows<IOException> {
            locks.holding(setOf(CheckpointRole.IMPORT)) { }
        }
        thrown.message.assert().isEqualTo("nfs lock failed")
        verify(exactly = 1) { channel.close() }
    }

    @Test
    fun `file checkpoint lock releases lock and closes channel if writing holder metadata fails`(): Unit = runBlocking {
        val file = directory.resolve("migrate-data.checkpoint.json")
        val events = mutableListOf<String>()
        val channel = mockk<FileChannel>(relaxed = true)
        val lock = mockk<FileLock>(relaxed = true)
        val diskFull = IOException("no space left on device")
        every { channel.tryLock() } returns lock
        every { channel.write(any<ByteBuffer>(), any<Long>()) } throws diskFull
        every { lock.close() } answers { events += "lock" }
        every { channel.close() } answers { events += "channel" }
        val locks = FileCheckpointLocks(file, tail) { channel }

        val thrown = assertThrows<IOException> {
            locks.holding(setOf(CheckpointRole.IMPORT)) { }
        }
        thrown.message.assert().isEqualTo("no space left on device")
        events.assert().containsExactly("lock", "channel")
    }

    @Test
    fun `a run should fail, naming the holder, while the holder renews its lease`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        val holding = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        launch {
            leases(store, tail).holding(setOf(CheckpointRole.IMPORT)) {
                holding.complete(Unit)
                done.await()
            }
        }
        holding.await()
        val refused = assertThrows<MigrationException> {
            leases(store, import).holding(setOf(CheckpointRole.IMPORT)) { }
        }
        done.complete(Unit)
        refused.message.assert().startsWith(
            "The checkpoint target:order-service is in use: tail on migrate-tail-0 (pid 1, run run-a) holds its " +
                "import lease, renewed while it runs (now until ",
        ).endsWith(
            "One import, import --final, tail or export runs on a checkpoint at a time: stop that run, or wait for it to end."
        )
        // It saw the renewal within one round, not a whole TTL.
        (testScheduler.currentTime < TargetCheckpointLeases.TTL.inWholeMilliseconds).assert().isTrue()
    }

    @Test
    fun `a run that cannot take every role should give back the ones it took`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        val holding = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        launch {
            leases(store, tail).holding(setOf(CheckpointRole.EXPORT)) {
                holding.complete(Unit)
                done.await()
            }
        }
        holding.await()
        assertThrows<MigrationException> {
            leases(store, import).holding(setOf(CheckpointRole.IMPORT, CheckpointRole.EXPORT)) { }
        }.message.assert().contains("holds its export lease")
        store.owners(TargetCheckpointLeases.groupOf("order-service")).map { it.partition }
            .assert().containsExactly(CheckpointRole.EXPORT.partition)
        done.complete(Unit)
    }

    @Test
    fun `a crashed holder's lease should be taken over once it expires, at the next epoch`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        // A run that stopped without releasing: nothing renews its lease.
        store.acquire(TargetCheckpointLeases.groupOf("order-service"), 0, tail.toString(), TargetCheckpointLeases.TTL)
        val reported = mutableListOf<String>()
        val epochs = leases(store, import, reported::add).holding(setOf(CheckpointRole.IMPORT)) { it.epochs }
        epochs.assert().isEqualTo(mapOf(CheckpointRole.IMPORT to 2L))
        (testScheduler.currentTime >= TargetCheckpointLeases.TTL.inWholeMilliseconds).assert().isTrue()
        reported.single().assert().startsWith(
            "Waiting for the import lease of the checkpoint target:order-service, which tail on migrate-tail-0 " +
                "(pid 1, run run-a) holds until ",
        )
        // Released when the run ended.
        store.owners(TargetCheckpointLeases.groupOf("order-service")).assert().isEmpty()
    }

    @Test
    fun `a role taken first should be renewed while the run waits for a later one a crashed run held`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        val group = TargetCheckpointLeases.groupOf("order-service")
        // A snapshot run that crashed just now: its lease lasts one TTL more, renewed by nothing.
        store.acquire(group, CheckpointRole.SNAPSHOT.partition, tail.toString(), TargetCheckpointLeases.TTL)
        var enteredAt = -1L
        leases(store, import).holding(setOf(CheckpointRole.IMPORT, CheckpointRole.SNAPSHOT)) { lock ->
            enteredAt = testScheduler.currentTime
            lock.ensureHeld()
            lock.epochs.keys.assert().containsExactly(CheckpointRole.IMPORT, CheckpointRole.SNAPSHOT)
            // Both are renewed on: a lease past the first TTL from the start still holds.
            delay(TargetCheckpointLeases.TTL)
            lock.ensureHeld()
            store.owners(group).map { it.owner }.toSet().assert().containsExactly(import.toString())
        }
        (enteredAt >= TargetCheckpointLeases.TTL.inWholeMilliseconds).assert().isTrue()
        store.owners(group).assert().isEmpty()
    }

    @Test
    fun `a role lost while the run waits for a later one should stop the run before its block`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        val group = TargetCheckpointLeases.groupOf("order-service")
        store.acquire(group, CheckpointRole.SNAPSHOT.partition, tail.toString(), TargetCheckpointLeases.TTL)
        // The store forgets the import lease once it was taken: its renewal finds it gone.
        val forgetful = object : LeaseStore by store {
            override suspend fun renew(
                group: LeaseGroup,
                partitions: Collection<Int>,
                owner: String,
                ttl: kotlin.time.Duration,
            ) = emptyList<me.ahoo.wow.spi.subscription.Lease>()
        }
        var entered = false
        assertThrows<MigrationException> {
            leases(forgetful, import).holding(setOf(CheckpointRole.IMPORT, CheckpointRole.SNAPSHOT)) { entered = true }
        }.message.assert().startsWith("This run lost its import lease of the checkpoint target:order-service")
        entered.assert().isFalse()
        store.owners(group).assert().isEmpty()
    }

    @Test
    fun `a run should wait at most one lease for a holder that renews nothing, then fail naming it`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        // A holder of a longer lease than this run's, which it does not renew while this run waits.
        store.acquire(TargetCheckpointLeases.groupOf("order-service"), 0, tail.toString(), 300.seconds)
        assertThrows<MigrationException> { leases(store, import).holding(setOf(CheckpointRole.IMPORT)) { } }
            .message.assert().startsWith("The checkpoint target:order-service is in use: tail on migrate-tail-0")
        testScheduler.currentTime.assert()
            .isGreaterThanOrEqualTo((TargetCheckpointLeases.TTL + TargetCheckpointLeases.RENEWAL).inWholeMilliseconds)
    }

    @Test
    fun `a lease store that stops answering should end the run's lease at its expiry, and its release be reported`() =
        runTest {
            val store = InMemoryLeaseStore(virtualClock())
            val down = object : LeaseStore by store {
                override suspend fun renew(
                    group: LeaseGroup,
                    partitions: Collection<Int>,
                    owner: String,
                    ttl: kotlin.time.Duration,
                ): List<me.ahoo.wow.spi.subscription.Lease> = throw IllegalStateException("connection refused")

                override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean =
                    throw IllegalStateException("connection refused")
            }
            val reported = mutableListOf<String>()
            val lost = assertThrows<MigrationException> {
                leases(down, tail, reported::add).holding(setOf(CheckpointRole.IMPORT)) { lock ->
                    delay(TargetCheckpointLeases.RENEWAL + 1.seconds)
                    // Not renewed, but not expired yet: the run goes on.
                    lock.ensureHeld()
                    delay(TargetCheckpointLeases.TTL)
                    lock.ensureHeld()
                }
            }
            lost.message.assert().startsWith("This run lost its import lease of the checkpoint target:order-service")
            reported.assert().contains(
                "The lease store did not renew the leases of the checkpoint target:order-service: connection refused",
                "The lease store did not release the import lease of the checkpoint target:order-service: " +
                    "connection refused",
            )
        }

    @Test
    fun `a run whose renewal finds its lease gone should fail before it writes`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        val forgetful = object : LeaseStore by store {
            override suspend fun renew(
                group: LeaseGroup,
                partitions: Collection<Int>,
                owner: String,
                ttl: kotlin.time.Duration
            ) =
                emptyList<me.ahoo.wow.spi.subscription.Lease>()
        }
        val lost = assertThrows<MigrationException> {
            leases(forgetful, tail).holding(setOf(CheckpointRole.IMPORT)) { lock ->
                delay(TargetCheckpointLeases.RENEWAL + 1.seconds)
                TargetCheckpointRepository(
                    InMemoryCheckpointTable(),
                    "order-service",
                    lock
                ).save(ImportCheckpoints.EMPTY)
            }
        }
        lost.message.assert().isEqualTo(
            "This run lost its import lease of the checkpoint target:order-service: it was not renewed in time, and " +
                "another run may hold it now. It stops without writing.",
        )
    }

    @Test
    fun `a run that paused past its lease should fail at its first write once another run wrote at a later epoch`(): Unit = runBlocking {
        val table = InMemoryCheckpointTable()
        val paused = TargetCheckpointRepository(table, "order-service", held(CheckpointRole.IMPORT to 1))
        val compare = TargetCheckpointRepository(table, "order-service", held(CheckpointRole.COMPARE to 1))
        paused.update { it.with(CART, AggregateCheckpoint(startedAt = 1)) }
        // It pauses; another run takes the import lease over, at epoch 2, and writes.
        TargetCheckpointRepository(table, "order-service", held(CheckpointRole.IMPORT to 2))
            .update { it.with(CART, AggregateCheckpoint(startedAt = 2)) }
        // A run of another role writes as before, keeping the import's fence.
        compare.update { it.with(CART, CompareCheckpoint(since = ComparisonStart(emptyMap(), 0, "f"), compared = 1)) }
        table.load("order-service")!!.fences.assert().isEqualTo(mapOf("import" to 2L, "compare" to 1L))

        val fenced = assertThrows<MigrationException> {
            paused.update { it.with(CART, AggregateCheckpoint(startedAt = 1, completed = true)) }
        }
        fenced.message.assert().isEqualTo(
            "This run lost its import lease of the checkpoint target:order-service to another run, which has written " +
                "the checkpoint since (lease epoch 2, this run's 1). It stops without writing.",
        )
        val stored = table.load("order-service")!!
        stored.checkpoints.of(CART)!!.startedAt.assert().isEqualTo(2)
        stored.checkpoints.comparisonOf(CART)!!.compared.assert().isEqualTo(1)
        stored.version.assert().isEqualTo(3)

        val keys = assertThrows<MigrationException> {
            runBlocking {
                TargetImportedKeys(
                    table,
                    "order-service",
                    held(CheckpointRole.IMPORT to 1)
                ).add(listOf(KEY))
            }
        }
        keys.message.assert().contains("(lease epoch 2, this run's 1)")
        runBlocking {
            val current = TargetImportedKeys(table, "order-service", held(CheckpointRole.IMPORT to 2))
            current.add(listOf(KEY))
            assertThrows<MigrationException> {
                runBlocking {
                    TargetImportedKeys(
                        table,
                        "order-service",
                        held(CheckpointRole.IMPORT to 1)
                    ).retain("order_no") { false }
                }
            }
            val kept = mutableListOf<ImportedKey>()
            current.forEach("order_no") { kept += it }
            kept.assert().containsExactly(KEY)
        }
    }

    @Test
    fun `an update should be retried over a write that came between, losing neither`(): Unit = runBlocking {
        val table = InMemoryCheckpointTable()
        val tailing = TargetCheckpointRepository(table, "order-service", held(CheckpointRole.IMPORT to 1))
        val comparing = TargetCheckpointRepository(table, "order-service", held(CheckpointRole.COMPARE to 1))
        var between = true
        table.beforeLoad = {
            if (between) {
                between = false
                // The table calls back on the thread the update blocks on.
                val compared = CompareCheckpoint(since = ComparisonStart(emptyMap(), 0, "f"), compared = 7)
                runBlocking { comparing.update { it.with(CART, compared) } }
            }
        }
        tailing.update { it.with(CART, AggregateCheckpoint(startedAt = 1, tailedTo = 9)) }
        val stored = tailing.load()
        stored.of(CART)!!.tailedTo.assert().isEqualTo(9)
        stored.comparisonOf(CART)!!.compared.assert().isEqualTo(7)
    }

    @Test
    fun `the imported keys kept in the target should read in pages, in the order recorded, and forget what is not kept`() =
        runTest {
            val keys = TargetImportedKeys(
                InMemoryCheckpointTable(),
                "order-service",
                held(CheckpointRole.IMPORT to 1),
                2
            )
            val recorded = (1..5).map { KEY.copy(key = "no-$it") }
            keys.add(recorded)
            keys.add(listOf(KEY.copy(name = "user_name", key = "alice")))
            keys.retain("order_no") { it.key != "no-2" && it.key != "no-5" }
            val read = mutableListOf<String>()
            keys.forEach("order_no") { read += it.key }
            read.assert().containsExactly("no-1", "no-3", "no-4")
            val others = mutableListOf<String>()
            keys.forEach("user_name") { others += it.key }
            others.assert().containsExactly("alice")
        }

    @Test
    fun `a lease acquired right as the run is cancelled should still be released`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        val group = TargetCheckpointLeases.groupOf("order-service")
        val acquired = CompletableDeferred<Unit>()
        val cancelling = object : LeaseStore by store {
            override suspend fun acquire(
                group: LeaseGroup,
                partition: Int,
                owner: String,
                ttl: kotlin.time.Duration,
            ): me.ahoo.wow.spi.subscription.Lease? {
                store.acquire(group, partition, owner, ttl)
                acquired.complete(Unit)
                // Simulate cancellation arriving after the store took the lease but before acquire returns.
                throw CancellationException("run cancelled during acquire")
            }
        }
        val job = launch {
            leases(cancelling, tail).holding(setOf(CheckpointRole.IMPORT)) { }
        }
        acquired.await()
        job.join()
        store.owners(group).assert().isEmpty()
    }

    @Test
    fun `a hanging lease release under NonCancellable should time out at releaseTimeout and report it`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        val hanging = object : LeaseStore by store {
            override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean {
                awaitCancellation()
            }
        }
        val reported = mutableListOf<String>()
        leases(hanging, tail, reported::add).holding(setOf(CheckpointRole.IMPORT)) { }
        reported.single().assert().contains(
            "Timed out after ${TargetCheckpointLeases.RELEASE_TIMEOUT} releasing the leases [import]",
            "target:order-service",
        )
    }

    @Test
    fun `a store failure during acquire should not trigger a spurious release`() = runTest {
        val store = InMemoryLeaseStore(virtualClock())
        var released = 0
        val failing = object : LeaseStore by store {
            override suspend fun acquire(
                group: LeaseGroup,
                partition: Int,
                owner: String,
                ttl: kotlin.time.Duration,
            ): me.ahoo.wow.spi.subscription.Lease? = throw IllegalStateException("lease store unavailable")

            override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean {
                released++
                return false
            }
        }
        assertThrows<MigrationException> {
            leases(failing, tail).holding(setOf(CheckpointRole.IMPORT)) { }
        }.also { failure ->
            failure.message.assert().contains("lease store unavailable")
            retryable(failure).assert().isFalse()
        }
        released.assert().isEqualTo(0)
    }

    @Test
    fun `lease and checkpoint table refusals wrap as MigrationException while transient failures stay retryable`() =
        runTest {
            val transient = object : LeaseStore by InMemoryLeaseStore(virtualClock()) {
                override suspend fun acquire(
                    group: LeaseGroup,
                    partition: Int,
                    owner: String,
                    ttl: kotlin.time.Duration,
                ): me.ahoo.wow.spi.subscription.Lease? = throw StorageUnavailableException("lease backend down")
            }
            val leaseFailure = assertThrows<MigrationException> {
                leases(transient, tail).holding(setOf(CheckpointRole.IMPORT)) { }
            }
            leaseFailure.message.assert().contains("lease backend down")
            retryable(leaseFailure).assert().isTrue()

            val ownersFailureStore = object : LeaseStore by InMemoryLeaseStore(virtualClock()) {
                override suspend fun acquire(
                    group: LeaseGroup,
                    partition: Int,
                    owner: String,
                    ttl: kotlin.time.Duration,
                ): me.ahoo.wow.spi.subscription.Lease? = null

                override suspend fun owners(group: LeaseGroup): List<me.ahoo.wow.spi.subscription.Lease> =
                    throw IllegalStateException("wow_lease missing index")
            }
            assertThrows<MigrationException> {
                leases(ownersFailureStore, tail).holding(setOf(CheckpointRole.IMPORT)) { }
            }.also { failure ->
                failure.message.assert().contains("wow_lease missing index")
                retryable(failure).assert().isFalse()
            }

            val refusedTable = object : CheckpointTable {
                override fun load(name: String): StoredCheckpoints? = throw IllegalStateException("table load refused")
                override fun write(
                    name: String,
                    version: Long,
                    checkpoints: ImportCheckpoints,
                    fences: Map<String, Long>,
                ): Boolean = throw IllegalStateException("table write refused")

                override fun addKeys(name: String, keys: List<ImportedKey>, admit: (Map<String, Long>) -> Unit) =
                    throw IllegalStateException("table addKeys refused")

                override fun keys(name: String, prepareKey: String, after: String?, limit: Int): List<RecordedKey> =
                    throw StorageUnavailableException("table keys unavailable")

                override fun removeKeys(name: String, positions: List<String>, admit: (Map<String, Long>) -> Unit) =
                    throw IllegalStateException("table removeKeys refused")

                override fun identity(): String = throw IllegalStateException("table identity refused")

                override fun removeAllKeys(name: String, admit: (Map<String, Long>) -> Unit) =
                    throw IllegalStateException("table removeAllKeys refused")
            }
            val lock = held(CheckpointRole.IMPORT to 1)
            val repo = TargetCheckpointRepository(refusedTable, "order-service", lock)
            assertThrows<MigrationException> { repo.load() }.message.assert().contains("table load refused")
            val writeRefusedTable = object : CheckpointTable by refusedTable {
                override fun load(name: String): StoredCheckpoints? = null
            }
            assertThrows<MigrationException> {
                TargetCheckpointRepository(writeRefusedTable, "order-service", lock).save(ImportCheckpoints.EMPTY)
            }.message.assert().contains("table write refused")

            val keys = TargetImportedKeys(refusedTable, "order-service", lock)
            val addError = assertThrows<MigrationException> { keys.add(listOf(KEY)) }
            addError.message.assert().contains("table addKeys refused")
            assertThrows<MigrationException> { keys.forEach("order_no") {} }.also { failure ->
                failure.message.assert().contains("table keys unavailable")
                retryable(failure).assert().isTrue()
            }
            val removeRefusedTable = object : CheckpointTable by refusedTable {
                override fun keys(name: String, prepareKey: String, after: String?, limit: Int): List<RecordedKey> =
                    listOf(RecordedKey("1", KEY))
            }
            assertThrows<MigrationException> {
                TargetImportedKeys(removeRefusedTable, "order-service", lock).retain("order_no") { false }
            }.message.assert().contains("table removeKeys refused")
        }

    private fun TestScope.virtualClock(): Clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = Instant.ofEpochMilli(testScheduler.currentTime)
    }

    private fun TestScope.leases(
        store: LeaseStore,
        holder: CheckpointHolder,
        report: (String) -> Unit = {},
    ): TargetCheckpointLeases = TargetCheckpointLeases(
        store,
        "order-service",
        holder,
        clock = { testScheduler.currentTime },
        report = report,
        renewing = StandardTestDispatcher(testScheduler),
    )

    private fun held(vararg epochs: Pair<CheckpointRole, Long>): CheckpointLock = object : CheckpointLock {
        override val epochs: Map<CheckpointRole, Long> = mapOf(*epochs)
    }

    private companion object {
        val CART = NineXAggregate("example-service", "cart")
        val KEY = ImportedKey.of(
            "order_no",
            "no-1",
            ReservationScope.of(AggregateType("example", "order"), "(0)", "order.no"),
            AggregateType("example", "order").ref("(0)", "order-1"),
        )
    }
}
