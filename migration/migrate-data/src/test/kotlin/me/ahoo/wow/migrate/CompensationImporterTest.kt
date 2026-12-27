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

package me.ahoo.wow.migrate

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.migrate.example.NineXCompensationExample
import me.ahoo.wow.migrate.example.NineXCompensationExample.CART_SAGA
import me.ahoo.wow.migrate.example.NineXCompensationExample.ORDER_CREATED
import me.ahoo.wow.migrate.example.NineXCompensationExample.ORDER_ID
import me.ahoo.wow.migrate.example.NineXCompensationExample.ORDER_STATE
import me.ahoo.wow.migrate.example.NineXCompensationExample.TENANT
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.ledger.tokenAsRead
import me.ahoo.wow.spi.ledger.tokenInPartition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds

class CompensationImporterTest {
    private val cartSaga = SubscriptionId(NineXExample.CONTEXT, CART_SAGA)
    private val orderCreated = SubscriptionId(NineXExample.CONTEXT, ORDER_CREATED)
    private val orderState = SubscriptionId(NineXExample.CONTEXT, ORDER_STATE)

    private val order = NineXAggregate("example-service", "order")
    private val cart = NineXAggregate("example-service", "cart")
    private val log = InMemoryEventLog(4)
    private val ledger = InMemoryFailureLedger()
    private val ledgerEntries = ParkedAggregates(ledger)
    private val checkpoints = InMemoryCheckpointRepository()
    private val plan = NineXCompensationExample.plan
    private val ref = NineXExample.orderModel.type.ref(TENANT, ORDER_ID)
    private val reports = mutableListOf<String>()

    /** Every example execution but the projector's, which the port reads from another context's topic. */
    private val source =
        InMemoryNineXCompensationSource(NineXCompensationExample.executions().filter { it.id != "0VYC0mp1nA0006" })

    private suspend fun importStreams() {
        val events = InMemoryNineXEventSource(NineXExample.streams())
        val importer = EventStreamImporter(events, plan, { log }, checkpoints)
        importer.importAll(order)
        importer.importAll(cart)
    }

    private fun importer(options: ImportOptions = ImportOptions(pageSize = 2), from: NineXCompensationSource = source) =
        CompensationImporter(from, plan, {
            log
        }, { ledger }, checkpoints, options, { reports += it.render() }, { reports += it })

    private fun comparison() = CompensationComparison(source, plan, { log }, { ledger }, 2, { reports += it })

    @Test
    fun `unresolved executions park their aggregates for the mapped subscriptions, with their retry state`(): Unit =
        runTest {
            importStreams()
            importer().importAll().assert().isEqualTo(CompensationProgress(3, 0, 1, 0, true))

            // 1: no retry yet, the default spec; the 9.x error code is the reason, never its message or stack trace.
            val first = checkNotNull(ledger.parked(cartSaga, ref))
            first.assert().isEqualTo(
                ParkedAggregate.of(
                    cartSaga,
                    ref,
                    Partitioner.partitionOf(ref, log.partitions),
                    1,
                    "IllegalState: [9.x execution 0VYC0mp1nA0001]",
                    FAILED_AT,
                    retrySpec = ParkedRetrySpec.of(10, 180.seconds, 120.seconds),
                    parkingId = first.parkingId,
                ),
            )
            // 2: renamed function, one retry made, the applied spec and the recoverable mark.
            val second = checkNotNull(ledger.parked(orderCreated, ref))
            second.assert().isEqualTo(
                ParkedAggregate.of(
                    orderCreated,
                    ref,
                    Partitioner.partitionOf(ref, log.partitions),
                    1,
                    "Conflict: [9.x execution 0VYC0mp1nA0002]",
                    FAILED_AT + 181_000,
                    retries = 1,
                    lastRetryAt = FAILED_AT + 180_000,
                    retrySpec = ParkedRetrySpec.of(5, 60.seconds, 30.seconds),
                    recoverable = Recoverable.RECOVERABLE,
                    parkingId = second.parkingId,
                ),
            )
            // 4: a retry in flight (PREPARED) of an unrecoverable execution of a state event.
            ledger.parked(orderState, ref)!!.also {
                it.fromVersion.assert().isEqualTo(3)
                it.retries.assert().isEqualTo(1)
                it.lastRetryAt.assert().isEqualTo(FAILED_AT + 180_000)
                it.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
                it.reason.assert().doesNotContain("\tat ")
            }
            // 3 (succeeded) and 5 (deleted) are history; 7's order has no stream.
            ledger.list(cartSaga).assert().hasSize(1)
            reports.assert()
                .contains(
                    "UNRESOLVED 9.x execution 0VYC0mp1nA0007 (example-service.CartSaga.onOrderCreated on " +
                        "example-service.order/(0)/0VYMissingOrder v1): the V10 log holds no version 1 of " +
                        "${NineXExample.orderModel.type.ref(TENANT, "0VYMissingOrder")}; it is not imported",
                )
                .contains(
                    "9.x compensation done: 4 unresolved executions, 3 imported, 0 already parked, 1 not imported; 0 " +
                        "of other services left",
                )
            checkpoints.load().compensation!!.after.assert().isEqualTo("0VYC0mp1nA0007")

            // Complete: a run again does nothing; a restart finds every entry already parked.
            importer().importAll().imported.assert().isEqualTo(3)
            importer(ImportOptions(pageSize = 2, restart = true)).importAll()
                .assert().isEqualTo(CompensationProgress(0, 3, 1, 0, true))
        }

