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

package me.ahoo.wow.kernel

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #11246: after Release 2 renames `PutItem` to `StoreItem` with `@Alias("PutItem")` and commits under
 * `shop.cart.StoreItem`, Release 1 (which knows only `PutItem`) cannot decide whether the retry is of the same
 * command: it must answer [CommandOutcome.Unknown] / throw [RetryCheckUnknownException] rather than returning a final
 * `request-id-reused` rejection, while keeping `not-found` for unauthorized callers and `request-id-reused` for known
 * different commands or other aggregates.
 */
class KernelAliasRenameRetryTest {
    data class PutItem(val sku: String)
    data class StoreItem(val sku: String)
    data class RemoveItem(val sku: String)
    data class ItemStored(val sku: String)

    class Cart

    private val release1 = aggregate<Cart>("shop", "cart") {
        initial { Cart() }
        decide<PutItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemStored(body.sku)) }
        decide<RemoveItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemStored(body.sku)) }
        evolve<ItemStored> { }
    }

    private val release2 = aggregate<Cart>("shop", "cart") {
        initial { Cart() }
        decide<StoreItem>(Creation.ALLOWED) { _, body ->
            if (body.sku == "reject-me") {
                Decision.reject("empty", "Rejected.", listOf(ItemStored(body.sku)))
            } else {
                Decision.events(ItemStored(body.sku))
            }
        }
        alias<StoreItem>("PutItem")
        decide<RemoveItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemStored(body.sku)) }
        evolve<ItemStored> { }
    }

    private val ref = release1.type.ref("t", "cart-1")
    private val otherRef = release1.type.ref("t", "cart-2")
    private val alice = Scope("alice")
    private val bob = Scope("bob")

    @Test
    fun `release 1 answers unknown for a commit written by release 2 under a renamed command across all lookup paths`():
        Unit = runBlocking {
        // 1) Lookup before deciding (recentRequests = 0) and request-key collision on pure decide (default recentRequests).
        for (recentRequests in listOf(0, KernelOptions().recentRequests)) {
            val log = InMemoryEventLog(partitions = 4)
            val node2 = Kernel(log, options = KernelOptions(recentRequests = recentRequests))
            val node1 = Kernel(log, options = KernelOptions(recentRequests = recentRequests))
            val committed = node2.execute(
                release2,
                Command("c-1", "r-1", ref, StoreItem("secret-sku"), scope = alice),
            ) as CommandOutcome.Committed
            committed.stream.commandType.assert().isEqualTo("shop.cart.StoreItem")

            // Release 1 retrying PutItem with the same requestId: must be Unknown, never final request-id-reused.
            val outcome = node1.execute(
                release1,
                Command("c-2", "r-1", ref, PutItem("secret-sku"), scope = alice),
            )
            outcome.assert()
                .describedAs("recentRequests=$recentRequests")
                .isInstanceOf(CommandOutcome.Unknown::class.java)
            // No body values in the cause message (principles line 79).
            (outcome as CommandOutcome.Unknown).cause.message.orEmpty().assert()
                .contains("shop.cart.PutItem", "shop.cart.StoreItem")
                .doesNotContain("secret-sku")

            // Release 2 retrying PutItem-equivalent StoreItem gets AlreadyCommitted.
            node2.execute(release2, Command("c-3", "r-1", ref, StoreItem("secret-sku"), scope = alice))
                .assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)

            // Guard: unauthorized caller still gets AGGREGATE_NOT_FOUND (no oracle).
            val denied = node1.execute(
                release1,
                Command("c-4", "r-1", ref, PutItem("secret-sku"), scope = bob),
            ) as CommandOutcome.Rejected
            denied.rejection.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)

            // Guard: another aggregate still gets COMMAND_REQUEST_ID_REUSED even when recorded type is unknown.
            val otherAgg = node1.execute(
                release1,
                Command("c-5", "r-1", otherRef, PutItem("secret-sku"), scope = alice),
            ) as CommandOutcome.Rejected
            otherAgg.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)

            // Guard: two known different commands on release 1 still get COMMAND_REQUEST_ID_REUSED.
            node1.execute(release1, Command("c-6", "r-known", ref, PutItem("a"), scope = alice))
            val knownOther = node1.execute(
                release1,
                Command("c-7", "r-known", ref, RemoveItem("a"), scope = alice),
            ) as CommandOutcome.Rejected
            knownOther.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
        }
    }

    @Test
    fun `release 1 throws RetryCheckUnknownException in Kernel retries for unknown recorded command type`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val node2 = Kernel(log)
            val node1 = Kernel(log)
            val stream = (
                node2.execute(
                    release2,
                    Command("c-1", "r-1", ref, StoreItem("apple"), scope = alice),
                ) as CommandOutcome.Committed
                ).stream

            assertThrows<RetryCheckUnknownException> {
                node1.retries(release1, Command("c-2", "r-1", ref, PutItem("apple"), scope = alice), stream)
            }
            // Guard: unauthorized caller still returns false (never leaks Unknown).
            node1.retries(release1, Command("c-3", "r-1", ref, PutItem("apple"), scope = bob), stream)
                .assert().isFalse()
            // Guard: another aggregate still returns false.
            node1.retries(release1, Command("c-4", "r-1", otherRef, PutItem("apple"), scope = alice), stream)
                .assert().isFalse()
        }

    @Test
    fun `release 1 answers unknown for a recorded rejection written by release 2 and on recent-request hit`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val node2 = Kernel(log)
            val node1 = Kernel(log)
            // Seed aggregate so rejection with events commits at version 2.
            node2.execute(release2, Command("c-0", "r-0", ref, StoreItem("seed"), scope = alice))
            val rejectedCommit = node2.execute(
                release2,
                Command("c-1", "r-rej", ref, StoreItem("reject-me"), scope = alice),
            ) as CommandOutcome.Committed
            rejectedCommit.rejection!!.code.assert().isEqualTo("shop.cart.empty")

            // Prime node1's cache by executing a known command so node1's recentRequests ring holds r-rej.
            node1.execute(release1, Command("c-2", "r-warm", ref, RemoveItem("warm"), scope = alice))
            val outcome = node1.execute(
                release1,
                Command("c-3", "r-rej", ref, PutItem("reject-me"), scope = alice),
            )
            outcome.assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            val stored = log.findByRequestId(ref, "r-rej") as EventStreamRecord
            stored.commandType.assert().isEqualTo("shop.cart.StoreItem")
        }

    @Test
    fun `failing decide suppresses its own failure on UndecidedRetryException, and access policy denial stays not-found`():
        Unit = runBlocking {
        class DecideExploded : RuntimeException("decide exploded")
        val decideFailure = DecideExploded()
        val failingRelease1 = aggregate<Cart>("shop", "cart") {
            initial { Cart() }
            decide<PutItem>(Creation.ALLOWED) { _, _ -> throw decideFailure }
            evolve<ItemStored> { }
        }
        val log = InMemoryEventLog(partitions = 1)
        val writer = Kernel(log, options = KernelOptions(recentRequests = 2))
        writer.execute(release2, Command("c-1", "r-fail", ref, StoreItem("secret"), scope = alice))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // Push r-fail out of the recentRequests ring so failingRelease1 reaches decide() and fails into failedDuplicate.
        repeat(3) { i ->
            writer.execute(release2, Command("c-pad-$i", "r-pad-$i", ref, StoreItem("pad-$i"), scope = alice))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }

        val outcome = Kernel(log, options = KernelOptions(recentRequests = 2)).execute(
            failingRelease1,
            Command("c-2", "r-fail", ref, PutItem("secret"), scope = alice),
        ) as CommandOutcome.Unknown
        outcome.cause.assert().isInstanceOf(UndecidedRetryException::class.java)
        val suppressed = outcome.cause.suppressed.single()
        suppressed.assert().isInstanceOf(DecideExploded::class.java)
        suppressed.message.assert().isEqualTo("decide exploded")

        // Access policy denying alice on the aggregate must still answer AGGREGATE_NOT_FOUND before comparing names.
        val dept = AccessAttribute.single<Cart, String>("dept", String::class.java)
        val governedRelease1 = aggregate<Cart>("shop", "cart") {
            initial { Cart() }
            decide<PutItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemStored(body.sku)) }
            evolve<ItemStored> { }
            access(dept) { "sales" }
        }
        val denyPolicy = accessPolicy(Cart::class.java) {
            read { dept eq "finance" }
            write { dept eq "finance" }
        }
        val denied = Kernel(
            log,
            policies = WritePolicies.of(listOf(denyPolicy), listOf(governedRelease1)),
        ).execute(
            governedRelease1,
            Command(
                "c-3",
                "r-fail",
                ref,
                PutItem("secret"),
                scope = alice,
                caller = Caller.of(tenantId = "t", subject = "alice"),
            ),
        ) as CommandOutcome.Rejected
        denied.rejection.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }
}
