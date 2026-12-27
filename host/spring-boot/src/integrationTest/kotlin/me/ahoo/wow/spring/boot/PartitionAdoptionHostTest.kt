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
import com.mongodb.client.MongoClients
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.UUID

/**
 * A host that names no `wow.log.partitions` serves an existing log by the count it was created with (#10713), and
 * creates a new one with the default; one that names another count is refused.
 */
abstract class PartitionAdoptionHostCases {
    private val run = UUID.randomUUID().toString().replace("-", "").take(RUN)

    protected abstract val type: String

    protected abstract val sources: List<Class<*>>

    /** The properties of the one store of the hosts of [database]. */
    protected abstract fun store(database: String): Map<String, Any>

    private fun start(test: String, vararg properties: Pair<String, Any>): Host = startHost(
        *store("adoption_${test}_$run").toList().toTypedArray(),
        *properties,
        sources = sources,
    )

    private fun Host.open(owner: String): String {
        val opened = post("/bank/account/open-account", """{"owner":"$owner"}""")
        opened.status.assert().isEqualTo(200)
        return opened.body!!["ref"]["id"].asString()
    }

    private fun Host.deposit(id: String, amount: Long) =
        post("/bank/account/$id/deposit", """{"amount":$amount}""").status.assert().isEqualTo(200)

    private fun Host.balanceOf(id: String): Long {
        val state = get("/bank/account/$id/state")
        state.status.assert().isEqualTo(200)
        return state.body!!["state"]["balance"].asLong()
    }

    /** The host's logs, and the command topic its node made in its JVM, are of [count] partitions. */
    private fun Host.assertPartitions(count: Int) {
        context.getBean(HostBackends::class.java).type.assert().isEqualTo(type)
        node.context(BANK).log.partitions.assert().isEqualTo(count)
        runBlocking { context.getBean(InMemoryTopics::class.java).partitions("wow.$BANK.commands") }
            .assert().hasSize(count)
    }

    @Test
    fun `a host without a count serves an existing log by its own, and one with another count is refused`() {
        val id = start("existing", COUNT).use { host ->
            host.assertPartitions(16)
            host.open("kim").also { host.deposit(it, 3) }
        }
        start("existing").use { host ->
            host.assertPartitions(16)
            host.balanceOf(id).assert().isEqualTo(3)
            host.deposit(id, 4)
            host.balanceOf(id).assert().isEqualTo(7)
            host.balanceOf(host.open("lee")).assert().isZero()
        }
        listOf(64, 32).forEach { other ->
            val failure = assertThrows<Exception>("A log of 16 partitions was opened with $other.") {
                start("existing", "wow.log.partitions" to other).close()
            }
            generateSequence<Throwable>(failure) { it.cause }.map { it.message.orEmpty() }.joinToString().assert()
                .contains("The log of $BANK has 16 partitions, not $other: changing it is a repartition.")
        }
        // The refused starts changed nothing.
        start("existing").use { it.balanceOf(id).assert().isEqualTo(7) }
    }

    @Test
    fun `a host without a count creates a new log with the default, and keeps it`() {
        val id = start("new").use { host ->
            host.assertPartitions(64)
            host.open("kim").also { host.deposit(it, 3) }
        }
        start("new").use { host ->
            host.assertPartitions(64)
            host.balanceOf(id).assert().isEqualTo(3)
        }
    }

    private companion object {
        const val RUN = 8
        val COUNT: Pair<String, Any> = "wow.log.partitions" to 16
    }
}

class PostgresPartitionAdoptionHostTest : PartitionAdoptionHostCases() {
    override val type: String = "postgres"

    override val sources: List<Class<*>> = listOf(HostTestApp::class.java)

    private val created = HashSet<String>()

    override fun store(database: String): Map<String, Any> {
        val postgres = WowContainers.postgres
        if (created.add(database)) {
            postgres.createConnection("").use { connection ->
                connection.createStatement().use { it.execute("CREATE DATABASE $database") }
            }
        }
        return mapOf(
            "spring.datasource.url" to postgres.jdbcUrl.replace("/${postgres.databaseName}", "/$database"),
            "spring.datasource.username" to postgres.username,
            "spring.datasource.password" to postgres.password,
            "spring.datasource.hikari.maximum-pool-size" to 4,
        )
    }
}

class MongoPartitionAdoptionHostTest : PartitionAdoptionHostCases() {
    /** The application's client, on the MongoDB the test JVM shares. */
    @Configuration(proxyBeanMethods = false)
    class SharedMongoClient {
        @Bean(destroyMethod = "close")
        fun mongoClient(): MongoClient = MongoClients.create(WowContainers.mongoUrl)
    }

    override val type: String = "mongo"

    override val sources: List<Class<*>> = listOf(HostTestApp::class.java, SharedMongoClient::class.java)

    override fun store(database: String): Map<String, Any> = mapOf("wow.mongo.database" to database)
}
