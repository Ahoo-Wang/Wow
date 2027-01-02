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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PeerContracts
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import java.io.InputStream

/** Reads and writes Manifests as JSON text, and finds the fragments on a classpath. */
object ManifestJson {
    private val mapper = jacksonObjectMapper()

    /** The Manifest [input] holds, one this build or an earlier one wrote: never newer than its reader ([ManifestTree.ReadMode.Strict]). */
    fun read(input: InputStream): Manifest = read(input, ManifestTree.ReadMode.Strict)

    /** The Manifest [input] holds, read under [mode]. */
    private fun read(input: InputStream, mode: ManifestTree.ReadMode): Manifest =
        ManifestTree.read(mapper.readValue(input, Map::class.java), mode)

    /** Reads [input] with [mode], naming [source] in any [IllegalArgumentException]. */
    private fun read(input: InputStream, source: String, mode: ManifestTree.ReadMode): Manifest = try {
        read(input, mode)
    } catch (invalid: IllegalArgumentException) {
        throw IllegalArgumentException("$source: ${invalid.message}", invalid)
    }

    fun read(file: File): Manifest = file.inputStream().use { read(it, file.name, ManifestTree.ReadMode.Strict) }

    fun write(manifest: Manifest, file: File) {
        file.parentFile.mkdirs()
        file.writeText(pretty(ManifestTree.write(manifest)) + "\n")
    }

    /** [tree], a JSON tree of maps, lists and scalars, as indented JSON text. */
    fun pretty(tree: Any?): String = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(tree)

    /**
     * The fragments under `META-INF/wow/manifest/` of [entry], a directory or a jar of a classpath, at any depth (a
     * nested project's is in a directory of its path), sorted by path; each is named by where it was found.
     */
    fun fragments(entry: File): List<ManifestFragment> =
        EntryResources.json(entry, Manifest.FRAGMENT_DIRECTORY) { source, input ->
            ManifestFragment(source, read(input, "fragment $source", ManifestTree.ReadMode.Strict))
        }

    /**
     * The peer contract (`META-INF/wow/contract.json`) of [entry], a directory or a jar; null if none. A peer's api jar
     * may come from the next minor version of Wow, as services on adjacent minors use each other's contract jars, so
     * the contract is read as a node reads it ([me.ahoo.wow.manifest.ClassPathContracts]): a value of an enumeration
     * this reader does not know leaves out what it belongs to, and is told to [warn], naming the contract.
     */
    fun contract(entry: File, warn: (String) -> Unit): ManifestFragment? =
        EntryResources.one(entry, PeerContracts.RESOURCE) { source, input ->
            ManifestFragment(
                source,
                read(input, "contract $source", ManifestTree.ReadMode.Lenient { warn("contract $source: $it") }),
            )
        }

    /**
     * The model providers [entry], a directory or a jar, registers for `ServiceLoader`: the class names its
     * [Manifest.MODEL_PROVIDERS] lists, which the compiler writes beside a fragment.
     */
    fun modelProviders(entry: File): List<String> {
        val text = EntryResources.one(entry, Manifest.MODEL_PROVIDERS) { _, input -> input.reader().readText() }
        return text.orEmpty().lines().map { it.substringBefore('#').trim() }.filter(String::isNotEmpty)
    }

    /** The class path resource of a fragment [ManifestFragment.source] names: `META-INF/wow/manifest/a/b.json`. */
    internal fun resourceOf(source: String): String =
        Manifest.FRAGMENT_DIRECTORY + "/" +
            source.replace('\\', '/').substringAfterLast("${Manifest.FRAGMENT_DIRECTORY}/")
}
