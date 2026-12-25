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

package me.ahoo.wow.spring.boot.node

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.KeepMaskStrategy
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaSource
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.MemorySnapshotQueries
import me.ahoo.wow.spring.boot.node.VaultFragments.Companion.LOCKER
import me.ahoo.wow.spring.boot.node.VaultFragments.Companion.RENTED
import me.ahoo.wow.spring.boot.node.VaultFragments.Companion.SENSITIVE
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.Bean
import java.io.File

/** The application's mask strategies, the one the rows name registered, and a query schema source of its own. */
class RegisteredStrategies {
    @Bean
    fun strategies(): MaskStrategyResolver = MaskStrategyResolver.of(mapOf(STRATEGY to KeepMaskStrategy(1, 1)))

    /** An application's own query schema source, which declares nothing of the vault's models. */
    @Bean
    fun applicationSource(): QuerySchemaSource = object : QuerySchemaSource {
        override val priority: Int = 300

        override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> = emptyList()
    }
}

/** An application's mask strategies that fail: a defect of the application, not a refusal of a schema. */
class FailingStrategies {
    @Bean
    fun strategies(): MaskStrategyResolver = MaskStrategyResolver { error("the strategies are down") }
}

/** An application's query schema source that fails: a defect of the application, not a refusal of a schema. */
class FailingSource {
    @Bean
    fun applicationSource(): QuerySchemaSource = object : QuerySchemaSource {
        override val priority: Int = 300

        override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> =
            error("the source is down")
    }
}

/** The strategy the rows' payloads name. */
const val STRATEGY = "vault-pin"

/**
 * What a host's start compiles beyond the fragment's own check (#7725): every host, reads on or off, each own payload's
 * masks with the application's mask strategies; a host with reads on, the snapshot and `events` models its gateways
 * compile, over the in-memory storage's facts. A refusal of either fails the start naming the aggregate, the payload
 * or the model, and the place; a failure that is no refusal fails it as itself. A model no gateway compiles is not
 * compiled, so a host whose locker is not queried starts on a declaration no query reads, as before.
 */
class HostReadSideModelsTest {
    @TempDir
    lateinit var classPath: File

    private val vault by lazy { VaultFragments(classPath) }
    private val queried = listOf(HostTestApp::class.java, MemorySnapshotQueries::class.java)
    private val owner = SENSITIVE + ("x-wow-mask" to mapOf("strategy" to STRATEGY))

    @TestFactory
    fun `a mask strategy no resolver supplies fails the start, read or published`(): List<DynamicTest> =
        Running.entries.map { running ->
            DynamicTest.dynamicTest(running.name) {
                vault.failure(vault.loader(locker = mapOf("owner" to owner), publishes = running.publishes), running)
                    .assert().contains(
                        "the state of vault.locker, #/\$defs/$LOCKER: Invalid x-wow-mask on [state.owner]: Mask " +
                            "strategy [$STRATEGY] is not registered",
                    )
            }
        }

    @Test
    fun `two refused payloads are listed by one check`() {
        val loader = vault.loader(locker = mapOf("owner" to owner), rented = mapOf("owner" to owner))
        vault.rootCause(loader, Running.READS).assert().contains(
            "The read side refuses payloads of the node's Manifest:\n" +
                "- the state of vault.locker, #/\$defs/$LOCKER: Invalid x-wow-mask on [state.owner]",
            "\n- the body of event LockerRented of vault.locker, #/\$defs/$RENTED: Invalid x-wow-mask on [state.owner]",
        )
    }

    @Test
    fun `a strategy the application registers and a source of its own start a queried host`() {
        val loader = vault.loader(locker = mapOf("owner" to owner), queries = listOf("snapshot", "events"))
        vault.start(loader, Running.READS, queried + RegisteredStrategies::class.java).use { host ->
            host.node.contexts.keys.assert().contains("vault")
        }
    }

    @Test
    fun `a malformed alias of a queried aggregate fails the start, naming the snapshot model`() {
        val owner = mapOf("type" to "string", "x-wow-alias" to listOf("aggregateId"))
        val loader = vault.loader(locker = mapOf("owner" to owner), queries = listOf("snapshot"))
        vault.failure(loader, Running.READS, queried).assert().contains(
            "the snapshot model of vault.locker: Query field alias [aggregateId] of [state.owner] names another field",
        )
    }

    @Test
    fun `a malformed x-wow-index of a queried aggregate fails the start, naming the snapshot model`() {
        val badIndex = listOf(mapOf("name" to "bad-name", "keys" to listOf("state.owner")))
        val loader = vault.loader(lockerKeywords = mapOf("x-wow-index" to badIndex), queries = listOf("snapshot"))
        vault.failure(loader, Running.READS, queried).assert()
            .contains("the snapshot model of vault.locker: Index name [bad-name]")
    }

    @Test
    fun `an alias in an event's body that names another field fails the start, naming the events model`() {
        // The events model's own field: an alias may not name another field.
        val owner = mapOf("type" to "string", "x-wow-alias" to listOf("aggregateId"))
        val loader = vault.loader(rented = mapOf("owner" to owner), queries = listOf("events"))
        vault.failure(loader, Running.READS).assert().contains(
            "the events model of vault.locker: Query field alias [aggregateId] of [events.body.owner] names another " +
                "field",
        )
    }

    @Test
    fun `a malformed alias of an aggregate no query reads starts, and its state is read`() {
        val owner = mapOf("type" to "string", "x-wow-alias" to listOf("aggregateId"))
        vault.start(vault.loader(locker = mapOf("owner" to owner)), Running.READS).use { host ->
            host.post("/vault/locker/l-1/rent-locker", """{"owner":"mona"}""").status.assert().isEqualTo(200)
            val state = host.get("/vault/locker/l-1/state")
            state.status.assert().describedAs("${state.body}").isEqualTo(200)
            state.body.toString().assert().contains("mona")
        }
    }

    @Test
    fun `a schema outside the closed dialect fails the start even when no query reads the aggregate`() {
        val badAlias = mapOf("type" to "string", "x-wow-alias" to "holder")
        vault.failure(vault.loader(locker = mapOf("owner" to badAlias)), Running.READS).assert()
            .contains("x-wow-alias", "must be an array of strings")
        val badIndex = mapOf("x-wow-index" to "owner")
        vault.failure(vault.loader(lockerKeywords = badIndex), Running.READS).assert()
            .contains("x-wow-index", "must be an array")
    }

    @Test
    fun `mask strategies that fail fail the start as themselves, naming the payload and the resolver`() {
        val loader = vault.loader(locker = mapOf("owner" to owner))
        vault.failure(loader, Running.READS, listOf(HostTestApp::class.java, FailingStrategies::class.java))
            .assert().contains(
                "The read side failed on the state of vault.locker, #/\$defs/$LOCKER: ",
                "The mask strategy resolver ",
                "failed on [$STRATEGY]: java.lang.IllegalStateException: the strategies are down",
            )
    }

    @Test
    fun `a source that fails fails the start as itself, naming the model`() {
        val loader = vault.loader(queries = listOf("snapshot"))
        vault.failure(loader, Running.READS, queried + FailingSource::class.java).assert()
            .contains("The read side failed on the snapshot model of ", "the source is down")
    }
}
