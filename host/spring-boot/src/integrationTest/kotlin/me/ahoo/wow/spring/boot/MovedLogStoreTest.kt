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
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.util.UUID

/**
 * A type's log store changed once the type has commits (#10783): the start is refused, naming the type, both stores
 * and the key, while the node's store still named in `wow.stores` holds them. What only looks like a move starts: the
 * store under another name, and another bean on the same database.
 */
abstract class MovedLogStoreCases {
    private val run = UUID.randomUUID().toString().replace("-", "").take(RUN)

    protected abstract val sources: List<Class<*>>

    /** The properties of the store [name] on the bean [bean] ([MAIN], [ARCHIVE], or [AGAIN]), in databases of [test]. */
    protected abstract fun store(test: String, name: String, bean: String): Map<String, Any>

    /** A host of the test [test]: its [stores], by name with the bean each is on, and [properties]. */
    private fun start(test: String, stores: Map<String, String>, vararg properties: Pair<String, Any>): Host =
        startHost(
            "wow.log.partitions" to PARTITIONS,
            *stores.flatMap { (name, bean) -> store("${test}_$run", name, bean).toList() }.toTypedArray(),
            *properties,
            sources = sources,
        )

    private fun Host.open(owner: String): String {
        val opened = post("/bank/account/open-account", """{"owner":"$owner"}""")
        opened.status.assert().isEqualTo(200)
        return opened.body!!["ref"]["id"].asString()
    }

    private fun Host.ownerOf(id: String): String? =
        get("/bank/account/$id/state").takeIf { it.status == 200 }?.body?.get("state")?.get("owner")?.asString()

    private fun refused(start: () -> Host): WowConfigurationException {
        val failure = assertThrows<Exception>("The node started on a log without the type's commits.") {
            start().close()
        }
        return generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().single()
    }

    @Test
    fun `a type's own log store changed after its first commit is refused, naming the type, both stores and the key`() {
        start("own", ONE, LOG_ON_MAIN).use { it.open("kim") }
        val refusal = refused { start("own", TWO, LOG_ON_MAIN, "$ACCOUNT.log.store" to ARCHIVE) }
        refusal.key.assert().isEqualTo("$ACCOUNT.log.store")
        refusal.value.assert().isEqualTo(ARCHIVE)
        refusal.reason.assert().contains("bank.account", "store $MAIN", "store $ARCHIVE", refusal.key)
        // Placed back, the type goes on in its own history.
        start("own", TWO, LOG_ON_MAIN).use { it.open("lee") }
    }

    @Test
    fun `the default log store changed after a type's first commit is refused, naming the type, both stores and the key`() {
        start("default", ONE, LOG_ON_MAIN).use { it.open("kim") }
        val refusal = refused { start("default", TWO, "wow.log.store" to ARCHIVE) }
        refusal.key.assert().isEqualTo("wow.log.store")
        refusal.value.assert().isEqualTo(ARCHIVE)
        refusal.reason.assert().contains("bank.account", "store $MAIN", "store $ARCHIVE", refusal.key)
    }

    @Test
    fun `a store renamed in the configuration, on the same database, is no move`() {
        val id = start("renamed", ONE, LOG_ON_MAIN).use { it.open("kim") }
        start("renamed", mapOf("primary" to MAIN), "wow.log.store" to "primary").use {
            it.ownerOf(id).assert().isEqualTo("kim")
        }
    }

    @Test
    fun `a store on another bean of the same database is no move`() {
        val id = start("again", ONE, LOG_ON_MAIN).use { it.open("kim") }
        start("again", mapOf(MAIN to MAIN, AGAIN to AGAIN), "wow.log.store" to AGAIN).use {
            it.ownerOf(id).assert().isEqualTo("kim")
            it.open("lee").assert().isNotEqualTo(id)
        }
    }

    @Test
    fun `a type without a commit may move, whatever its first start recorded of it`() {
        start("unused", ONE, LOG_ON_MAIN).close()
        start("unused", TWO, LOG_ON_MAIN, "$ACCOUNT.log.store" to ARCHIVE).use {
            it.ownerOf(it.open("kim")).assert().isEqualTo("kim")
        }
    }

    protected companion object {
        const val MAIN = "main"
        const val ARCHIVE = "archive"
        const val AGAIN = "again"
        private const val ACCOUNT = "wow.aggregates.[bank.account]"
        private const val PARTITIONS = 4
        private const val RUN = 8
        private val LOG_ON_MAIN = "wow.log.store" to MAIN
        private val ONE = mapOf(MAIN to MAIN)
        private val TWO = mapOf(MAIN to MAIN, ARCHIVE to ARCHIVE)
    }
}

/** The pools `main` and `archive`, on two databases of one PostgreSQL server, and `again`, a second one on the first. */
@Configuration(proxyBeanMethods = false)
class MainAndArchiveDataSources {
    @Bean(destroyMethod = "close")
    fun main(environment: Environment): HikariDataSource = dataSource(environment, "main")

    @Bean(destroyMethod = "close")
    fun archive(environment: Environment): HikariDataSource = dataSource(environment, "archive")

    @Bean(destroyMethod = "close")
    fun again(environment: Environment): HikariDataSource = dataSource(environment, "again")

    /** The pool of the bean [bean]; one no store of the test is on is on the server's own database. */
    private fun dataSource(environment: Environment, bean: String) = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = environment.getProperty("test.postgres.$bean", WowContainers.postgres.jdbcUrl)
            username = WowContainers.postgres.username
            password = WowContainers.postgres.password
            maximumPoolSize = POOL_SIZE
            minimumIdle = 0
        },
    )

    private companion object {
        const val POOL_SIZE = 4
    }
}

/** A type's log moved between two PostgreSQL databases (#10783). */
class PostgresMovedLogStoreTest : MovedLogStoreCases() {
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

/** The clients `main` and `again`, two on one MongoDB. */
@Configuration(proxyBeanMethods = false)
class MainAndAgainMongoClients {
    @Bean(destroyMethod = "close")
    fun main(): MongoClient = MongoClients.create(WowContainers.mongoUrl)

    @Bean(destroyMethod = "close")
    fun again(): MongoClient = MongoClients.create(WowContainers.mongoUrl)
}

/** A type's log moved between two MongoDB databases (#10783). */
class MongoMovedLogStoreTest : MovedLogStoreCases() {
    override val sources: List<Class<*>> = listOf(HostTestApp::class.java, MainAndAgainMongoClients::class.java)

    override fun store(test: String, name: String, bean: String): Map<String, Any> = mapOf(
        "wow.stores.$name.type" to "mongo",
        "wow.stores.$name.client" to if (bean == AGAIN) AGAIN else MAIN,
        "wow.stores.$name.database" to if (bean == ARCHIVE) "archive_$test" else "main_$test",
    )
}
