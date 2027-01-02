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

package me.ahoo.wow.ops.domain

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.ops.api.OpsContext
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/**
 * What the compiler generated for the ops domain: the `parked` and `topology` aggregates in the context `ops`, whose
 * commands the services' runtimes send by name, and the saga that sends an operator's actions back.
 */
class OpsDomainModelProviderTest {
    private val provider = ModelProvider.load().single()

    @Test
    fun `the binding index should build the parked and topology models of the ops context`() {
        provider.context.assert().isEqualTo(Ledger.OPS_CONTEXT)
        val models = provider.models(Dependencies.of())
        models.map { it.type.toString() }.assert().containsExactly("ops.parked", "ops.topology")
        val parked = models.single { it.type.name == Ledger.PARKED }
        parked.findCommandType("ops.parked.${Ledger.RECORD_PARKED}").assert().isNotNull()
        parked.findCommandType("ops.parked.${Ledger.RECORD_RESOLVED}").assert().isNotNull()
        val topology = models.single { it.type.name == OpsContext.TOPOLOGY }
        topology.findCommandType("ops.topology.SyncTopology").assert().isNotNull()
        topology.findCommandType("ops.topology.RemoveTopology").assert().isNotNull()
        provider.processors(
            Dependencies.of()
        ).map { it.name }.assert().containsExactly("ParkedOperationSaga.onParkedChanged")
    }

    @Test
    fun `the fragment should name the records' commands and the members the runtime sends`() {
        val tree = checkNotNull(javaClass.classLoader.getResourceAsStream(provider.fragment))
            .use { JsonMapper.builder().build().readValue(it, Map::class.java) }
        val context = ManifestTree.read(tree, ManifestTree.ReadMode.Strict).contexts.single()
        context.published.assert().isEmpty()
        val aggregates = context.aggregates
        val parked = aggregates.single { it.name == Ledger.PARKED }
        parked.commands.map { it.name }.assert().contains(
            Ledger.RECORD_PARKED,
            Ledger.RECORD_RESOLVED,
            "Retry",
            "Skip"
        )
        val topology = aggregates.single { it.name == OpsContext.TOPOLOGY }
        topology.commands.map { it.name }.assert().contains("SyncTopology", "RemoveTopology")
        me.ahoo.wow.ops.api.parked.RecordParked::class.java.declaredFields.map { it.name }.assert().contains(
            Ledger.ENTRY
        )
        me.ahoo.wow.ops.api.parked.RecordResolved::class.java.declaredFields.map { it.name }
            .assert().contains(Ledger.RESOLUTION)
    }
}