    @Test
    fun `an aggregate parked from an earlier version stays so, a later failure is covered by it`(): Unit = runTest {
        importStreams()
        val first = NineXCompensationExample.execution(1)
        val later = InMemoryNineXCompensationSource(
            listOf(first.copy(id = "a", version = 3), first.copy(id = "b"), first.copy(id = "c", version = 2)),
        )
        importer(from = later).importAll().assert().isEqualTo(CompensationProgress(2, 1, 0, 0, true))
        ledger.parked(cartSaga, ref)!!.fromVersion.assert().isEqualTo(1)
    }

    @Test
    fun `executions without a mapping, of an aggregate not imported or of another service are not imported`(): Unit =
        runTest {
            importStreams()
            val first = NineXCompensationExample.execution(1)
            val others = InMemoryNineXCompensationSource(
                listOf(
                    NineXCompensationExample.execution(6),
                    first.copy(id = "unmapped", function = first.function.copy(processor = "PaymentSaga")),
                    first.copy(id = "payment", aggregate = NineXAggregate("example-service", "payment")),
                    first.copy(id = "other", function = first.function.copy(context = "payment-service")),
                ),
            )
            importer(from = others).importAll().assert().isEqualTo(CompensationProgress(0, 0, 3, 1, true))
            reports.assert()
                .contains(
                    "UNRESOLVED 9.x execution 0VYC0mp1nA0006 (example-service.OrderProjector.onOrderPaid on " +
                        "example-service.order/(0)/$ORDER_ID v3): the V10 subscription OrderProjector.onOrderPaid of " +
                        "reporting does not read the log of example; it is not imported",
                )
                .anyMatch { it.contains("the 9.x processor example-service.PaymentSaga has no subscription mapping") }
                .anyMatch { it.contains("this map does not import the 9.x aggregate example-service.payment") }
            ledger.list(cartSaga).assert().isEmpty()
        }

    @Test
    fun `a subscription is resolved in its aggregate's context, whichever context declares its name first`(): Unit =
        runTest {
            importStreams()
            val example = plan.manifest.contexts.first()
            // Another context's subscription of the same name, of example's published order events.
            val analytics = ContextManifest(
                name = "analytics",
                subscriptions = listOf(
                    SubscriptionManifest(
                        name = CART_SAGA,
                        kind = SubscriptionKind.SAGA,
                        source = SubscriptionSource(context = example.name, aggregates = listOf("order")),
                        function = FunctionManifest(FunctionKind.SAGA, "analytics", "CartSaga", "onOrderCreated"),
                    ),
                ),
            )
            val execution = NineXCompensationExample.execution(1)
            listOf(listOf(analytics, example), listOf(example, analytics)).forEach { first ->
                val manifest = Manifest(contexts = first + plan.manifest.contexts.drop(1))
                val parked = InMemoryFailureLedger()
                val progress = CompensationImporter(
                    InMemoryNineXCompensationSource(listOf(execution)),
                    MigrationPlan(NineXCompensationExample.map, manifest),
                    { log },
                    { parked },
                    InMemoryCheckpointRepository(checkpoints.load().copy(compensation = null)),
                ).importAll()
                progress.imported.assert().isEqualTo(1)
                parked.parked(cartSaga, ref)!!.fromVersion.assert().isEqualTo(execution.version)
            }
        }

    @Test
    fun `a dry run resolves every execution and parks none, after a dry run of the streams`(): Unit = runTest {
        importer(ImportOptions(dryRun = true)).importAll().assert().isEqualTo(CompensationProgress(4, 0, 0, 0, true))
        ledger.list(cartSaga).assert().isEmpty()
    }

