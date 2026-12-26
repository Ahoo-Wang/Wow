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

package me.ahoo.wow.http.matrix.corpus

import me.ahoo.wow.http.matrix.shapes.fragmentOf
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.ManifestJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

/** What the build completed of a fragment: its [manifest], and what it was told of but did not refuse ([warnings]). */
internal class Completion(val manifest: Manifest, val warnings: List<String>)

/** An instance of a case's root class: the JSON it was read from ([given]) and the object ([value]). */
internal class CorpusInstance(val given: ObjectNode, val value: Any, val isSparse: Boolean)

/** A selected case the build accepted, with its [instances]: the full one, then the sparse one where it has one. */
internal class AcceptedCase(
    val case: CorpusCase,
    val completion: Completion,
    val type: Class<*>,
    val instances: List<CorpusInstance>,
) {
    val manifest: Manifest get() = completion.manifest

    val leaves: List<Leaf> = leavesOf(case)

    /** The instance that holds every sentinel. */
    val full: CorpusInstance get() = instances.first()

    val isCommand: Boolean get() = case.kind == Kind.WRITE_ONLY

    /** The schema of the case's root class: its command's, or its state's. */
    val schema: String
        get() = manifest.contexts.single().aggregates.single().let { aggregate ->
            if (isCommand) aggregate.commands.single().schema else aggregate.state.schema
        }

    /** Every schema in [manifest] that describes the case's root class (both state and event for `SENSITIVE`). */
    val schemas: List<String>
        get() = manifest.contexts.single().aggregates.single().let { aggregate ->
            if (isCommand) {
                listOf(aggregate.commands.single().schema)
            } else {
                listOf(aggregate.state.schema, aggregate.events.single().schema).distinct()
            }
        }
}

/**
 * The build's completion of the generated classes, each case and each refused shape in a fragment of its own, so that
 * what stops one hides no other.
 */
internal object CorpusManifest {
    /** The name of the aggregate's one command, in a case that has one. */
    const val COMMAND = "Submit"

    private const val PLAIN = CorpusCompilation.PLAIN_CLASS
    private const val TOOLS_CLASS = "me.ahoo.wow.manifest.tools.ManifestTools"

    /** The outcome of each case, by its number: a refusal is kept too. */
    private val outcomes = ConcurrentHashMap<Int, Result<AcceptedCase>>()

    /** [case] as the build accepted it; what it refused it for, else. */
    fun accepted(case: CorpusCase): AcceptedCase =
        outcomes.computeIfAbsent(case.number) { runCatching { accept(case) } }.getOrThrow()

    /** Completes the fragment of [refusal], which the build refuses with an exception. */
    fun complete(refusal: Refusal): Completion {
        val root = refusal.rootClass
        return when (refusal.payload) {
            Refused.STATE -> complete(fragmentOf(state = root, event = PLAIN, defs = emptyMap()))
            Refused.EVENT -> complete(fragmentOf(state = PLAIN, event = root, defs = emptyMap()))
            Refused.COMMAND -> complete(commandFragmentOf(root))
        }
    }

    private fun accept(case: CorpusCase): AcceptedCase {
        val root = "${case.packageName}.${Names.ROOT}"
        val fragment = when (case.kind) {
            Kind.SENSITIVE -> fragmentOf(state = root, event = root, defs = emptyMap())
            Kind.WRITE_ONLY -> commandFragmentOf(root)
        }
        val completion = complete(fragment)
        val type = Class.forName(root, true, CorpusCompilation.loader())
        val instances = listOf(false, true).filter { sparse -> !sparse || case.isSparse }.map { sparse ->
            val given = CorpusJson.of(case, sparse)
            CorpusInstance(given, WowJson.mapper.readValue(WowJson.mapper.writeValueAsString(given), type), sparse)
        }
        return AcceptedCase(case, completion, type, instances)
    }

    /** The fragment of an aggregate of plain payloads with a command of the class [command]. */
    private fun commandFragmentOf(command: String): Manifest {
        val fragment = fragmentOf(state = PLAIN, event = PLAIN, defs = emptyMap())
        val submit = CommandManifest(COMMAND, schema = Manifest.schemaRef(command))
        return fragment.copyWith(
            contexts = fragment.contexts.map { context ->
                context.copyWith(aggregates = context.aggregates.map { it.copyWith(commands = listOf(submit)) })
            },
        )
    }

    /** `ManifestTools.completeFragment`, of the tools that stand beside the generated classes in their loader. */
    private fun complete(fragment: Manifest): Completion {
        val input = Files.createTempFile("corpus-fragment", ".json").toFile()
        val output = Files.createTempFile("corpus-completed", ".json").toFile()
        val warnings = mutableListOf<String>()
        try {
            ManifestJson.write(fragment, input)
            val tools = Class.forName(TOOLS_CLASS, true, CorpusCompilation.loader())
            val complete = tools.getMethod(
                "completeFragment",
                File::class.java,
                File::class.java,
                Map::class.java,
                Consumer::class.java,
            )
            complete.invoke(null, input, output, emptyMap<String, String>(), Consumer<String> { warnings += it })
            return Completion(ManifestJson.read(output), warnings)
        } catch (refused: InvocationTargetException) {
            throw refused.targetException
        } finally {
            input.delete()
            output.delete()
        }
    }
}
