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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.util.UUID

/**
 * A type's tenant fixed once the type has commits in another (#10424): the start is refused, naming the type, the store
 * and both tenants, unless the tenant is the one its commits are in, or `allow-other-tenants` leaves them where they
 * are, which each start warns of.
 */
@ExtendWith(OutputCaptureExtension::class)
abstract class FixedTenantStartCases {
    private val run = UUID.randomUUID().toString().replace("-", "").take(RUN)

    protected abstract val sources: List<Class<*>>

    /** The properties of the store [MAIN] on [database], its own to the test. */
    protected abstract fun store(database: String): Map<String, Any>

    /** A host of the test [test], whose anonymous callers are of [TENANT]. */
    private fun start(test: String, vararg properties: Pair<String, Any>): Host = startHost(
        "wow.log.partitions" to PARTITIONS,
        "wow.log.store" to MAIN,
        "wow.tenant.default" to TENANT,
        *store("fixed_${test}_$run").toList().toTypedArray(),
        *properties,
        sources = sources,
    )

    /** Opens an account of [owner], and answers its id and the tenant it is in. */
    private fun Host.open(owner: String): Pair<String, String> {
        val opened = post("/bank/account/open-account", """{"owner":"$owner"}""")
        opened.status.assert().isEqualTo(200)
        return opened.body!!["ref"].let { it["id"].asString() to it["tenantId"].asString() }
    }

    private fun Host.ownerOf(id: String): String? =
        get("/bank/account/$id/state").takeIf { it.status == 200 }?.body?.get("state")?.get("owner")?.asString()

    private fun refused(start: () -> Host): WowConfigurationException {
        val failure = assertThrows<Exception>("The node started on a fixed tenant that hides the type's commits.") {
            start().close()
        }
        return generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().single()
    }

    private fun CapturedOutput.warnings(): List<String> =
        out.lineSequence().filter { "WARN" in it && "The tenant of bank.account is fixed to" in it }.toList()

    @Test
    fun `a tenant fixed over commits in another is refused, naming the type, the store and both tenants`() {
        val (id, tenant) = start("refused").use { it.open("kim") }
        tenant.assert().isEqualTo(TENANT)

        val refusal = refused { start("refused", "$ACCOUNT.tenant" to SHARED) }

        refusal.key.assert().isEqualTo("$ACCOUNT.tenant")
        refusal.value.assert().isEqualTo(SHARED)
        refusal.reason.assert()
            .contains("bank.account", "fixed to $SHARED", "the store $MAIN", "the aggregate $id of the tenant $TENANT")
        refusal.fix.assert().contains("$ACCOUNT.allow-other-tenants=true")
        // The key taken out again, the type goes on in its callers' tenants.
        start("refused").use { it.ownerOf(id).assert().isEqualTo("kim") }
    }

    @Test
    fun `a tenant fixed to the one the commits are in starts, and reaches them`(output: CapturedOutput) {
        val (id, _) = start("same").use { it.open("kim") }
        start("same", "$ACCOUNT.tenant" to TENANT).use { it.ownerOf(id).assert().isEqualTo("kim") }
        output.warnings().assert().isEmpty()
    }

    @Test
    fun `a type let have commits in other tenants starts, warns of them, and does not reach them`(
        output: CapturedOutput,
    ) {
        val (id, _) = start("allowed").use { it.open("kim") }

        start("allowed", "$ACCOUNT.tenant" to SHARED, "$ACCOUNT.allow-other-tenants" to true).use {
            output.warnings().single().assert()
                .contains("fixed to $SHARED", "the store $MAIN", "the aggregate $id of the tenant $TENANT")
                .contains("$ACCOUNT.allow-other-tenants=true")
            it.ownerOf(id).assert().isNull()
            val (another, tenant) = it.open("lee")
            tenant.assert().isEqualTo(SHARED)
            it.ownerOf(another).assert().isEqualTo("lee")
        }
    }

    protected companion object {
        const val MAIN = "main"
        private const val TENANT = "A"
        private const val SHARED = "shared"
        private const val ACCOUNT = "wow.aggregates.[bank.account]"
        private const val PARTITIONS = 4
        private const val RUN = 8
    }
}

/** A tenant fixed over the commits a PostgreSQL database holds (#10424). */
class PostgresFixedTenantStartTest : FixedTenantStartCases() {
    private val created = HashSet<String>()

    override val sources: List<Class<*>> = listOf(HostTestApp::class.java, MainAndArchiveDataSources::class.java)

    override fun store(database: String): Map<String, Any> = mapOf(
        "wow.stores.$MAIN.type" to "postgres",
        "wow.stores.$MAIN.data-source" to MAIN,
        "test.postgres.$MAIN" to urlOf(database),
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

/** A tenant fixed over the commits a MongoDB database holds (#10424). */
class MongoFixedTenantStartTest : FixedTenantStartCases() {
    override val sources: List<Class<*>> = listOf(HostTestApp::class.java, MainAndAgainMongoClients::class.java)

    override fun store(database: String): Map<String, Any> = mapOf(
        "wow.stores.$MAIN.type" to "mongo",
        "wow.stores.$MAIN.client" to MAIN,
        "wow.stores.$MAIN.database" to database,
    )
}
