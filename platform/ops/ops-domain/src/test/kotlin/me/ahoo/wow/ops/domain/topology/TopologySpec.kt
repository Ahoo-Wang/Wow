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

package me.ahoo.wow.ops.domain.topology

import me.ahoo.test.asserts.assert
import me.ahoo.wow.ops.api.topology.RemoveTopology
import me.ahoo.wow.ops.api.topology.SyncTopology
import me.ahoo.wow.ops.api.topology.TopologyAggregate
import me.ahoo.wow.ops.api.topology.TopologyCommand
import me.ahoo.wow.ops.api.topology.TopologyContext
import me.ahoo.wow.ops.api.topology.TopologyEvent
import me.ahoo.wow.ops.api.topology.TopologyPublished
import me.ahoo.wow.ops.api.topology.TopologyRemoved
import me.ahoo.wow.ops.api.topology.TopologySource
import me.ahoo.wow.ops.api.topology.TopologyStatus
import me.ahoo.wow.ops.api.topology.TopologySubscription
import me.ahoo.wow.ops.api.topology.TopologySynced
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

class TopologySpec {
    private fun topologySpec(id: String = CONTEXT_NAME, block: AggregateSpec<TopologyState>.() -> Unit) =
        aggregateSpec(topologyModel(), id = id, block = block)

    @Test
    fun `a sync creates the topology, ignores unchanged repeats, and updates when digest or version changes`() {
        val initial = syncCommand(digest = "sha256:aaa", version = "1.0.0", syncedAt = 100L)
        topologySpec {
            whenCommand(initial) {
                expectEvents(
                    TopologySynced(
                        service = initial.service,
                        version = initial.version,
                        digest = initial.digest,
                        syncedAt = initial.syncedAt,
                        context = initial.context,
                    ),
                )
                expectState {
                    service.assert().isEqualTo("eshop-ordering-service")
                    version.assert().isEqualTo("1.0.0")
                    digest.assert().isEqualTo("sha256:aaa")
                    status.assert().isEqualTo(TopologyStatus.ACTIVE)
                    syncedAt.assert().isEqualTo(100L)
                    context.assert().isEqualTo(CONTEXT)
                    removed.assert().isFalse()
                    removedReason.assert().isNull()
                }
            }
            // Another replica starting up with the same manifest changes nothing.
            whenCommand(initial.copy(syncedAt = 200L)) { expectUnchanged() }
            // A new version with updated digest appends a new event.
            val updated = initial.copy(version = "1.1.0", digest = "sha256:bbb", syncedAt = 300L)
            whenCommand(updated) {
                expectEvents(
                    TopologySynced(
                        service = updated.service,
                        version = updated.version,
                        digest = updated.digest,
                        syncedAt = updated.syncedAt,
                        context = updated.context,
                    ),
                )
                expectState {
                    version.assert().isEqualTo("1.1.0")
                    digest.assert().isEqualTo("sha256:bbb")
                    syncedAt.assert().isEqualTo(300L)
                }
            }
        }
    }

    @Test
    fun `a sync with mismatched context name or blank fields is rejected`() {
        topologySpec(id = "eshop-payment") {
            whenCommand(syncCommand()) {
                expectRejected(TopologyRejections.MISMATCHED) {
                    message.assert().contains("eshop-ordering", "eshop-payment")
                }
            }
        }
        topologySpec {
            whenCommand(syncCommand(service = " ")) { expectRejected(TopologyRejections.INVALID) }
            whenCommand(syncCommand(digest = " ")) { expectRejected(TopologyRejections.INVALID) }
            whenCommand(syncCommand(context = CONTEXT.copy(name = " "))) {
                expectRejected(TopologyRejections.INVALID)
            }
        }
    }

    @Test
    fun `removing marks the topology removed idempotently, and a subsequent sync restores it to active`() {
        val initial = syncCommand(digest = "sha256:aaa", syncedAt = 100L)
        topologySpec {
            whenCommand(initial) { expectState { removed.assert().isFalse() } }
            whenCommand(RemoveTopology("decommissioned")) {
                expectEvents(TopologyRemoved("decommissioned"))
                expectState {
                    removed.assert().isTrue()
                    status.assert().isEqualTo(TopologyStatus.REMOVED)
                    removedReason.assert().isEqualTo("decommissioned")
                }
            }
            // Removing again changes nothing.
            whenCommand(RemoveTopology("again")) { expectUnchanged() }
            // Syncing the same digest again restores the context to active.
            whenCommand(initial.copy(syncedAt = 500L)) {
                expectEvents(
                    TopologySynced(
                        service = initial.service,
                        version = initial.version,
                        digest = initial.digest,
                        syncedAt = 500L,
                        context = initial.context,
                    ),
                )
                expectState {
                    removed.assert().isFalse()
                    status.assert().isEqualTo(TopologyStatus.ACTIVE)
                    removedReason.assert().isNull()
                    syncedAt.assert().isEqualTo(500L)
                }
            }
        }
    }