    @Test
    fun `the event streams are imported first`(): Unit = runTest {
        assertThrows<MigrationException> { importer().importAll() }.message!!.assert()
            .contains("The full import of [example-service.order, example-service.cart] has not completed")
    }

    @Test
    fun `compare finds every unresolved execution parked, and reports one that is not`(): Unit = runTest {
        importStreams()
        importer().importAll()
        comparison().compare().assert().isEqualTo(CompensationComparisonResult(3, 0, 1))
        reports.assert().contains(
            "9.x compensation compared: 3 unresolved executions, 0 differ, 1 not imported; 0 imported entries no " +
                "longer unresolved in 9.x",
        )

        ledgerEntries.resolve(ledger.parked(cartSaga, ref)!!.token)
        ledgerEntries.resolve(ledger.parked(orderCreated, ref)!!.token)
        ledgerEntries.park(ParkedAggregate.of(orderCreated, ref, 0, 2, "later", FAILED_AT))
        val result = comparison().compare()
        result.assert().isEqualTo(CompensationComparisonResult(3, 2, 1))
        result.passed.assert().isFalse()
        reports.assert()
            .anyMatch { it.startsWith("DIFFERS 9.x execution 0VYC0mp1nA0001") && it.endsWith("9.x $CART_SAGA v1, V10 (none)") }
            .anyMatch { it.startsWith("DIFFERS 9.x execution 0VYC0mp1nA0002") && it.endsWith("V10 parked from v2") }
    }

    @Test
    fun `an execution 9x resolves after the import is resolved in V10 by the final restart`(): Unit = runTest {
        importStreams()
        importer().importAll().imported.assert().isEqualTo(3)

        // 9.x retries execution 1 successfully and skips execution 2 (deletes its aggregate) during the window.
        source.update(NineXCompensationExample.execution(1).copy(status = NineXExecutionFailed.SUCCEEDED))
        source.update(NineXCompensationExample.execution(2).copy(deleted = true))
        // A run on a complete checkpoint does not walk again, so it does not converge either.
        importer().importAll().resolved.assert().isEqualTo(0)
        ledger.parked(cartSaga, ref).assert().isNotNull()

        importer(ImportOptions(pageSize = 2, restart = true)).importAll()
            .assert().isEqualTo(CompensationProgress(0, 1, 1, 0, true, resolved = 2))
        ledger.parked(cartSaga, ref).assert().isNull()
        ledger.parked(orderCreated, ref).assert().isNull()
        ledger.parked(orderState, ref).assert().isNotNull()
        reports.assert()
            .anyMatch { it.startsWith("RESOLVED $CART_SAGA $ref from v1: the 9.x execution 0VYC0mp1nA0001") }
            .anyMatch { it.endsWith("succeeded in 9.x") }
            .anyMatch { it.endsWith("skipped in 9.x") }
            .anyMatch { it.endsWith("2 imported entries resolved, 9.x no longer leaving them unresolved") }
        comparison().compare().passed.assert().isTrue()
    }

    /** A 9.x before v8.9.8 stored whatever retry spec it was sent. */
    @Test
    fun `a restart names an execution whose retry spec V10 refuses, and resolves its entry once 9x skipped it`(): Unit =
        runTest {
            importStreams()
            importer().importAll().imported.assert().isEqualTo(3)
            val refused = NineXCompensationExample.execution(1).copy(maxRetries = -1)
            source.update(refused)
            assertThrows<MigrationException> {
                importer(ImportOptions(pageSize = 2, restart = true)).importAll()
            }.message.assert().contains("9.x execution 0VYC0mp1nA0001 holds what V10 cannot park: ")
            ledger.parked(cartSaga, ref).assert().isNotNull()

            source.update(refused.copy(deleted = true))
            importer(ImportOptions(pageSize = 2, restart = true)).importAll().resolved.assert().isEqualTo(1)
            ledger.parked(cartSaga, ref).assert().isNull()
        }

