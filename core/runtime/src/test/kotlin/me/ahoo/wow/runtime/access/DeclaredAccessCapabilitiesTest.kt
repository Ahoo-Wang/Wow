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

package me.ahoo.wow.runtime.access

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.EventLog
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Any aggregate type declaring access attributes must be refused at startup when its event log lacks [AccessWalks]
 * (and therefore [me.ahoo.wow.spi.access.AccessStamps]), even when its `events` model is not served by a known store
 * (`EventsSources.NONE`).
 */
class DeclaredAccessCapabilitiesTest {
    class Document(val id: String) {
        var department: String? = null
    }

    data class Move(val department: String)
    data class Moved(val department: String)

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)

    private val documentModel = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, cmd -> Decision.events(Moved(cmd.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department }
    }

    @Test
    fun `type declaring access attributes is refused on a log without AccessWalks even when events are not served`() {
        val inner = InMemoryBackends(partitions = 1)
        val outside = BackendFactory { context ->
            val wow = inner.backends(context)
            wow.copyWith(
                log = object : EventLog by (wow.log as InMemoryEventLog) {
                    override val accessWalks: AccessWalks? get() = null
                },
            )
        }
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "office",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "document",
                            state = StateManifest(Manifest.schemaRef("office.Document")),
                            commands = listOf(
                                CommandManifest("Move", schema = Manifest.schemaRef("Move"), creation = Creation.ALLOWED),
                            ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle("office", "document", it) },
                            events = listOf(EventManifest("Moved", schema = Manifest.schemaRef("Moved"))),
                            access = listOf(AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING)),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "office.Document" to mapOf("type" to "object"),
                "Move" to mapOf("type" to "object"),
                "Moved" to mapOf("type" to "object"),
            ),
        )

        assertThrows<IllegalStateException> {
            ServiceNode(
                "office-service",
                "node-1",
                "node-1.internal:9090",
                listOf(documentModel),
                manifest,
                outside,
                LoopbackClusterChannel(),
                options = fastNodeOptions(),
                eventsSources = EventsSources.NONE,
            )
        }.message.assert().contains("office.document", "default", "AccessWalks")
    }
}
