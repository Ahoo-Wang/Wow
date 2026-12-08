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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestConflictException
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestMerger
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.Account
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.runtime.cluster.Deposited
import me.ahoo.wow.runtime.cluster.LIFECYCLE_BODIES
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * #8549: no name Wow builds for its own structures collides with a user aggregate name, and every name Wow reserves
 * is refused at build time, never at node start.
 */
class ReservedAggregateNamesTest {
    private fun fragment(aggregateName: String): Manifest = Manifest(
        service = ServiceInfo(NODE_SERVICE),
        contexts = listOf(
            ContextManifest(
                name = BANK,
                aggregates = listOf(
                    AggregateManifest(
                        name = aggregateName,
                        state = StateManifest(Manifest.schemaRef(Account::class.java.name)),
                        snapshot = SnapshotManifest(enabled = true),
                        commands = listOf(
                            CommandManifest(
                                name = "Deposit",
                                schema = Manifest.schemaRef(Deposit::class.java.name),
                                routes = CommandRoutes.of(BANK, aggregateName, "Deposit", Creation.ALLOWED),
                                creation = Creation.ALLOWED,
                            ),
                        ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(BANK, aggregateName, it) },
                        events = listOf(
                            EventManifest(
                                name = "Deposited",
                                schema = Manifest.schemaRef(Deposited::class.java.name),
                            ),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            Account::class.java.name to mapOf("type" to "object"),
            Deposit::class.java.name to mapOf("type" to "object"),
            Deposited::class.java.name to mapOf("type" to "object"),
        ) + LIFECYCLE_BODIES,
    )

    @ParameterizedTest
    @ValueSource(strings = ["partition", "Partition"])
    fun `an aggregate named partition builds, merges, and runs beside built-in schedule and snapshot aggregates`(
        name: String,
    ): Unit = runBlocking {
        val manifest = ManifestMerger.merge(
            listOf(ManifestFragment("a.json", fragment(name))),
            ServiceInfo(NODE_SERVICE),
        )
        val model = aggregate<Account>(BANK, name) {
            initial { Account() }
            decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
            evolve<Deposited> { balance += it.amount }
        }
        val backends = InMemoryBackends()
        val node = ServiceNode(
            NODE_SERVICE,
            "node-1",
            "node-1.internal:9090",
            listOf(model),
            manifest,
            backends,
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
        )
        node.start()
        try {
            node.registry.find(AggregateType(BANK, name)).assert().isNotNull()
            node.registry.find(ScheduleJobs.typeOf(BANK)).assert().isNotNull()
            node.registry.find(SnapshotRebuilds.typeOf(BANK)).assert().isNotNull()

            val result = node.gateway.send(
                ServerCommandRequest(
                    context = BANK,
                    aggregate = name,
                    command = "Deposit",
                    aggregateId = "p-1",
                    body = CommandBody.Value(Deposit(42)),
                    caller = Caller("tenant"),
                    wait = WaitPlan.SNAPSHOT,
                ),
            ).last()
            result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val stored = backends.backends(BANK).primarySnapshots!!.load(AggregateType(BANK, name).ref("tenant", "p-1"))
            stored.assert().isNotNull()
            stored!!.version.assert().isEqualTo(1)
        } finally {
            node.stop()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["schedule", "Schedule", "snapshot", "Snapshot"])
    fun `reserved built-in aggregate names are refused at build time, never reaching node start`(name: String) {
        val canonical = name.lowercase()
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment(name))), ServiceInfo(NODE_SERVICE))
        }.conflicts.single().assert().contains("takes the reserved name \"$canonical\"")

        assertThrows<IllegalArgumentException> {
            aggregate<Account>(BANK, name) {
                initial { Account() }
                decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
                evolve<Deposited> { balance += it.amount }
            }
        }.message.assert().contains("takes the reserved name \"$canonical\"")
    }

    private companion object {
        const val BANK = "bank"
    }
}