    @Test
    fun `the restart parks an aggregate again from the execution that still holds it`(): Unit = runTest {
        importStreams()
        val first = NineXCompensationExample.execution(1)
        val executions = InMemoryNineXCompensationSource(
            listOf(first.copy(id = "a"), first.copy(id = "b", version = 3)),
        )
        importer(from = executions).importAll().assert().isEqualTo(CompensationProgress(1, 1, 0, 0, true))
        CompensationPlan.originOf(ledger.parked(cartSaga, ref)!!.reason).assert().isEqualTo("a")

        // a succeeds; b, a later failure of the same aggregate, still waits in 9.x.
        executions.update(first.copy(id = "a", status = NineXExecutionFailed.SUCCEEDED))
        importer(ImportOptions(pageSize = 2, restart = true), executions).importAll()
            .assert().isEqualTo(CompensationProgress(1, 0, 0, 0, true, resolved = 1))
        ledger.parked(cartSaga, ref)!!.also {
            it.fromVersion.assert().isEqualTo(3)
            CompensationPlan.originOf(it.reason).assert().isEqualTo("b")
        }

        // Gone from 9.x altogether: resolved too.
        val empty = InMemoryNineXCompensationSource()
        importer(ImportOptions(restart = true), empty).importAll().resolved.assert().isEqualTo(1)
        ledger.list(cartSaga).assert().isEmpty()
        reports.assert().anyMatch { it.endsWith("the 9.x execution b it was imported for is gone from 9.x") }
    }

    /** Execution 1 as 9.x holds it after retrying it until it stopped: spent, marked unrecoverable, a new message. */
    private fun retriedInNineX(execution: NineXExecutionFailed = NineXCompensationExample.execution(1)) =
        execution.copy(
            retries = 3,
            retryAt = execution.retryAt + 900_000,
            executeAt = execution.executeAt + 910_000,
            maxRetries = 3,
            minBackoff = 60,
            executionTimeout = 30,
            recoverable = "UNRECOVERABLE",
        )

    @Test
    fun `the final restart restates an entry the import parked to what 9x holds of its execution now, once`(): Unit =
        runTest {
            importStreams()
            importer().importAll()
            val imported = ledger.parked(cartSaga, ref)!!
            imported.retryable(imported.retrySpec!!).assert().isTrue()
            val current = retriedInNineX()
            source.update(current)

            // Before the final restart, compare finds the imported entry behind 9.x.
            comparison().compare().also {
                it.differ.assert().isEqualTo(1)
                it.passed.assert().isFalse()
            }
            reports.assert().anyMatch {
                it.startsWith("DIFFERS 9.x execution $current: 9.x 3 retries") && it.contains(", V10 0 retries")
            }

            val restarted = importer(ImportOptions(pageSize = 2, restart = true)).importAll()
            restarted.restated.assert().isEqualTo(1)
            restarted.already.assert().isEqualTo(3)
            restarted.render().assert().endsWith(
                "; 1 imported entries restated to their executions' retry state in 9.x"
            )
            val restated = ledger.parked(cartSaga, ref)!!
            val expected = (plan.compensation.parkedOf(current) { restated.partition } as ParkedTarget.Parked).entry
            restated.assert().isEqualTo(
                expected.copyWith(parkingId = imported.parkingId, revision = imported.revision + 1)
            )
            restated.retryable(restated.retrySpec!!).assert().isFalse()
            comparison().compare().passed.assert().isTrue()

            // The same 9.x state again writes nothing.
            importer(ImportOptions(pageSize = 2, restart = true)).importAll().restated.assert().isEqualTo(0)
            ledger.parked(cartSaga, ref).assert().isEqualTo(restated)
        }

    @Test
    fun `an entry V10 re-parked, another execution's, or one written since it was read is not restated`(): Unit =
        runTest {
            importStreams()
            val first = NineXCompensationExample.execution(1)
            // b fails later on the aggregate a parks: the entry stays a's.
            val later = first.copy(id = "b", version = 3)
            val executions = InMemoryNineXCompensationSource(
                listOf(first, later, NineXCompensationExample.execution(2))
            )
            importer(from = executions).importAll()
            val orderEntry = ledger.parked(orderCreated, ref)!!
            ledgerEntries.repark(orderEntry.token, orderEntry.copyWith(reason = "Conflict: again"))
            val entries = ledger.list(cartSaga) + ledger.list(orderCreated)
            executions.update(retriedInNineX(later))
            executions.update(retriedInNineX(NineXCompensationExample.execution(2)))
            importer(ImportOptions(restart = true, overwriteCompensation = true), executions).importAll()
                .restated.assert().isEqualTo(0)
            (ledger.list(cartSaga) + ledger.list(orderCreated)).assert().isEqualTo(entries)

            // An operator marks the entry between the import's read and its restate: the restate writes nothing.
            executions.update(retriedInNineX(first))
            val marking = object : FailureLedger by ledger {
                override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                    row(subscription, ref)?.takeIf { it.parked }

                override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                    ledger.row(subscription, ref).also { found ->
                        found?.let { ledgerEntries.markRecoverable(it.token, Recoverable.RECOVERABLE) }
                    }
            }
            CompensationImporter(
                executions,
                plan,
                { log },
                { marking },
                checkpoints,
                ImportOptions(restart = true, overwriteCompensation = true),
            )
                .importAll().restated.assert().isEqualTo(0)
            ledger.parked(cartSaga, ref)!!.also {
                it.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
                it.retries.assert().isEqualTo(first.retries)
            }
        }

