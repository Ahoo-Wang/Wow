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

package me.ahoo.wow.query.engine

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.state.InvalidStateReadException
import me.ahoo.wow.query.state.StateNotFoundException
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.spi.observation.Observation
import org.junit.jupiter.api.Test

/** [ReadFacade.observed]: a state read observed and audited as a query is (review R4-Q, Q-7). */
class ReadFacadeTest {
    private val cart = AggregateType("shop", "cart")
    private val ref = cart.ref("acme", "c-1")
    private val caller = QueryCaller(Caller(tenantId = "acme", scope = Scope("alice", null)), QueryEntry.HTTP)

    /** What an observer saw, in order. */
    private class Recording(override val audits: Boolean = true) : QueryObserver {
        val seen = mutableListOf<String>()
        val cancelledRefs = mutableListOf<QueryModelRef>()
        val audited = mutableListOf<QueryAudit>()

        override fun start(ref: QueryModelRef, queryType: QueryType): Observation {
            seen += "start:$queryType"
            return object : Observation {
                override fun failed(error: Throwable) {
                    seen += "failed:${error.javaClass.simpleName}"
                }

                override fun end() {
                    seen += "end"
                }
            }
        }

        override fun onComplete(ref: QueryModelRef, queryType: QueryType) {
            seen += "complete:$queryType"
        }

        override fun onError(ref: QueryModelRef, queryType: QueryType, error: Throwable) {
            seen += "error:$queryType"
        }

        override fun onCancel(ref: QueryModelRef, queryType: QueryType) {
            seen += "cancel:$queryType"
            cancelledRefs += ref
        }

        override fun onAudit(audit: QueryAudit) {
            audited += audit
        }
    }

    @Test
    fun `a read that returns is complete, with its rows`(): Unit = runBlocking {
        val observer = Recording()
        val facade = ReadFacade({ null }, observer = observer)
        facade.observed(cart, StateRead.TRACE, caller, rows = { it.size.toLong() }) { listOf(1, 2, 3) }
            .assert().hasSize(3)
        observer.seen.assert().containsExactly("start:TRACE", "complete:TRACE", "end")
        val audit = observer.audited.single()
        audit.ref.assert().isEqualTo(QueryModelRef.Events(cart))
        audit.queryType.assert().isEqualTo(QueryType.TRACE)
        audit.entry.assert().isEqualTo(QueryEntry.HTTP)
        audit.rows.assert().isEqualTo(3L)
        audit.outcome.assert().isEqualTo(QueryAudit.Outcome.COMPLETE)
        audit.errorCode.assert().isNull()
        audit.modelVersion.assert().isNull()
        audit.maskedFields.assert().isEmpty()
        audit.toString().assert().contains("queryType=TRACE")
    }

    @Test
    fun `a read answered as not found is an error whose reason only the audit keeps`(): Unit = runBlocking {
        val observer = Recording()
        val facade = ReadFacade({ null }, observer = observer)
        StateNotFoundException.Reason.entries.forEach { reason ->
            val refused = runCatching {
                facade.observed<Unit>(cart, StateRead.VERSION, caller) { throw StateNotFoundException(ref, reason) }
            }.exceptionOrNull() as StateNotFoundException
            refused.ref.assert().isEqualTo(ref)
            refused.errorCode.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            refused.message.assert().isEqualTo("No state of $ref.")
        }
        observer.audited.map { it.errorCode }.assert().containsExactly(
            "wow.aggregate.not-found:MISSING",
            "wow.aggregate.not-found:OUT_OF_SCOPE",
            "wow.aggregate.not-found:HIDDEN",
        )
        observer.audited.map { it.outcome }.toSet().assert().containsExactly(QueryAudit.Outcome.ERROR)
        observer.seen.take(4).assert()
            .containsExactly("start:STATE", "error:STATE", "failed:StateNotFoundException", "end")
    }

    @Test
    fun `a parameter error is an invalid query with its violation`(): Unit = runBlocking {
        val observer = Recording()
        val invalid = InvalidStateReadException("'version' is a whole number from 1: '0'.", "invalid-value", "version")
        invalid.errorCode.assert().isEqualTo(QueryErrors.INVALID)
        invalid.message.assert().isEqualTo(invalid.message)
        invalid.code.assert().isEqualTo(QueryErrorCodes.INVALID_VALUE)
        invalid.name.assert().isEqualTo("version")
        invalid.violations.single().path.assert().isEqualTo("version")
        val facade = ReadFacade({ null }, observer = observer)
        runCatching { facade.observed<Unit>(cart, StateRead.AT, caller) { throw invalid } }
        observer.audited.single().errorCode.assert().isEqualTo("wow.query.invalid:invalid-value")
    }