    @Test
    fun `a stale sync with an older syncedAt cannot overwrite a newer topology while newer or equal syncedAt succeeds`() {
        val current = syncCommand(version = "2.0.0", digest = "sha256:bbb", syncedAt = 300L)
        topologySpec {
            whenCommand(current) { expectState { syncedAt.assert().isEqualTo(300L) } }
            // A late retry from an older sync must not overwrite the newer topology.
            val stale = syncCommand(version = "1.0.0", digest = "sha256:aaa", syncedAt = 100L)
            whenCommand(stale) {
                expectUnchanged()
                expectState {
                    version.assert().isEqualTo("2.0.0")
                    digest.assert().isEqualTo("sha256:bbb")
                    syncedAt.assert().isEqualTo(300L)
                }
            }
            // A sync at the exact same timestamp with a different digest/version still updates.
            val sameTimestamp = syncCommand(version = "2.0.1", digest = "sha256:ccc", syncedAt = 300L)
            whenCommand(sameTimestamp) {
                expectEvents(
                    TopologySynced(
                        service = sameTimestamp.service,
                        version = sameTimestamp.version,
                        digest = sameTimestamp.digest,
                        syncedAt = sameTimestamp.syncedAt,
                        context = sameTimestamp.context,
                    ),
                )
                expectState {
                    version.assert().isEqualTo("2.0.1")
                    digest.assert().isEqualTo("sha256:ccc")
                    syncedAt.assert().isEqualTo(300L)
                }
            }
            // A newer sync (such as a later rollback to 1.0.0) succeeds.
            val rollback = syncCommand(version = "1.0.0", digest = "sha256:aaa", syncedAt = 400L)
            whenCommand(rollback) {
                expectEvents(
                    TopologySynced(
                        service = rollback.service,
                        version = rollback.version,
                        digest = rollback.digest,
                        syncedAt = rollback.syncedAt,
                        context = rollback.context,
                    ),
                )
                expectState {
                    version.assert().isEqualTo("1.0.0")
                    digest.assert().isEqualTo("sha256:aaa")
                    syncedAt.assert().isEqualTo(400L)
                }
            }
        }
    }

    @Test
    fun `a stale sync with an older syncedAt cannot restore a removed topology`() {
        val current = syncCommand(version = "2.0.0", digest = "sha256:bbb", syncedAt = 400L)
        topologySpec {
            whenCommand(current) { expectState { removed.assert().isFalse() } }
            whenCommand(RemoveTopology("decommissioned")) {
                expectState { removed.assert().isTrue() }
            }
            whenCommand(syncCommand(version = "1.0.0", digest = "sha256:aaa", syncedAt = 300L)) {
                expectUnchanged()
                expectState {
                    removed.assert().isTrue()
                    syncedAt.assert().isEqualTo(400L)
                }
            }
            val restored = current.copy(syncedAt = 500L)
            whenCommand(restored) {
                expectEvents(
                    TopologySynced(
                        service = restored.service,
                        version = restored.version,
                        digest = restored.digest,
                        syncedAt = restored.syncedAt,
                        context = restored.context,
                    ),
                )
                expectState {
                    removed.assert().isFalse()
                    status.assert().isEqualTo(TopologyStatus.ACTIVE)
                    version.assert().isEqualTo("2.0.0")
                    digest.assert().isEqualTo("sha256:bbb")
                    syncedAt.assert().isEqualTo(500L)
                }
            }
        }
    }

    companion object {
        const val CONTEXT_NAME = "eshop-ordering"
        val CONTEXT = TopologyContext(
            name = CONTEXT_NAME,
            description = "The eShop ordering context",
            aggregates = listOf(
                TopologyAggregate(
                    name = "order",
                    description = "A buyer's order",
                    commands = listOf(
                        TopologyCommand(
                            name = "SubmitOrder",
                            creation = "required",
                            produces = listOf("OrderSubmitted"),
                        ),
                    ),
                    events = listOf(TopologyEvent(name = "OrderSubmitted", revision = 1)),
                    queries = listOf("snapshot", "events"),
                ),
            ),
            subscriptions = listOf(
                TopologySubscription(
                    name = "OrderProcessSaga.onOrderSubmitted",
                    kind = "saga",
                    processor = "OrderProcessSaga",
                    function = "onOrderSubmitted",
                    source = TopologySource(
                        context = CONTEXT_NAME,
                        aggregates = listOf("order"),
                        events = listOf("OrderSubmitted"),
                    ),
                    derives = listOf("eshop-inventory.stock.ReserveStock"),
                ),
            ),
            published = listOf(TopologyPublished("order", "wow.eshop-ordering.order.state")),
        )

        fun syncCommand(
            service: String = "eshop-ordering-service",
            version: String? = "1.0.0",
            digest: String = "sha256:aaa",
            syncedAt: Long = 100L,
            context: TopologyContext = CONTEXT,
        ) = SyncTopology(service, version, digest, syncedAt, context)
    }
}
