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

package me.ahoo.wow.runtime.manifest

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.ClassPathContracts
import me.ahoo.wow.manifest.ContractClasses
import me.ahoo.wow.manifest.ContractException
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestAssembly
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.read.PayloadSchemaReader
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper

/**
 * Assembles a service's Manifest when it starts: finds its modules' fragments through their
 * [ModelProvider]s, the binding index ([ModelProvider.fragment]), reads each from [classLoader], and assembles them
 * as the build does ([ManifestAssembly]), naming the service, with the peer contracts on [classLoader].
 *
 * Startup fails with every problem listed: a [ManifestLoadException] for the fragments that are missing or do not
 * read as a Manifest, a [ContractException] for a peer contract of a context whose classes the class path holds only
 * some of ([ContractClasses]), else the merger's [me.ahoo.wow.manifest.ManifestConflictException] for the conflicts
 * between them. A fragment that refers to a schema it does not hold ([Manifest.danglingSchemaRefs], a schema's own
 * `$ref` included) fails it too, a [ManifestLoadException] naming each such fragment and its references, listed with
 * the fragments that do not read. The build holds each fragment on the class path to the same check before it merges
 * them, so a service this version builds holds none; one it did not write (hand-written, or edited after the build)
 * or one an earlier version of the plugin completed can still be on the class path. The assembly adds no reference
 * and keeps the schema of each one its members make, and of each one those schemas make, so once no fragment's
 * reference dangles, every schema the Manifest's members reach is held, and the assembled Manifest is not checked
 * again. The peer contracts are not held to it: a contract may list a command without its definition, and a
 * scheduled command of such a type is masked whole.
 *
 * A fragment whose references all hold is held to what the read side compiles too (#7725). What a node's start
 * compiles of its own payloads, in four parts:
 *
 * - **the floor, every node's start** (here, naming the fragment): what the fragment alone decides of each own state's
 *   and event body's masks, every custom mask strategy taken as registered, no alias, deprecation or index read;
 * - **every host**, reads on or off: each own payload's masks, with the application's mask strategies;
 * - **a host with reads on**: the snapshot and `events` models its query gateways compile, over the in-memory
 *   storage's facts;
 * - **still met after the start**: a real storage's own facts, at the first query (or at the start where the backend
 *   manages its indexes), and a stored value a mask cannot walk, at its read.
 *
 * Every fragment read at startup ([read]) is also held to the closed schema dialect ([ManifestTree.read] with
 * [ManifestTree.ReadMode.Strict]) across all `$defs` and inline route schemas, commands included (#10490); peer contracts warn
 * on unknown `x-wow-*` keywords, enum values, or members while refusing plain out-of-dialect keywords and wrong types.
 *
 * Here each own state and event body is asked of [readers] (the read side's compile of a payload's masks); one a reader
 * refuses is a [ManifestLoadException] line naming the fragment, the payload and the read side's reason, which names
 * the place, listed with the others; a reader that fails otherwise than by a refusal fails the start as itself, after
 * every fragment is asked, naming the fragment and the payload, the others' problems listed with it. A command is not
 * asked of [readers]: its schema still passes the closed dialect check on read, while a stored scheduled command whose
 * schema the read side does not compile (e.g. from a peer contract on a newer minor) is answered `null`, and its
 * schedule still fires. The build refuses most such shapes in what it completes, not all (a query annotation's pattern,
 * scale or currency it writes unchecked, #7765), so a fragment it wrote may be refused here too. [readers] are by
 * default the readers on [classLoader]: the query side's, where the node has one; a node without one has no read side,
 * and its start asks nothing.
 */
