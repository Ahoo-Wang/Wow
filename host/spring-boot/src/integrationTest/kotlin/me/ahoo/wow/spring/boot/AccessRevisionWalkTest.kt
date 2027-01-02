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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.postgres.PostgresEventLog
import me.ahoo.wow.runtime.access.AccessStampOptions
import me.ahoo.wow.runtime.access.AccessWalking
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * #7379 on each log backend: a version that derives an access attribute another way, its name, kind and multiplicity
 * unchanged, claims no walk, and its history keeps the earlier values; one that also raises the access revision claims
 * the walk again, recorded in the store's registry, and the streams are stamped with what the state derives now.
 */
abstract class AccessRevisionWalkSpec {
    class Document(val id: String) {
        var department: String? = null
    }

    data class Move(val department: String)

    data class Moved(val department: String)

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)

    private fun model(revision: Int, derive: (Document) -> String?) = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { derive(it) }
        accessRevision(revision)
    }

    private val asWritten = model(revision = 1) { it.department }
    private val type = asWritten.type

    /** A log of the context `office` on a database of its own, its schema created. */
    protected abstract fun log(): EventLog

    /**
     * The walks of [model] over [log], on a clock that stands still (#8489): the deadline that
     * [AccessStampOptions.interval] sets for one `maintain()` never passes, so a walk ends with its last page, never
     * because a loaded machine was slow.
     */
    private suspend fun walking(log: EventLog, model: AggregateModel<*>): AccessWalking {
        val group = LeaseGroup.of("service", "office")
        val leases = InMemoryLeaseStore()
        val options = AccessStampOptions(walkBatch = 10, walkRate = 1_000_000, interval = 1.seconds)
        val time = TestTimeSource()
        val membership = ModelMembership(group, "n-1", listOf(model), leases, options.memberTtl, time = time)
        membership.heartbeat()
        return AccessWalking(
            "office",
            group,
            "n-1",
            listOf(model),
            Kernel(log),
            { log },
            leases,
            membership,
            options,
            time = time,
        )
    }

    private suspend fun departments(log: EventLog, id: String): List<Any?> =
        log.read(type.ref("tenant", id)).toList().map { it.access?.get("department") }

    /** Two documents moved to sales, then legal, by the version before, and walked by it. */
    private suspend fun walkedAsWritten(): EventLog {
        val log = log()
        val kernel = Kernel(log)
        listOf("d-1", "d-2").forEach { id ->
            listOf("sales", "legal").forEachIndexed { index, moved ->
                val command = Command(
                    "c-$id-$index",
                    "r-$id-$index",
                    type.ref("tenant", id),
                    Move(moved),
                    scope = Scope("alice"),
                )
                kernel.execute(asWritten, command)
            }
        }
        walking(log, asWritten).maintain()
        checkNotNull(checkNotNull(log.accessWalks).walk(type)).completed.assert().isTrue()
        departments(log, "d-1").assert().containsExactly("legal", "legal")
        return log
    }

    @Test
    fun `a derivation changed under the same revision claims no walk, and the history keeps the earlier values`(): Unit =
        runBlocking {
            val log = walkedAsWritten()
            val walks = checkNotNull(log.accessWalks)
            val before = walks.walk(type)
            walking(log, model(revision = 1) { it.department?.uppercase() }).maintain()
            walks.walk(type).assert().isEqualTo(before)
            departments(log, "d-1").assert().containsExactly("legal", "legal")
        }

    @Test
    fun `a raised revision claims the walk again, and the history takes what the state derives now`(): Unit =
        runBlocking {
            val log = walkedAsWritten()
            walking(log, model(revision = 2) { it.department?.uppercase() }).maintain()
            checkNotNull(checkNotNull(log.accessWalks).walk(type)).let {
                it.schema.assert().isEqualTo("department:string;revision=2")
                it.walked.assert().isEqualTo(2)
                it.completed.assert().isTrue()
            }
            listOf("d-1", "d-2").forEach { departments(log, it).assert().containsExactly("LEGAL", "LEGAL") }
        }
}

class PostgresAccessRevisionWalkTest : AccessRevisionWalkSpec() {
    override fun log(): EventLog {
        val postgres = WowContainers.postgres
        val database = "revision_${UUID.randomUUID().toString().replace("-", "")}"
        PGSimpleDataSource().apply {
            setURL(postgres.jdbcUrl)
            user = postgres.username
            password = postgres.password
        }.connection.use { connection -> connection.createStatement().use { it.execute("CREATE DATABASE $database") } }
        val dataSource = PGSimpleDataSource().apply {
            setURL(postgres.jdbcUrl.replace(Regex("/[^/?]+(\\?|$)"), "/$database$1"))
            user = postgres.username
            password = postgres.password
        }
        return PostgresEventLog(dataSource, "office", PARTITIONS).also { it.createSchema() }
    }
}

class MongoAccessRevisionWalkTest : AccessRevisionWalkSpec() {
    override fun log(): EventLog =
        MongoEventLog(client, "wow_revision_${UUID.randomUUID().toString().take(8)}", "office", PARTITIONS)
            .also { it.createSchema() }

    private companion object {
        val client: MongoClient by lazy { MongoClients.create(WowContainers.mongoUrl) }
    }
}

private const val PARTITIONS = 4
