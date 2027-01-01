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

package me.ahoo.wow.spring.boot

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/**
 * End-to-end PostgreSQL log + apart PostgreSQL snapshot store PITR restore drill (L95):
 * 1. Commits `acct1` v1 (balance=0) and backs up the log database (`CREATE DATABASE ... WITH TEMPLATE`).
 * 2. Commits `acct1` v2/v3 (balance=75) and creates `acct2` v1 (balance=0); apart snapshot DB holds `acct1@3`, `acct2@1`.
 * 3. Starts against the v1 log backup + apart snapshot DB: `SnapshotAudit` detects both, `SnapshotRebuildLoop` retracts
 *    and confirms `acct1` back to v1 (balance=0) and parks `acct2` (absent from log) without auto-deleting it; state
 *    reads never serve lost `75`.
 * 4. Operator retry deletes `acct2` via `retract(ref, tag, null)` and resolves its ledger entry.
 * 5. Starting against a completely empty log database with the non-empty apart snapshot DB refuses startup.
 */
class PostgresRestoredLogHostTest {
    private val suffix = UUID.randomUUID().toString().replace("-", "").take(SUFFIX)
    private val liveDb = "pg_pitr_live_$suffix"
    private val backupDb = "pg_pitr_bak_$suffix"
    private val emptyDb = "pg_pitr_empty_$suffix"
    private val snapDb = "pg_pitr_snap_$suffix"

    @Test
    fun `apart postgres snapshot store audits, retracts ahead rows, parks absent rows, and refuses empty log`() {
        createDatabase(liveDb)
        createDatabase(snapDb)
        createDatabase(emptyDb)

        // 1) Commit acct1 v1 (balance=0) and wait for snapshot in snapDb.
        val acct1 = startHost(*properties(liveDb), sources = sources()).use { host ->
            val opened = host.post("/bank/account/open-account", """{"owner":"alice-$suffix"}""")
            opened.status.assert().isEqualTo(OK)
            val id = checkNotNull(opened.body)["ref"]["id"].asString()
            host.eventually { host.queriedBalance(id) == 0L }
            id
        }

        // Take a consistent point-in-time backup of liveDb at v1 while no node runs.
        copyDatabase(from = liveDb, to = backupDb)

        // 2) Commit acct1 v2 (+50), v3 (+25 -> balance=75) and new acct2 v1 on liveDb.
        val acct2 = startHost(*properties(liveDb), sources = sources()).use { host ->
            host.post("/bank/account/$acct1/deposit", """{"amount":50}""").status.assert().isEqualTo(OK)
            host.post("/bank/account/$acct1/deposit", """{"amount":25}""").status.assert().isEqualTo(OK)
            val opened2 = host.post("/bank/account/open-account", """{"owner":"bob-$suffix"}""")
            opened2.status.assert().isEqualTo(OK)
            val id2 = checkNotNull(opened2.body)["ref"]["id"].asString()
            host.eventually { host.queriedBalance(acct1) == 75L && host.queriedBalance(id2) == 0L }
            id2
        }

        // 3) Start against restored v1 backupDb + apart snapDb: audit repairs acct1 to v1 and parks acct2!
        startHost(*properties(backupDb), sources = sources()).use { host ->
            val node = host.context.getBean(ServiceNode::class.java)
            val acct2Ref = ACCOUNT.ref(Caller.DEFAULT_TENANT, acct2)
            // State read immediately verifies against log and returns restored v1 (balance=0), never lost 75.
            host.stateBalance(acct1).assert().isEqualTo(0L)
            host.eventually {
                host.queriedBalance(acct1) == 0L &&
                    runBlocking { node.parked.list(limit = 50).entries.any { it.entry.ref == acct2Ref } }
            }
            host.queriedBalance(acct1).assert().isEqualTo(0L)
            // acct2 was NOT auto-deleted; it is parked for the operator.
            host.queriedBalance(acct2).assert().isEqualTo(0L)

            // 4) Operator retry deletes acct2 via retract(null) and resolves the ledger entry.
            val parkedEntry = runBlocking { node.parked.list(limit = 50).entries.first { it.entry.ref == acct2Ref } }
            val outcome = runBlocking {
                node.parked.retry(parkedEntry.id, acct2Ref, parkedEntry.entry.parkingId)
            }
            outcome.assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            host.eventually { host.queriedBalance(acct2) == null }
            runBlocking { node.parked.list(limit = 50).entries.none { it.entry.ref == acct2Ref } }.assert().isTrue()

            // New commits after recovery advance cleanly from v1 -> v2 (balance=10).
            host.post("/bank/account/$acct1/deposit", """{"amount":10}""").status.assert().isEqualTo(OK)
            host.eventually { host.queriedBalance(acct1) == 10L }
        }

        // 5) Starting against an empty log DB while apart snapDb still holds rows must refuse!
        val expected = "Expected startup refusal when apart PG snapshot store sits over empty log"
        val failure = assertThrows<Exception>(expected) {
            startHost(*properties(emptyDb), sources = sources()).close()
        }
        val refusal = generateSequence<Throwable>(failure) { it.cause }
            .filterIsInstance<IllegalStateException>()
            .first { it.message?.contains("snapshot.generation") == true }
        refusal.message.assert()
            .contains("snaps")
            .contains("bank.account")
            .contains("delete")
            .contains("wow.aggregates.[bank.account].snapshot.generation")
    }

    private fun createDatabase(name: String) {
        WowContainers.postgres.createConnection("").use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
    }

    private fun copyDatabase(from: String, to: String) {
        WowContainers.postgres.createConnection("").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "SELECT pg_terminate_backend(pid) FROM pg_stat_activity " +
                        "WHERE datname = '$from' AND pid <> pg_backend_pid()",
                )
                statement.execute("CREATE DATABASE $to WITH TEMPLATE $from")
            }
        }
    }

    private fun urlOf(database: String): String =
        WowContainers.postgres.jdbcUrl.replace("/${WowContainers.postgres.databaseName}", "/$database")

    private fun Host.stateBalance(id: String): Long? =
        get("/bank/account/$id/state").takeIf { it.status == OK }?.body?.get("state")?.get("balance")?.asLong()

    private fun Host.queriedBalance(id: String): Long? {
        val answer = post(
            "/bank/account/snapshot/query",
            """{"kind":"list","filter":{"op":"eq","field":"aggregateId","value":"$id"}}""",
        )
        if (answer.status != OK) return null
        val row = answer.body?.get("list")?.values()?.firstOrNull() ?: return null
        return row["state"]?.get("balance")?.asLong()
    }

    private fun Host.eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not reached in time." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun properties(logDatabase: String): Array<Pair<String, Any>> = arrayOf(
        "wow.log.partitions" to 2,
        "wow.snapshot.maintenance-interval" to "500ms",
        "wow.stores.main.type" to "postgres",
        "wow.stores.main.data-source" to "main",
        "wow.stores.snaps.type" to "postgres",
        "wow.stores.snaps.data-source" to "archive",
        "wow.log.store" to "main",
        "wow.aggregates.[$BANK.account].snapshot.store" to "snaps",
        "test.postgres.main" to urlOf(logDatabase),
        "test.postgres.archive" to urlOf(snapDb),
    )

    private fun sources(): List<Class<*>> = listOf(
        HostTestApp::class.java,
        MainAndArchiveDataSources::class.java,
    )

    private companion object {
        val ACCOUNT = AggregateType(BANK, "account")
        const val OK = 200
        const val SUFFIX = 8
        const val WAIT_NANOS = 30_000_000_000L
        const val POLL_MILLIS = 200L
    }
}