    @Test
    fun `a cancelled read is a cancellation`(): Unit = runBlocking {
        val observer = Recording()
        val facade = ReadFacade({ null }, observer = observer)
        runCatching {
            facade.observed<Unit>(cart, StateRead.LATEST, caller) {
                throw CancellationException("gone")
            }
        }.exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
        runCatching {
            facade.observed<Unit>(cart, StateRead.TRACE, caller) {
                throw CancellationException("gone")
            }
        }.exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
        observer.seen.assert().contains("cancel:STATE", "cancel:TRACE")
        observer.cancelledRefs.assert().containsExactly(QueryModelRef.Snapshot(cart), QueryModelRef.Events(cart))
        observer.audited.map { it.ref to it.outcome }.assert().containsExactly(
            QueryModelRef.Snapshot(cart) to QueryAudit.Outcome.CANCEL,
            QueryModelRef.Events(cart) to QueryAudit.Outcome.CANCEL,
        )
    }

    @Test
    fun `an observer that does not audit builds no audit`(): Unit = runBlocking {
        val observer = Recording(audits = false)
        ReadFacade({ null }, observer = observer).observed(cart, StateRead.LATEST, caller) { "state" }
            .assert().isEqualTo("state")
        observer.seen.assert().containsExactly("start:STATE", "complete:STATE", "end")
        observer.audited.assert().isEmpty()
        // Without an observer, a read only runs.
        ReadFacade({ null }).observed(cart, StateRead.LATEST, caller) { 1 }.assert().isEqualTo(1)
    }

    @Test
    fun `each read is told as a state or a trace, and its shape names only what it asks for`(): Unit = runBlocking {
        StateRead.entries.associateWith { it.queryType }.assert().isEqualTo(
            mapOf(
                StateRead.LATEST to QueryType.STATE,
                StateRead.VERSION to QueryType.STATE,
                StateRead.AT to QueryType.STATE,
                StateRead.TRACE to QueryType.TRACE,
            )
        )
        val observer = Recording()
        val facade = ReadFacade({ null }, observer = observer)
        StateRead.entries.forEach { facade.observed(cart, it, caller) { Unit } }
        facade.observed(cart, StateRead.VERSION, QueryCaller.IN_PROCESS) { Unit }
        val prints = observer.audited.map { it.fingerprint }
        prints.distinct().assert().hasSize(4)
        // Whoever reads, the same shape.
        prints[4].assert().isEqualTo(prints[1])
    }

    @Test
    fun `the engine's reads are observed by the query log and the application's observers`(): Unit = runBlocking {
        val observer = Recording()
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(AggregateManifest("cart", state = StateManifest(Manifest.schemaRef("cart"))))
                ),
            ),
        )
        val engine = QueryEngine.Builder(manifest).observers(listOf(observer)).build()
        engine.reads.observed(cart, StateRead.LATEST, caller) { Unit }
        observer.audited.single().queryType.assert().isEqualTo(QueryType.STATE)
    }

    @Test
    fun `a state read's audit should name its state's masked fields, and those a revealing read returns raw`(): Unit =
        runBlocking {
            val schema = ManifestFixtures.orderSchema()
            val gateway = mockk<QueryGateway> { coEvery { recordSchema() } returns schema }
            val observer = Recording()
            val facade = ReadFacade({ gateway }, observer = observer)
            val order = ManifestFixtures.ORDER
            val revealing = QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true)
            facade.observed(order, StateRead.LATEST, revealing) { Unit }
            facade.observed(order, StateRead.LATEST, QueryCaller.IN_PROCESS) { Unit }
            facade.observed(order, StateRead.VERSION, revealing) { Unit }
            val (latest, masked, version) = observer.audited
            latest.revealedFields.assert().containsExactlyInAnyOrder("state.phone", "state.email")
            latest.maskedFields.assert().contains("state.password").doesNotContain("state.phone")
            latest.ref.assert().isEqualTo(QueryModelRef.Snapshot(order))
            latest.modelVersion.assert().isNull()
            masked.revealedFields.assert().isEmpty()
            masked.maskedFields.assert().contains("state.phone", "state.password")
            // A state of the history reveals what the latest state does to the same caller.
            version.revealedFields.assert().containsExactlyInAnyOrder("state.phone", "state.email")
            version.maskedFields.assert().contains("state.password")
        }

    @Test
    fun `a state read of a type whose state masks nothing should name no fields, revealing or not`(): Unit =
        runBlocking {
            val plain = mockk<QueryGateway> { coEvery { recordSchema() } answers { callOriginal() } }
            plain.recordSchema().assert().isNull()
            val observer = Recording()
            val revealing = QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true)
            ReadFacade({ plain }, observer = observer).observed(cart, StateRead.LATEST, revealing) { Unit }
            ReadFacade({ null }, observer = observer).observed(cart, StateRead.LATEST, revealing) { Unit }
            observer.audited.forEach { audit ->
                audit.maskedFields.assert().isEmpty()
                audit.revealedFields.assert().isEmpty()
            }
            observer.audited.assert().hasSize(2)
        }
}