    @Test
    fun `entries V10 parked itself, or re-parked, are never touched`(): Unit = runTest {
        importStreams()
        importer().importAll()
        val other = NineXExample.orderModel.type.ref(TENANT, "another")
        ledgerEntries.park(ParkedAggregate.of(cartSaga, other, 0, 1, "IllegalState: boom", FAILED_AT))
        // A resume that failed again re-parked the imported entry with its own reason.
        val orderEntry = ledger.parked(orderCreated, ref)!!
        ledgerEntries.repark(orderEntry.token, orderEntry.copyWith(reason = "Conflict: again"))

        source.update(NineXCompensationExample.execution(2).copy(status = NineXExecutionFailed.SUCCEEDED))
        importer(ImportOptions(pageSize = 2, restart = true, overwriteCompensation = true)).importAll()
            .resolved.assert().isEqualTo(0)
        ledger.parked(cartSaga, other).assert().isNotNull()
        ledger.parked(orderCreated, ref)!!.reason.assert().isEqualTo("Conflict: again")
        comparison().compare().stale.assert().isEqualTo(0)
    }

    @Test
    fun `compare reports an imported entry whose execution 9x resolved since`(): Unit = runTest {
        importStreams()
        importer().importAll()
        source.update(NineXCompensationExample.execution(1).copy(status = NineXExecutionFailed.SUCCEEDED))
        val result = comparison().compare()
        result.assert().isEqualTo(CompensationComparisonResult(2, 0, 1, stale = 1))
        result.passed.assert().isFalse()
        reports.assert().anyMatch {
            it.startsWith("DIFFERS V10 $CART_SAGA $ref parked from v1: the 9.x execution 0VYC0mp1nA0001") &&
                it.endsWith("it was imported for is succeeded in 9.x")
        }
    }

    @Test
    fun `the origin of an imported entry is read back from its reason only`() {
        val execution = NineXCompensationExample.execution(2)
        CompensationPlan.originOf(CompensationPlan.reasonOf(execution)).assert().isEqualTo(execution.id)
        CompensationPlan.originOf("Conflict: stock reserved twice").assert().isNull()
        CompensationPlan.originOf("Conflict: [9.x execution ]").assert().isNull()
        CompensationPlan.originOf("Conflict: [9.x execution a b]").assert().isNull()
    }

    @Test
    fun `the reason is the error code alone, never the message it failed with, and an unknown mark is unknown`() {
        // A reason names what failed, never a value it failed on: a 9.x message may hold one (#7529).
        // The fixture's 9.x message names the order it failed on ("the order 0VY3GwaK4OmV00E failed in CartSaga"),
        // which the import does not read.
        val execution = NineXCompensationExample.execution(1)
        CompensationPlan.reasonOf(execution).assert().isEqualTo("IllegalState: [9.x execution 0VYC0mp1nA0001]")
        CompensationPlan.recoverableOf("RECOVERABLE").assert().isEqualTo(Recoverable.RECOVERABLE)
        CompensationPlan.recoverableOf("SOMETIMES").assert().isEqualTo(Recoverable.UNKNOWN)
    }

    @Test
    fun `importing an earlier-version execution after a later-version one keeps its retry state and passes compare (#9386)`():
        Unit = runTest {
        importStreams()
        val base = NineXCompensationExample.execution(1)
        val laterVersionFirst = base.copy(
            id = "exec-1",
            version = 3,
            errorCode = "TransientTimeout",
            retries = 0,
            retryAt = base.executeAt,
            maxRetries = 10,
            minBackoff = 180,
            executionTimeout = 120,
            recoverable = "RECOVERABLE",
        )
        val earlierVersionSecond = base.copy(
            id = "exec-2",
            version = 1,
            errorCode = "PermanentBadData",
            retries = 10,
            retryAt = base.executeAt + 60_000,
            maxRetries = 5,
            minBackoff = 30,
            executionTimeout = 15,
            recoverable = "UNRECOVERABLE",
        )
        val executions = InMemoryNineXCompensationSource(listOf(laterVersionFirst, earlierVersionSecond))
        importer(from = executions).importAll().assert().isEqualTo(CompensationProgress(2, 0, 0, 0, true))

        val parked = ledger.parked(cartSaga, ref)!!
        parked.fromVersion.assert().isEqualTo(1)
        parked.reason.assert().isEqualTo("PermanentBadData: [9.x execution exec-2]")
        parked.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        parked.retries.assert().isEqualTo(10)
        parked.lastRetryAt.assert().isEqualTo(base.executeAt + 60_000)
        parked.retrySpec.assert().isEqualTo(ParkedRetrySpec.of(5, 30.seconds, 15.seconds))
        // Both executions tied on executeAt: parkingId distinguishes the merged parking and failedAt advances monotonically.
        parked.failedAt.assert().isEqualTo(base.executeAt + 1)

        val compared = CompensationComparison(executions, plan, { log }, { ledger }, 2, { reports += it }).compare()
        compared.differ.assert().isEqualTo(0L)
        compared.passed.assert().isTrue()
    }

