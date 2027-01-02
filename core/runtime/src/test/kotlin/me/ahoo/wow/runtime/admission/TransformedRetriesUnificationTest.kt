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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test

/**
 * Regression tests for transformed-retry resolution under configured authorizers:
 * - Voided requests never commit on another partition (same-source, no-source, and foreign-source voids).
 * - Removed target command types still answer `COMMAND_UNKNOWN` to the rightful sender under an authorizer.
 * - An `UNDECIDED` stream on an earlier model never preempts a `SAME` match on a later model.
 */
class TransformedRetriesUnificationTest : TransformedRetryFixtures() {
    private val allowing = CommandAuthorizer { _, _ -> Authorization.Allowed }

    private fun sourced(id: String, source: String?): ServerCommandRequest {
        val (scope, causation) = Scope("alice", "home") to Causation("root-1", "checkout/t/alice@1")
        return request(id, caller = Caller(subject = "service:checkout", service = true))
            .copyWith(call = CallContext(id, TENANT, scope, causation, sourceAppendId = source), wait = null)
    }

    @Test
    fun `voided requests through a transformer never commit on another partition when an authorizer is configured`():
        Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        val b = beside("a", samePartition = false)
        val gateway = gateway(log, authorizer = allowing)
        gateway.opened("a")
        gateway.opened(b)
        decided.clear()

        // 1. No-source void: stays COMMAND_REQUEST_VOIDED on both target-in-other-partition and rejection.
        log.voidRequest(ref("a"), "r-void-none", null)
        listOf(toEdit(b), rejecting).forEach {
            finding = it
            val res = gateway.execute(request("r-void-none"))
            res.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            res.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        }

        // 2. Same-source void: stays COMMAND_REQUEST_VOIDED on both target-in-other-partition and rejection.
        log.voidRequest(ref("a"), "wow:void-same", STORED)
        listOf(toEdit(b), rejecting).forEach {
            finding = it
            val res = gateway.execute(sourced("wow:void-same", STORED))
            res.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            res.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        }

        // 3. Foreign-source void: withheld (refuseWithheld on target, transformer rejection on reject), zero commits!
        log.voidRequest(ref("a"), "wow:void-foreign", STORED)
        finding = toEdit(b)
        val targetWithheld = gateway.execute(sourced("wow:void-foreign", SENT))
        targetWithheld.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        targetWithheld.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
        targetWithheld.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        targetWithheld.error!!.message.assert().doesNotContain(STORED)

        finding = rejecting
        val rejectWithheld = gateway.execute(sourced("wow:void-foreign", SENT))
        rejectWithheld.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        rejectWithheld.error!!.code.assert().isEqualTo("$CONTEXT.account.no-such-name")
        rejectWithheld.error!!.message.assert().doesNotContain(STORED)

        log.versionOf(b).assert().isEqualTo(1)
        decided.assert().isEmpty()
    }

    @Test
    fun `removed target command still answers command-unknown to rightful sender when an authorizer is configured`():
        Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        gateway(log).opened("a")
        finding = toEdit("a")
        succeeded(gateway(log).execute(request()))
        val removed = object : EventLog by log {
            override suspend fun findByRequestId(
                type: AggregateType,
                tenantId: String,
                requestId: String,
            ): RequestLookup? = (log.findByRequestId(type, tenantId, requestId) as? EventStreamRecord)
                ?.copyWith(commandType = "$CONTEXT.account.Gone")
        }
        val secured = gateway(log, removed, authorizer = allowing)
        finding = rejecting

        // Stranger out of scope learns nothing; rightful sender still receives FAILED COMMAND_UNKNOWN.
        secured.execute(request(caller = bob)).error!!.code.assert().isEqualTo("$CONTEXT.account.no-such-name")
        val unknown = secured.execute(request())
        unknown.status.assert().isEqualTo(CommandResult.Status.FAILED)
        unknown.error!!.code.assert().isEqualTo(ResultCodes.UNKNOWN)
        unknown.error!!.message.assert().doesNotContain("Gone")
    }

    @Test
    fun `an undecided foreign-source stream on an earlier model does not preempt an exact match on a later model`():
        Unit = runBlocking {
        val log = InMemoryEventLog(PARTITIONS)
        // Model 1 (account, checked first because it is the input's type) holds an UNDECIDED renamed input under SENT.
        log.append(
            EventStreamRecord(
                ref = ref("a"),
                version = 1,
                commandId = "c-other",
                requestId = "wow:dual-model",
                commandType = "$CONTEXT.account.Edit",
                commitTime = 1L,
                events = listOf(EventRecord("$CONTEXT.account.Edited", 1, "{}")),
                scope = Scope("alice", "home"),
                headers = mapOf(CommandTransformer.TRANSFORMED_FROM to "$CONTEXT.account.FutureRenamedPut"),
                appendId = "a-other",
                sourceAppendId = SENT,
            ),
            null,
        )
        // Model 2 (ledger, checked second) holds the exact input Put under STORED.
        finding = { CommandTarget(post, Post("savings"), "l-1", it.headers) }
        val exact = succeeded(gateway(log).execute(sourced("wow:dual-model", STORED)))

        finding = rejecting
        gateway(log).execute(sourced("wow:dual-model", STORED)).assertDuplicateOf(exact)
    }

    private companion object {
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
