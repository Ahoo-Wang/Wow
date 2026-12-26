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
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * A type's log on a named store other than the default one, the store renamed over the same database (#11118): the
 * log group keeps its checkpoints under its context alone, in its own store, so the renamed store's subscriptions read
 * on from the positions saved under the old name; the old name is only what the group was shown as.
 */
abstract class RenamedLogStoreCases {
    private val run = UUID.randomUUID().toString().replace("-", "").take(RUN)

    protected abstract val sources: List<Class<*>>

    /** The properties of the store [name] on the bean [bean] ([MAIN] or [ARCHIVE]), in databases of [test]. */
    protected abstract fun store(test: String, name: String, bean: String): Map<String, Any>

    /** A host whose default log store is on [MAIN], the account's log on the store [named] over [ARCHIVE]. */
    private fun start(named: String): Host = startHost(
        "wow.log.partitions" to PARTITIONS,
        *store("renamed_$run", MAIN, MAIN).toList().toTypedArray(),
        *store("renamed_$run", named, ARCHIVE).toList().toTypedArray(),
        "wow.log.store" to MAIN,
        "$ACCOUNT.log.store" to named,
        sources = sources,
    )

    private fun Host.open(owner: String): String {
        val opened = post("/bank/account/open-account", """{"owner":"$owner"}""")
        opened.status.assert().isEqualTo(200)
        return opened.body!!["ref"]["id"].asString()
    }

    private fun Host.ownerOf(id: String): String? =
        get("/bank/account/$id/state").takeIf { it.status == 200 }?.body?.get("state")?.get("owner")?.asString()

    /** The group the account's log group keeps its checkpoints in, and the group it is shown as. */
    private fun Host.groups(store: String): Pair<CheckpointGroup, CheckpointGroup> {
        val runtime = context.getBean(ServiceNode::class.java).context(BANK).logGroups.single { it.store == store }
            .subscriptions
        return runtime.group to runtime.shown()
    }

    /** The checkpoints [group] holds in the store of the account's log group. */
    private fun Host.saved(group: CheckpointGroup): List<Checkpoint> = runBlocking {
        context.getBean(HostBackends::class.java).contexts.getValue(BANK).groups.single().checkpoints.list(group)
    }

    @Test
    fun `a named log store renamed over the same database reads on from the positions saved under the old name`() {
        val (before, id) = start(BILLING).use { host ->
            val (stored, shown) = host.groups(BILLING)
            stored.group.name.assert().isEqualTo(BANK)
            shown.group.name.assert().isEqualTo("$BANK#$BILLING")
            stored to host.open("kim")
        }
        start(LEDGER).use { host ->
            val (stored, shown) = host.groups(LEDGER)
            stored.assert().isEqualTo(before)
            shown.group.name.assert().isEqualTo("$BANK#$LEDGER")
            // Read before any command: what the first host saved as it stopped, under the same key.
            host.saved(stored).filter { it.position > 0L }.assert().isNotEmpty()
            host.ownerOf(id).assert().isEqualTo("kim")
            host.open("lee").assert().isNotEqualTo(id)
        }
    }

    protected companion object {
        const val MAIN = "main"
        const val ARCHIVE = "archive"
        private const val BANK = "bank"
        private const val BILLING = "billing"
        private const val LEDGER = "ledger"
        private const val ACCOUNT = "wow.aggregates.[bank.account]"
        private const val PARTITIONS = 4
        private const val RUN = 8
    }
}

/** The account's log store renamed over one PostgreSQL database (#11118). */
class PostgresRenamedLogStoreTest : RenamedLogStoreCases() {
    private val created = HashSet<String>()

    override val sources: List<Class<*>> = listOf(HostTestApp::class.java, MainAndArchiveDataSources::class.java)

    override fun store(test: String, name: String, bean: String): Map<String, Any> = mapOf(
        "wow.stores.$name.type" to "postgres",
        "wow.stores.$name.data-source" to bean,
        "test.postgres.$bean" to urlOf(if (bean == ARCHIVE) "archive_$test" else "main_$test"),
    )

    /** The URL of [database], created on its first use. */
    private fun urlOf(database: String): String {
        val postgres = WowContainers.postgres
        if (created.add(database)) {
            postgres.createConnection("").use { connection ->
                connection.createStatement().use { it.execute("CREATE DATABASE $database") }
            }
        }
        return postgres.jdbcUrl.replace("/${postgres.databaseName}", "/$database")
    }
}

/** The account's log store renamed over one MongoDB database (#11118). */
class MongoRenamedLogStoreTest : RenamedLogStoreCases() {
    override val sources: List<Class<*>> = listOf(HostTestApp::class.java, MainAndAgainMongoClients::class.java)

    override fun store(test: String, name: String, bean: String): Map<String, Any> = mapOf(
        "wow.stores.$name.type" to "mongo",
        "wow.stores.$name.client" to MAIN,
        "wow.stores.$name.database" to if (bean == ARCHIVE) "archive_$test" else "main_$test",
    )
}