    @Test
    fun `restate after a tied earlier-version merge preserves parkingId fence, passes compare, and still tracks later retries (#9422)`():
        Unit = runTest {
        importStreams()
        val base = NineXCompensationExample.execution(1)
        val standing = base.executeAt
        val first = base.copy(id = "e1", version = 3, retries = 2, retryAt = standing + 60_000)
        val second = base.copy(id = "e2", version = 1, executeAt = standing)
        importer(from = InMemoryNineXCompensationSource(listOf(first))).importAll()
        val firstParked = ledger.parked(cartSaga, ref)!!
        val executions = InMemoryNineXCompensationSource(listOf(first, second))
        importer(ImportOptions(restart = true), from = executions).importAll()

        val merged = ledger.parked(cartSaga, ref)!!
        merged.fromVersion.assert().isEqualTo(1)
        merged.retries.assert().isEqualTo(0)
        merged.failedAt.assert().isEqualTo(standing + 1)
        merged.parkingId.assert().isNotEqualTo(firstParked.parkingId)

        // A resolve or retry repark naming the replaced parking token must be rejected by the fence.
        ledgerEntries.resolve(firstParked.tokenInPartition).removedOrNull.assert().isNull()
        ledger.parked(cartSaga, ref).assert().isNotNull()
        val retryRepark = merged.copyWith(
            fromVersion = 7,
            reason = "retry failed again",
            failedAt = merged.failedAt + 5,
        )
        ledgerEntries.repark(firstParked.tokenInPartition, retryRepark).changed.assert().isFalse()
        ledger.parked(cartSaga, ref)!!.fromVersion.assert().isEqualTo(1)

        // Compare passes right after import, and a restart over the same 9.x state restates nothing.
        CompensationComparison(executions, plan, { log }, { ledger }, 2).compare().passed.assert().isTrue()
        importer(
            ImportOptions(pageSize = 2, restart = true),
            from = executions,
        ).importAll().restated.assert().isEqualTo(0)

        // When 9.x later retries the execution with a new executeAt, compare detects the drift and restart restates it.
        val retried = retriedInNineX(second)
        executions.update(retried)
        CompensationComparison(executions, plan, { log }, { ledger }, 2).compare().differ.assert().isEqualTo(1L)
        importer(
            ImportOptions(pageSize = 2, restart = true),
            from = executions,
        ).importAll().restated.assert().isEqualTo(1)
        ledger.parked(cartSaga, ref)!!.also {
            it.failedAt.assert().isEqualTo(retried.executeAt)
            it.retries.assert().isEqualTo(retried.retries)
        }
        CompensationComparison(executions, plan, { log }, { ledger }, 2).compare().passed.assert().isTrue()
    }

    @Test
    fun `merge without a tie keeps the earlier execution's own failedAt and rejects replaced parking fences (#9422)`():
        Unit = runTest {
        importStreams()
        val base = NineXCompensationExample.execution(1)
        val standing = base.executeAt
        val first = base.copy(id = "e1", version = 3, retries = 2, retryAt = standing + 60_000)
        val second = base.copy(id = "e2", version = 1, executeAt = standing + 1)
        importer(from = InMemoryNineXCompensationSource(listOf(first))).importAll()
        val firstParked = ledger.parked(cartSaga, ref)!!
        val executions = InMemoryNineXCompensationSource(listOf(first, second))
        importer(ImportOptions(restart = true), from = executions).importAll()

        val merged = ledger.parked(cartSaga, ref)!!
        merged.fromVersion.assert().isEqualTo(1)
        merged.failedAt.assert().isEqualTo(standing + 1)
        ledgerEntries.resolve(firstParked.tokenInPartition).removedOrNull.assert().isNull()
        val retryRepark = merged.copyWith(
            fromVersion = 7,
            reason = "retry failed again",
            failedAt = merged.failedAt + 5,
        )
        ledgerEntries.repark(firstParked.tokenInPartition, retryRepark).changed.assert().isFalse()
        ledger.parked(cartSaga, ref)!!.fromVersion.assert().isEqualTo(1)
        CompensationComparison(executions, plan, { log }, { ledger }, 2).compare().passed.assert().isTrue()
    }

