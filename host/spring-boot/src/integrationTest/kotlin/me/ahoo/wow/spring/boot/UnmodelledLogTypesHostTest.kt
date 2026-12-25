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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.postgres.PostgresEventLog
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.util.UUID

/**
 * Aggregate types recorded in a log store and unknown to the service's model (#10331): the node starts, warns naming
 * each type and the ways out, and lists them under `node.details.unmodelledLogTypes` without changing its status, on
 * both PostgreSQL and MongoDB.
 */
@ExtendWith(OutputCaptureExtension::class)
abstract class UnmodelledLogTypesCases {
    private val run = UUID.randomUUID().toString().replace("-", "").take(RUN)

    protected abstract val sources: List<Class<*>>

    /** The store configuration for [test]'s database. */
    protected abstract fun storeProperties(test: String): Map<String, Any>

    /** Appends one stream of [type] to [test]'s database, as an earlier or later release did. */
    protected abstract fun appendStream(test: String, type: AggregateType, id: String = "a-1")

    private fun testId(name: String): String = "${name}_$run"

    private fun start(test: String): Host = startHost(
        "wow.log.partitions" to PARTITIONS,
        "management.endpoint.health.show-details" to "always",
        *storeProperties(test).toList().toTypedArray(),
        sources = sources,
    )

    private fun Host.openAccount(owner: String): String {
        val opened = post("/bank/account/open-account", """{"owner":"$owner"}""")
        opened.status.assert().isEqualTo(200)
        return opened.body!!["ref"]["id"].asString()
    }

    private fun Host.ownerOf(id: String): String? =
        get("/bank/account/$id/state").takeIf { it.status == 200 }?.body?.get("state")?.get("owner")?.asString()

    private fun Host.assertReportedInHealth(vararg expected: String) {
        val deadline = System.nanoTime() + 10_000_000_000L
        var readiness = get("/actuator/health/readiness")
        while (readiness.status != 200 && System.nanoTime() < deadline) {
            Thread.sleep(50)
            readiness = get("/actuator/health/readiness")
        }
        readiness.status.assert().isEqualTo(200)
        readiness.body!!["status"].asString().assert().isEqualTo("UP")
        val wow = get("/actuator/health/wow")
        wow.status.assert().isEqualTo(200)
        val node = wow.body!!["components"]["node"]
        node["status"].asString().assert().isEqualTo("UP")
        val listed = node["details"]["unmodelledLogTypes"]?.toList()?.map { it.asString() }.orEmpty()
        listed.assert().isEqualTo(expected.toList())
    }

    private fun CapturedOutput.assertWarned(vararg types: String) {
        val line = out.lineSequence().firstOrNull { line ->
            "WARN" in line && "its log stores record aggregate types its model does not know" in line &&
                types.all { it in line }
        }
        line.assert().describedAs("WARN naming ${types.toList()}").isNotNull()
        line!!.assert().contains("@Name", "@BoundedContext(name)")
    }

    @Test
    fun `a renamed aggregate is warned at start and listed in node health without changing its status`(
        output: CapturedOutput,
    ) {
        val test = testId("renamed_agg")
        appendStream(test, AggregateType("bank", "savings"))

        start(test).use {
            output.assertWarned("bank.savings")
            it.assertReportedInHealth("bank.savings")
        }
    }

    @Test
    fun `a renamed context is warned at start and listed in node health without changing its status`(
        output: CapturedOutput,
    ) {
        val test = testId("renamed_ctx")
        appendStream(test, AggregateType("vault", "account"))

        start(test).use {
            output.assertWarned("vault.account")
            it.assertReportedInHealth("vault.account")
        }
    }

    @Test
    fun `an earlier model starting on a log with a newer aggregate type starts, reports it, and parks nothing`(
        output: CapturedOutput,
    ) {
        val test = testId("rollback")
        val existingId = start(test).use { it.openAccount("kim") }
        appendStream(test, AggregateType("bank", "loan"), id = "loan-1")

        start(test).use {
            output.assertWarned("bank.loan")
            it.assertReportedInHealth("bank.loan")
            it.ownerOf(existingId).assert().isEqualTo("kim")
            it.openAccount("lee").assert().isNotEqualTo(existingId)
            val node = it.context.getBean(ServiceNode::class.java)
            runBlocking { node.parked.list().entries }.assert().isEmpty()
        }
    }

    protected fun streamOf(type: AggregateType, id: String): EventStreamRecord = EventStreamRecord(
        ref = type.ref(TENANT, id),
        version = 1,
        commandId = "c-$id",
        requestId = "r-$id",
        commandType = "$type.Create",
        commitTime = 1_700_000_000_000L,
        events = listOf(EventRecord("$type.Created", 1, """{"id":"$id"}""")),
        scope = Scope.NONE,
    )

    protected companion object {
        const val PARTITIONS = 4
        private const val RUN = 8
        private const val TENANT = "default"
    }
}

@Configuration(proxyBeanMethods = false)
class UnmodelledPostgresDataSource {
    @Bean(destroyMethod = "close")
    fun main(environment: Environment): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = environment.getProperty("test.postgres.unmodelled", WowContainers.postgres.jdbcUrl)
            username = WowContainers.postgres.username
            password = WowContainers.postgres.password
            maximumPoolSize = 4
            minimumIdle = 0
        },
    )
}

class PostgresUnmodelledLogTypesTest : UnmodelledLogTypesCases() {
    private val created = HashSet<String>()

    override val sources: List<Class<*>> = listOf(HostTestApp::class.java, UnmodelledPostgresDataSource::class.java)

    override fun storeProperties(test: String): Map<String, Any> = mapOf(
        "wow.stores.main.type" to "postgres",
        "wow.stores.main.data-source" to "main",
        "wow.log.store" to "main",
        "test.postgres.unmodelled" to urlOf("unmodelled_$test"),
    )

    override fun appendStream(test: String, type: AggregateType, id: String) {
        val url = urlOf("unmodelled_$test")
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = url
                username = WowContainers.postgres.username
                password = WowContainers.postgres.password
                maximumPoolSize = 2
            },
        ).use { pool ->
            val log = PostgresEventLog(pool, type.context, PARTITIONS)
            log.createSchema()
            runBlocking { log.append(streamOf(type, id)) }
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }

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

@Configuration(proxyBeanMethods = false)
class UnmodelledMongoClient {
    @Bean(destroyMethod = "close")
    fun main(): MongoClient = MongoClients.create(WowContainers.mongoUrl)
}

class MongoUnmodelledLogTypesTest : UnmodelledLogTypesCases() {
    override val sources: List<Class<*>> = listOf(HostTestApp::class.java, UnmodelledMongoClient::class.java)

    override fun storeProperties(test: String): Map<String, Any> = mapOf(
        "wow.stores.main.type" to "mongo",
        "wow.stores.main.client" to "main",
        "wow.stores.main.database" to "unmodelled_$test",
        "wow.log.store" to "main",
    )

    override fun appendStream(test: String, type: AggregateType, id: String) {
        MongoClients.create(WowContainers.mongoUrl).use { client ->
            val log = MongoEventLog(client, "unmodelled_$test", type.context, PARTITIONS)
            log.createSchema()
            runBlocking { log.append(streamOf(type, id)) }
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }
}
