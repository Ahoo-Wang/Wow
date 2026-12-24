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
package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** How the commands of Manifests are named by their classes, on the aggregate a command is sent to. */
class CommandIndexTest {
    class Refresh

    private val schema = Manifest.schemaRef("peer.alpha.Refresh")
    private val defs =
        mapOf("peer.alpha.Refresh" to mapOf("type" to "object", CLASS_KEYWORD to Refresh::class.java.name))

    private fun aggregate(name: String, commands: List<CommandManifest>) =
        AggregateManifest(name, state = StateManifest(Manifest.schemaRef("audit.$name")), commands = commands)

    /** peer.alpha and peer.beta both decide [Refresh]; peer.gamma decides none. */
    private val index = CommandIndex(
        listOf(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "peer",
                        aggregates = listOf(
                            aggregate(
                                "alpha",
                                listOf(CommandManifest("Refresh", schema = Manifest.schemaRef("peer.alpha.Refresh")))
                            ),
                            aggregate(
                                "beta",
                                listOf(CommandManifest("Refresh", schema = Manifest.schemaRef("peer.beta.Refresh")))
                            ),
                            aggregate("gamma", emptyList()),
                        ),
                    ),
                ),
                defs = mapOf(
                    "peer.alpha.Refresh" to mapOf("type" to "object", CLASS_KEYWORD to Refresh::class.java.name),
                    "peer.beta.Refresh" to mapOf("type" to "object", CLASS_KEYWORD to Refresh::class.java.name),
                ),
            ),
        ),
    )

    @Test
    fun `a command class several aggregates decide is named on each of them`() {
        index.commandTypeOf("peer.alpha", Refresh::class.java).assert().isEqualTo("peer.alpha.Refresh")
        index.commandTypeOf("peer.beta", Refresh::class.java).assert().isEqualTo("peer.beta.Refresh")
        index.aggregatesOf(Manifest.schemaRef("peer.alpha.Refresh")).assert().containsExactly("peer.alpha", "peer.beta")
        index.aggregatesOfClass(Refresh::class.java.name).assert().containsExactly("peer.alpha", "peer.beta")
        index.classNameOf("peer.alpha.Refresh").assert().isEqualTo(Refresh::class.java.name)
    }

    @Test
    fun `a class's aggregates are in the order the Manifests list them, and the first names it alone`() {
        fun manifest(context: String, vararg aggregates: String) = Manifest(
            contexts = listOf(
                ContextManifest(
                    context,
                    aggregates = aggregates.map {
                        aggregate(
                            it,
                            listOf(CommandManifest("Refresh", schema = Manifest.schemaRef("$context.$it.Refresh")))
                        )
                    },
                ),
            ),
            defs = aggregates.associate {
                "$context.$it.Refresh" to mapOf("type" to "object", CLASS_KEYWORD to Refresh::class.java.name)
            },
        )
        val ordered = CommandIndex(listOf(manifest("peer", "zeta", "beta"), manifest("other", "alpha")))
        ordered.aggregatesOf(Manifest.schemaRef("peer.zeta.Refresh")).assert()
            .containsExactly("peer.zeta", "peer.beta", "other.alpha")
        ordered.aggregatesOfClass(
            Refresh::class.java.name
        ).assert().containsExactly("peer.zeta", "peer.beta", "other.alpha")
        ordered.commandTypeOfClass(Refresh::class.java.name).assert().isEqualTo("peer.zeta.Refresh")
        ordered.commandTypeOf("other.alpha", Refresh::class.java).assert().isEqualTo("other.alpha.Refresh")
        // A public Manifest without x-wow-class resolves aggregatesOf(schema) by the schema key itself.
        val stripped = CommandIndex(listOf(manifest("peer", "zeta", "beta").withoutClassNames()))
        stripped.aggregatesOf(Manifest.schemaRef("peer.zeta.Refresh")).assert().containsExactly("peer.zeta")
    }

    @Test
    fun `a command two Manifests list keeps the first one's schema, as it keeps its routes`() {
        fun manifest(schema: String, path: String): Manifest {
            val refresh = CommandManifest("Refresh", schema = schema, routes = listOf(RouteManifest("POST", path)))
            val peer = ContextManifest("peer", aggregates = listOf(aggregate("alpha", listOf(refresh))))
            return Manifest(contexts = listOf(peer), defs = defs)
        }
        val other = Manifest.schemaRef("other.Refresh")
        val both = CommandIndex(listOf(manifest(schema, "/first"), manifest(other, "/second")))
        both.schemaOf("peer.alpha.Refresh").assert().isEqualTo(schema)
        both.routeOf("peer.alpha.Refresh", byId = false)?.path.assert().isEqualTo("/first")
    }

    @Test
    fun `an aggregate that decides none of a class names no command of it`() {
        index.commandTypeOf("peer.gamma", Refresh::class.java).assert().isNull()
        index.commandTypeOf("peer.alpha", String::class.java).assert().isNull()
    }

    @Test
    fun `contextOf preserves dotted context names for domain and context system commands`() {
        val scheduled = CommandManifest("wow.schedule.Trigger", schema = schema, system = true)
        val refresh = CommandManifest("Refresh", schema = schema)
        val dotted = CommandIndex(
            listOf(
                Manifest(
                    contexts = listOf(
                        ContextManifest(
                            "acme.billing",
                            aggregates = listOf(aggregate("invoice", listOf(refresh))),
                            commands = listOf(scheduled),
                        ),
                    ),
                ),
            ),
        )
        dotted.contextOf("acme.billing.invoice.Refresh").assert().isEqualTo("acme.billing")
        dotted.contextOf("acme.billing.${SystemCommands.JOB_AGGREGATE}.wow.schedule.Trigger")
            .assert().isEqualTo("acme.billing")
        dotted.contextOf("unknown.agg.Cmd").assert().isNull()
    }

    class Renamed
    class Moved

    @Test
    fun `derivedNameOf picks the first alias qualified by target, or the full alias when dotted, or the wire name`() {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "peer",
                    aggregates = listOf(
                        aggregate(
                            "alpha",
                            listOf(
                                CommandManifest("Refresh", schema = schema),
                                CommandManifest(
                                    "Renamed",
                                    aliases = listOf("FirstOld", "SecondOld"),
                                    schema = Manifest.schemaRef("peer.alpha.Renamed"),
                                ),
                                CommandManifest(
                                    "Moved",
                                    aliases = listOf("legacy.old.Move", "EarlierMove"),
                                    schema = Manifest.schemaRef("peer.alpha.Moved"),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            defs = defs + mapOf(
                "peer.alpha.Renamed" to mapOf("type" to "object", CLASS_KEYWORD to Renamed::class.java.name),
                "peer.alpha.Moved" to mapOf("type" to "object", CLASS_KEYWORD to Moved::class.java.name),
            ),
        )
        val aliased = CommandIndex(listOf(manifest))
        aliased.derivedNameOf("peer.alpha", Refresh::class.java).assert().isEqualTo("peer.alpha.Refresh")
        aliased.derivedNameOf("peer.alpha", Renamed::class.java).assert().isEqualTo("peer.alpha.FirstOld")
        aliased.derivedNameOf("peer.alpha", Moved::class.java).assert().isEqualTo("legacy.old.Move")
        aliased.derivedNameOf("peer.beta", Renamed::class.java).assert().isNull()
        aliased.derivedNameOf("peer.alpha", String::class.java).assert().isNull()
    }
}