    @Test
    fun `earlier-version merge handles equal retry state with distinct failedAt, concurrent resolve, and concurrent park (#9386)`():
        Unit = runTest {
        importStreams()
        val base = NineXCompensationExample.execution(1)

        // Distinct failedAt with identical retry state: park() already holds the exact state, so no restate is needed.
        val distinctTime = InMemoryNineXCompensationSource(
            listOf(
                base.copy(id = "a", version = 3, executeAt = base.executeAt + 1_000),
                base.copy(id = "b", version = 1, executeAt = base.executeAt),
            ),
        )
        importer(from = distinctTime).importAll().assert().isEqualTo(CompensationProgress(2, 0, 0, 0, true))
        val afterDistinct = ledger.parked(cartSaga, ref)!!
        afterDistinct.fromVersion.assert().isEqualTo(1)
        afterDistinct.failedAt.assert().isEqualTo(base.executeAt + 1_001)
        afterDistinct.revision.assert().isEqualTo(1L)
        CompensationComparison(distinctTime, plan, { log }, { ledger }, 2).compare().passed.assert().isTrue()

        // Concurrent resolve right after park() merges an earlier version: import completes without failing.
        ledgerEntries.resolve(ledger.parked(cartSaga, ref)!!.token)
        val resolvingAfterPark = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
                ledger.replace(before, after).also { changed ->
                    val mergedToV1 = changed && before != null && after != null
                    if (mergedToV1 && after.fromVersion == 1) {
                        ledgerEntries.resolve(after.token)
                    }
                }
        }
        val pair = InMemoryNineXCompensationSource(
            listOf(base.copy(id = "c", version = 3), base.copy(id = "d", version = 1)),
        )
        CompensationImporter(
            pair,
            plan,
            { log },
            { resolvingAfterPark },
            InMemoryCheckpointRepository(checkpoints.load().copy(compensation = null)),
        ).importAll().assert().isEqualTo(CompensationProgress(2, 0, 0, 0, true))
        ledger.parked(cartSaga, ref).assert().isNull()

