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
 */
@InternalWowApi
class ManifestLoader(
    private val classLoader: ClassLoader = Thread.currentThread().contextClassLoader,
    private val mapper: JsonMapper = JsonMapper.builder().build(),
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
        problems += fragments.mapNotNull(::dangling)
        if (problems.isNotEmpty()) {
            throw ManifestLoadException(problems)
        }
        val contracts = ClassPathContracts.load(classLoader, { manifestLogger.warn { it } }) {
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

    /** The Manifest of the service named [service]; see [load]. */
    fun load(service: String): Manifest = load(ServiceInfo(service))

    /**
     * The fragment at the class path resource [source]. Two entries of the class path that hold it (two modules of one
     * project path, from different builds) fail it: reading one of them alone would drop the other's contexts.
     */
    fun read(source: String): ManifestFragment {
        val resources = classLoader.getResources(source).toList()
        if (resources.size > 1) {
            throw ManifestLoadException(
                listOf(
                    "fragment $source is in ${resources.joinToString(" and ") { entryOf(it.toString(), source) }}: " +
                        "a fragment is named after its module's project path, so two modules of one path are on " +
                        "the class path; rename one of the projects",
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
                return ManifestFragment(source, ManifestTree.read(tree, ManifestTree.REFUSE))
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
