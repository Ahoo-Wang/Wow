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

import com.mongodb.client.MongoClient
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * An aggregate type's own snapshot collection on MongoDB whose owner index (`owner_ix`) alone was dropped, the
 * collection and its documents kept (#7251). The index is the store's mark of its collection, which it creates with it
 * before the first claim records the table, so the next maintenance round takes the table as removed under its record
 * (Operate › MongoDB): its queries are refused by name, the type's commands still run from the log, and no aggregate
 * is parked for a snapshot the store then does not write, until the table's generation is raised
 * (`snapshot.generation`), which makes its index again and fills it from the log.
 */
class MongoSnapshotTableRemovedTest {
    private val database = "removed_" + UUID.randomUUID().toString().take(SUFFIX)
    private val sources = listOf(HostTestApp::class.java, MongoClientConfiguration::class.java)

    @Test
    fun `a collection whose owner index was dropped should be refused by name at the next round and park nothing`() {
        val id = startHost(*properties(), sources = sources)
            .use { host ->
                val id = host.open()
                host.eventually { host.query().status == OK && host.listed() == listOf(id) }
                host.collection().dropIndex(OWNER_INDEX)
                host.eventually { host.node.snapshotStatus.removedFrom(ACCOUNT) != null }
                host.refused()
                repeat(DEPOSITS) {
                    host.post("/bank/account/$id/deposit", """{"amount":1}""").status.assert().isEqualTo(OK)
                }
                host.refused()
                host.mongo().getCollection(LEDGER).countDocuments().assert().isZero()
                // The documents stay where they were: the store only serves them no more.
                host.collection().countDocuments().assert().isEqualTo(1L)
                id
            }
        // A node that starts again finds the record: still refused, its kept document at the version before the deposits.
        startHost(*properties(), sources = sources).use { host ->
            host.refused()
            host.keptVersion().assert().isEqualTo(1)
        }
        // The table's generation raised: its index made again and the table filled from the log, its queries answer.
        startHost(*properties(), GENERATION to 2, sources = sources).use { host ->
            // Only the backfill writes the deposits' version: nothing is committed at this start.
            host.eventually { host.keptVersion() == 1 + DEPOSITS }
            host.eventually { host.query().status == OK && host.listed() == listOf(id) }
            host.node.snapshotStatus.removedFrom(ACCOUNT).assert().isNull()
            host.collection().listIndexes().map { it.getString("name") }.toList().assert().contains(OWNER_INDEX)
        }
    }

    private fun Host.mongo() = context.getBean(MongoClient::class.java).getDatabase(database)

    private fun Host.collection() = mongo().getCollection(COLLECTION)

    /** The version of the one snapshot document the collection keeps. */
    private fun Host.keptVersion(): Int = (collection().find().first()!!["version"] as Number).toInt()

    private fun Host.open(): String {
        val opened = post("/bank/account/open-account", """{"owner":"removed"}""")
        opened.status.assert().isEqualTo(OK)
        return checkNotNull(opened.body)["ref"]["id"].asString()
    }

    private fun Host.query(): Answer = post(
        "/bank/account/snapshot/query",
        """{"kind":"list","filter":{"op":"eq","field":"state.owner","value":"removed"}}""",
    )

    private fun Host.listed(): List<String> =
        query().body?.get("list")?.values()?.map { it["aggregateId"].asString() }.orEmpty()

    /** The type's snapshot query is refused, naming the type and the store, and lists nothing. */
    private fun Host.refused() {
        val answer = query()
        answer.status.assert().describedAs(answer.body.toString()).isEqualTo(CONFLICT)
        checkNotNull(answer.body)["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
        checkNotNull(
            answer.body
        )["detail"].asString().assert().contains("[bank.account]").contains("removed from their store")
            .doesNotContain("generation")
    }

    private fun Host.eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not reached in time." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun properties(): Array<Pair<String, Any>> = arrayOf(
        "wow.log.partitions" to 2,
        "wow.snapshot.maintenance-interval" to "1s",
        "wow.stores.mongo.type" to "mongo",
        "wow.stores.mongo.database" to database,
        "test.mongo.url" to WowContainers.mongoUrl,
        "wow.log.store" to "mongo",
    )

    private companion object {
        val ACCOUNT = AggregateType(BANK, "account")
        const val COLLECTION = "wow_snapshot__bank__account"
        const val GENERATION = "wow.aggregates.[$BANK.account].snapshot.generation"
        const val OWNER_INDEX = "owner_ix"
        const val LEDGER = "wow_failure_ledger"
        const val OK = 200
        const val CONFLICT = 409
        const val DEPOSITS = 2
        const val SUFFIX = 8
        const val WAIT_NANOS = 30_000_000_000L
        const val POLL_MILLIS = 250L
    }
}