        // Concurrent park of an earlier version between parked() read and park(): returns ALREADY.
        val racingEarlier = object : FailureLedger by ledger {
            override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                row(subscription, ref)?.takeIf { it.parked }

            override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                ledger.row(subscription, ref).also {
                    if (it == null) {
                        ledgerEntries.park(
                            ParkedAggregate.of(subscription, ref, 0, 1, "concurrent", base.executeAt + 5),
                        )
                    }
                }
        }
        val laterOnly = InMemoryNineXCompensationSource(listOf(base.copy(id = "e", version = 3)))
        CompensationImporter(
            laterOnly,
            plan,
            { log },
            { racingEarlier },
            InMemoryCheckpointRepository(checkpoints.load().copy(compensation = null)),
        ).importAll().assert().isEqualTo(CompensationProgress(0, 1, 0, 0, true))
    }

    @Test
    fun `stale Restate does not overwrite a resolved and reparked entry at revision 0 (#9385)`(): Unit = runTest {
        importStreams()
        val first = NineXCompensationExample.execution(1)
        val executions = InMemoryNineXCompensationSource(listOf(first))
        importer(from = executions).importAll()
        val imported = ledger.parked(cartSaga, ref)!!
        imported.revision.assert().isEqualTo(0L)

        executions.update(retriedInNineX(first))
        val reparking = object : FailureLedger by ledger {
            override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                row(subscription, ref)?.takeIf { it.parked }

            override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                ledger.row(subscription, ref).also { read ->
                    if (read != null && read.parkingId == imported.parkingId) {
                        ledgerEntries.resolve(read.token)
                        ledgerEntries.park(
                            ParkedAggregate.of(
                                subscription,
                                ref,
                                read.partition,
                                2,
                                "V10 new failure",
                                imported.failedAt + 99,
                            ),
                        )
                    }
                }
        }
        CompensationImporter(executions, plan, { log }, { reparking }, checkpoints, ImportOptions(restart = true))
            .importAll().restated.assert().isEqualTo(0)
        ledger.parked(cartSaga, ref)!!.let {
            it.fromVersion.assert().isEqualTo(2)
            it.reason.assert().isEqualTo("V10 new failure")
            it.failedAt.assert().isEqualTo(imported.failedAt + 99)
            it.revision.assert().isEqualTo(0L)
        }
    }

    @Test
    fun `re-importing refuses to overwrite operator marks or V10 activity by default, and succeeds with explicit override (#8912)`():
        Unit = runTest {
        importStreams()
        importer().importAll().imported.assert().isEqualTo(3)

        // 1. Operator marks recoverable in V10 (orderState was UNRECOVERABLE in 9.x).
        ledgerEntries.markRecoverable(ledger.parked(orderState, ref)!!.token, Recoverable.RECOVERABLE).afterOrNull!!
        assertThrows<MigrationException> { importer(ImportOptions(restart = true)).importAll() }.message!!.assert()
            .contains(
                "Refusing to overwrite V10 failure ledger marks",
                ORDER_STATE,
                "operator marks modified in V10",
                MigrateData.OVERWRITE_COMPENSATION,
            )
        // Refusal left the operator's mark untouched; dry-run writes nothing; explicit override restores 9.x state.
        ledger.parked(orderState, ref)!!.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
        importer(ImportOptions(dryRun = true, restart = true)).importAll().done.assert().isTrue()
        importer(ImportOptions(restart = true, overwriteCompensation = true)).importAll().restated.assert().isEqualTo(1)
        ledger.parked(orderState, ref)!!.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)

        // 2. Operator applies a custom retry spec in V10.
        val customSpec = ParkedRetrySpec.of(20, 30.seconds, 15.seconds)
        ledgerEntries.applyRetrySpec(ledger.parked(cartSaga, ref)!!.token, customSpec).afterOrNull!!
        assertThrows<MigrationException> { importer(ImportOptions(restart = true)).importAll() }.message!!.assert()
            .contains(CART_SAGA, "operator marks modified in V10")
        ledger.parked(cartSaga, ref)!!.retrySpec.assert().isEqualTo(customSpec)
        importer(ImportOptions(restart = true, overwriteCompensation = true)).importAll().restated.assert().isEqualTo(1)

        // 3. Operator leaves a RETRY/SKIP request in V10.
        ledgerEntries.request(ledger.parked(cartSaga, ref)!!.token, LedgerRequest.SKIP).afterOrNull!!
        assertThrows<MigrationException> { importer(ImportOptions(restart = true)).importAll() }.message!!.assert()
            .contains(CART_SAGA, "carries an operator request (SKIP)")
        ledgerEntries.takeRequest(ledger.parked(cartSaga, ref)!!.tokenAsRead)

        // 4. A running V10 node schedules the entry (sets nextAttemptAt).
        ledgerEntries.schedule(ledger.parked(orderCreated, ref)!!.tokenAsRead, FAILED_AT + 500_000).afterOrNull!!
        assertThrows<MigrationException> { importer(ImportOptions(restart = true)).importAll() }.message!!.assert()
            .contains(ORDER_CREATED, "already scheduled by a running V10 node")

        // 5. A running V10 node starts a retry it leased (clears nextAttemptAt, increments retries above 9.x).
        val leased = FAILED_AT + 720_000
        ledgerEntries.claimRetry(ledger.parked(orderCreated, ref)!!.tokenAsRead, until = leased).afterOrNull!!
        ledgerEntries.countRetry(ledger.parked(orderCreated, ref)!!.token, leased, at = FAILED_AT + 600_000)
            .afterOrNull!!
        assertThrows<MigrationException> { importer(ImportOptions(restart = true)).importAll() }.message!!.assert()
            .contains(ORDER_CREATED, "was retried in V10")

        // 6. V10 parks its own entries (more than 5 findings verifies the summary truncation).
        (1..6).forEach { n ->
            ledgerEntries.park(
                ParkedAggregate.of(
                    cartSaga,
                    NineXExample.orderModel.type.ref(TENANT, "v10-own-$n"),
                    0,
                    1,
                    "V10OwnFailure: boom",
                    FAILED_AT,
                ),
            )
        }
        assertThrows<MigrationException> { importer(ImportOptions(restart = true)).importAll() }.message!!.assert()
            .contains("was parked or re-parked by V10", "and 2 more")
    }

    private companion object {
        /** When the example's executions failed. */
        const val FAILED_AT = 1_792_004_190_000L
    }
}