@InternalWowApi
class ManifestLoader(
    private val classLoader: ClassLoader = Thread.currentThread().contextClassLoader,
    private val mapper: JsonMapper = JsonMapper.builder().build(),
    private val readers: List<PayloadSchemaReader> = PayloadSchemaReader.load(classLoader),
) {
    /** The Manifest of [service], merged from the fragments of [providers] (by default, those on [classLoader]). */
    fun load(service: ServiceInfo, providers: List<ModelProvider> = ModelProvider.load(classLoader)): Manifest {
        val problems = mutableListOf<String>()
        val fragments = providers.map { it.fragment }.distinct().mapNotNull { source ->
            try {
                read(source)
            } catch (failure: ManifestLoadException) {
                problems += failure.problems
                null
            }
        }
        var defect: IllegalStateException? = null
        fragments.forEach { fragment ->
            val unread = dangling(fragment)?.let { Unread(listOf(it), null) } ?: unread(fragment)
            problems += unread.refusals
            defect = defect ?: unread.defect
        }
        refuse(problems, defect)
        val contracts = ClassPathContracts.load(
            classLoader,
            ManifestTree.ReadMode.Lenient { manifestLogger.warn { it } },
        ) {
            mapper.readValue(it, Map::class.java)
        }
        // A context of whose classes the class path holds only some is a contract of another version than its types:
        // fail, naming both. One of whose classes it holds none is addressed by JSON.
        val locate = ContractClasses.locator(classLoader)
        val drifted = contracts.flatMap { ContractClasses.problems(it, locate) }
        if (drifted.isNotEmpty()) {
            throw ContractException(drifted)
        }
        return ManifestAssembly.assemble(
            fragments,
            service,
            contracts.map { it.manifest },
            SystemCommandGroups.SENT_BY_A_SAGA.namesByClass,
            locate,
        )
    }

    /** The problem of [fragment] when it refers to schemas it does not hold; null when it holds every one. */
    private fun dangling(fragment: ManifestFragment): String? =
        fragment.manifest.danglingSchemaRefs.takeIf { it.isNotEmpty() }?.let { references ->
            "fragment ${fragment.source} refers to schemas it does not hold: ${references.joinToString()}; generate " +
                "the fragment with the Wow Gradle plugin, which writes every schema it names, or give it these schemas"
        }

    /**
     * Fails the start on what the fragments hold: a read side's [defect] as itself, after every fragment is asked, the
     * [problems] met beside it listed; else the [problems], each a line of a [ManifestLoadException].
     */
    private fun refuse(problems: List<String>, defect: IllegalStateException?) {
        defect?.let { failed ->
            val besides = if (problems.isEmpty()) "" else "\n" + ManifestLoadException(problems).message
            throw IllegalStateException(failed.message + besides, failed.cause)
        }
        if (problems.isNotEmpty()) {
            throw ManifestLoadException(problems)
        }
    }

    /** What the read side said of a fragment's payloads: its [refusals], and the first failure that is no refusal. */
    private class Unread(val refusals: List<String>, val defect: IllegalStateException?)

    /**
     * What the read side ([readers]) says of [fragment]'s states and events' bodies: a problem for each it refuses,
     * naming the fragment, the payload, its schema and the read side's reason; and the first failure of a reader that
     * is no refusal, naming the fragment and the payload, the failure as its cause, every other payload still asked.
     */
    @Suppress("TooGenericExceptionCaught") // A reader's defect, whatever its type, fails the start as itself.
    private fun unread(fragment: ManifestFragment): Unread {
        val refusals = mutableListOf<String>()
        var defect: IllegalStateException? = null
        fragment.manifest.contexts.forEach { context ->
            context.aggregates.flatMap { aggregate ->
                val owner = "${context.name}.${aggregate.name}"
                listOf("the state of $owner" to aggregate.state.schema) +
                    aggregate.events.map { "the body of event ${it.name} of $owner" to it.schema }
            }.forEach { (payload, schema) ->
                try {
                    readers.firstNotNullOfOrNull { it.refusal(fragment.manifest.defs, context.name, schema) }
                        ?.let { reason ->
                            refusals += "fragment ${fragment.source}: the read side refuses $payload, $schema: " +
                                "${reason.removeSuffix(".")}; change the schema as the read side says, in the " +
                                "fragment or in the declaration the build generates it from"
                        }
                } catch (failure: RuntimeException) {
                    defect = defect ?: IllegalStateException(
                        "fragment ${fragment.source}: the read side failed on $payload, $schema: $failure",
                        failure,
                    )
                }
            }
        }
        return Unread(refusals, defect)
    }

    /** The Manifest of the service named [service]; see [load]. */
    fun load(service: String): Manifest = load(ServiceInfo(service))

    /**
     * The fragment at the class path resource [source]. Two entries of the class path that hold it (two modules of one
     * context and project path, or two versions of one module) fail it: reading one alone would silently shadow the
     * other.
     */
    fun read(source: String): ManifestFragment {
        val resources = classLoader.getResources(source).toList()
        if (resources.size > 1) {
            throw ManifestLoadException(
                listOf(
                    "fragment $source is in ${resources.joinToString(" and ") { entryOf(it.toString(), source) }}: " +
                        "a fragment is named after its bounded context and module project path, so two modules of " +
                        "one context and path are on the class path; keep one version of the module, give one its " +
                        "own bounded context, or rename one of the projects if it only adds service routes",
                ),
            )
        }
        val problem = try {
            val bytes = resources.singleOrNull()?.openStream()?.use { it.readBytes() }
            if (bytes == null) {
                "is not on the class path"
            } else {
                // The node's own fragment is never newer than the node: what a reader would leave out fails the start.
                val tree = mapper.readValue(bytes, Map::class.java)
                return ManifestFragment(source, ManifestTree.read(tree, ManifestTree.ReadMode.Strict))
            }
        } catch (malformed: JacksonException) {
            "is not JSON: ${malformed.originalMessage}"
        } catch (invalid: IllegalArgumentException) {
            "is not a Manifest: ${invalid.message}"
        }
        throw ManifestLoadException(listOf("fragment $source $problem"))
    }

    /** The class path entry of the resource [source] at [url]: a jar's file name, else the directory. */
    private fun entryOf(url: String, source: String): String {
        val entry = url.removeSuffix(source).removeSuffix("!/").removeSuffix("/")
        return if (url.startsWith("jar:")) entry.substringAfterLast('/') else entry.removePrefix("file:")
    }
}

/** Fragments of a service could not be read; [problems] lists each one. */
internal class ManifestLoadException(val problems: List<String>) :
    IllegalStateException("The Manifest fragments could not be read:\n" + problems.joinToString("\n") { "- $it" })

private val manifestLogger = KotlinLogging.logger {}
