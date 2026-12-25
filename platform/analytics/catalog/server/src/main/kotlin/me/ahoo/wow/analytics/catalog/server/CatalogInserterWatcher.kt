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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.clickhouse.data.ClickHouseFormat
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.spi.json.WowJson
import org.springframework.context.SmartLifecycle
import tools.jackson.databind.JsonNode
import java.time.Duration

/**
 * Warns of each of [databases] where an account that is none of the [trusted] writers may insert into `wow_catalog`.
 *
 * A row's `writer` is whom the server takes the inserting account for, so who may insert into the table at all is what
 * the trust in its rows rests on: `INSERT` on it belongs to the accounts of the Sinks alone. Every [interval] it checks
 * which configured databases have a `wow_catalog` table and, once at least one does, reads the server's grants
 * (`system.grants`, `system.role_grants`) and warns once of each set of accounts, not refusing the database. Without
 * `SELECT` on those two tables it checks nothing, and says so once (once a `wow_catalog` table exists). It reads the
 * server the catalog is connected to, not a cluster's others; with no trusted writer no row is adopted, and there is
 * nothing to check.
 */
@OptIn(InternalWowApi::class)
class CatalogInserterWatcher(
    private val client: Client,
    private val databases: List<String>,
    private val trusted: Set<String>,
    private val interval: Duration = DEFAULT_INTERVAL,
) : SmartLifecycle {
    /** Health state of the insert-grants watcher, read concurrently by Actuator without querying ClickHouse. */
    data class HealthSnapshot(
        /** Whether `system.grants` and `system.role_grants` could be read, or null when grants were not read yet. */
        val grantsReadable: Boolean? = null,
        /** Error code or exception class name when [grantsReadable] is false, never a raw exception message. */
        val grantsError: String? = null,
        /** Configured databases whose `wow_catalog` has untrusted accounts with INSERT access, sorted. */
        val warnedDatabases: List<String> = emptyList(),
    )

    /** What was last warned of each database, and why the grants could not be read at the last look, if they were not. */
    private val warned = HashMap<String, Map<String, InsertGrants.Access>>()
    private var activeWarnedDatabases: List<String> = emptyList()
    private var unread: Unread? = null

    @Volatile
    private var health: HealthSnapshot = HealthSnapshot()

    private enum class Unread { DENIED, FAILED }
    private var scope: CoroutineScope? = null
    private var job: Job? = null

    /** Returns the latest immutable health snapshot of this watcher. */
    fun healthSnapshot(): HealthSnapshot = health

    /** Looks at the grants once, and answers what it warned of: nothing that it warned of before. */
    suspend fun look(): List<String> {
        if (trusted.isEmpty()) return emptyList()
        val said = try {
            val found = others()
            if (found == null) {
                unread = null
                activeWarnedDatabases = emptyList()
                publishHealth(grantsReadable = null, grantsError = null)
                emptyList()
            } else {
                activeWarnedDatabases = found.filterValues { it.isNotEmpty() }.keys.sorted()
                found.mapNotNull { (database, accounts) ->
                    val before = warned.put(database, accounts) ?: emptyMap()
                    if (accounts.isEmpty() || accounts == before) null else warning(database, accounts)
                }.also {
                    unread = null
                    publishHealth(grantsReadable = true, grantsError = null)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // The client raises the server's refusal as any exception.
            failure: Exception,
        ) {
            val why = if (denied(failure)) Unread.DENIED else Unread.FAILED
            val error = if (why == Unread.DENIED) ACCESS_DENIED_CODE else failure.javaClass.name
            publishHealth(grantsReadable = false, grantsError = error)
            if (unread == why) return emptyList()
            unread = why
            val needs = "its ClickHouse account needs SELECT on system.grants and system.role_grants"
            val reason = if (why == Unread.DENIED) needs else "the server did not answer, and it looks again in $interval"
            listOf(
                "The analytics catalog cannot check who may insert into $TABLE, and checks nothing: $reason " +
                    "(${failure.message}).",
            )
        }
        said.forEach { logger.warn { it } }
        return said
    }

    private fun publishHealth(grantsReadable: Boolean?, grantsError: String?) {
        health = HealthSnapshot(
            grantsReadable = grantsReadable,
            grantsError = grantsError,
            warnedDatabases = activeWarnedDatabases,
        )
    }

    /** By database that has a `wow_catalog`, the accounts that may insert into it and are no trusted writers; null if unchecked. */
    private suspend fun others(): Map<String, Map<String, InsertGrants.Access>>? {
        if (databases.isEmpty()) return null
        val catalogDatabases = rows(
            ClickHouseCatalogProtocol.CATALOG_DATABASES_SQL,
            mapOf("databases" to databases),
        ).mapNotNull { it.name("database") }
        if (catalogDatabases.isEmpty()) return null
        val grants = InsertGrants(
            rows(ClickHouseCatalogProtocol.INSERT_GRANTS_SQL).map {
                InsertGrants.Grant(
                    user = it.name("user_name"),
                    role = it.name("role_name"),
                    database = it.name("database"),
                    table = it.name("table"),
                    column = it.name("column"),
                    revoked = it["is_partial_revoke"].asInt() != 0,
                )
            },
            rows(ClickHouseCatalogProtocol.ROLE_GRANTS_SQL).map {
                InsertGrants.RoleGrant(
                    it.name("user_name"),
                    it.name("role_name"),
                    it.name("granted_role_name").orEmpty(),
                )
            },
        )
        return catalogDatabases.associateWith { grants.accounts(it, TABLE) - trusted }
    }

    /** Whether the server refused [failure]'s read for want of a privilege. */
    private fun denied(failure: Throwable): Boolean =
        generateSequence(
            failure
        ) { it.cause }.take(MAX_CAUSES).any { it is ServerException && it.code == ACCESS_DENIED }

    private fun warning(database: String, accounts: Map<String, InsertGrants.Access>): String {
        fun of(access: InsertGrants.Access) = accounts.filterValues { it == access }.keys
        val says = listOfNotNull(
            of(InsertGrants.Access.YES).takeIf { it.isNotEmpty() }?.let { "$it may insert into it" },
            of(InsertGrants.Access.MAYBE).takeIf { it.isNotEmpty() }
                ?.let { "$it perhaps, which a grant or a revoke on a shorter name decides if it is a wildcard" },
        ).joinToString(", and ")
        return "$database.$TABLE is open to accounts outside wow.analytics.catalog.trusted-writers: $says. The catalog " +
            "trusts a row by the account that wrote it, so each of them is as trusted as a writer. Revoke INSERT on the " +
            "table from every account that is no Sink's, an administrator's included; a Sink's own belongs in " +
            "trusted-writers."
    }

    private suspend fun rows(sql: String, parameters: Map<String, Any> = emptyMap()): List<JsonNode> =
        withContext(Dispatchers.IO) {
            // A profile that cut the list short would leave an account out.
            val settings = ClickHouseCatalogProtocol.querySettings(ClickHouseFormat.JSONEachRow)
            client.query(sql, parameters, settings).awaitResponse().use { response ->
                response.inputStream.bufferedReader().lineSequence().filter(String::isNotBlank)
                    .map { WowJson.mapper.readTree(it) }.toList()
            }
        }

    /** The text of [field], null when the row has none. */
    private fun JsonNode.name(field: String): String? = get(field)?.takeUnless { it.isNull }?.asString()

    override fun start() {
        val started = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = started
        job = started.launch {
            while (isActive) {
                look()
                delay(interval.toMillis())
            }
        }
    }

    override fun stop() {
        scope?.cancel()
        scope = null
        job = null
    }

    override fun isRunning(): Boolean = job?.isActive == true

    companion object {
        /** How often the grants are read. */
        @JvmField
        val DEFAULT_INTERVAL: Duration = Duration.ofMinutes(5)
        private const val ACCESS_DENIED = 497
        private const val ACCESS_DENIED_CODE = "ACCESS_DENIED"
        private const val MAX_CAUSES = 10
        private const val TABLE = ClickHouseCatalog.TABLE
        private val logger = KotlinLogging.logger {}
    }
}
