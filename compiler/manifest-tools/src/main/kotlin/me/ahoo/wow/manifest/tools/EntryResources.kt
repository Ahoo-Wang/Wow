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

import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Reads the resources of one entry of a class path, a directory or a jar; any other entry holds none. Each is read with
 * its source, where a failure says it was found: a file's path, or `<jar>!/<resource>`.
 */
internal object EntryResources {
    /** What [read] makes of each JSON resource of [entry] under [directory], at any depth, sorted by path. */
    fun <T> json(entry: File, directory: String, read: (String, InputStream) -> T): List<T> = when {
        entry.isDirectory -> File(entry, directory).walkTopDown()
            .filter { it.isFile && it.name.endsWith(JSON) }
            .sortedBy { it.invariantSeparatorsPath }
            .map { file -> file.inputStream().use { read(file.path, it) } }
            .toList()

        isJar(entry) -> ZipFile(entry).use { jar ->
            jar.entries().asSequence()
                .filter { !it.isDirectory && it.name.startsWith("$directory/") && it.name.endsWith(JSON) }
                .sortedBy { it.name }
                .map { resource -> jar.getInputStream(resource).use { read(sourceOf(entry, resource.name), it) } }
                .toList()
        }

        else -> emptyList()
    }

    /** What [read] makes of the resource [name] of [entry]; null when it holds none. */
    fun <T : Any> one(entry: File, name: String, read: (String, InputStream) -> T): T? = when {
        entry.isDirectory -> File(entry, name).takeIf { it.isFile }?.let { file ->
            file.inputStream().use { read(file.path, it) }
        }

        isJar(entry) -> ZipFile(entry).use { jar ->
            jar.getEntry(name)?.let { resource ->
                jar.getInputStream(resource).use { read(sourceOf(entry, resource.name), it) }
            }
        }

        else -> null
    }

    private fun isJar(entry: File): Boolean = entry.isFile && entry.name.endsWith(".jar")

    private fun sourceOf(jar: File, resource: String): String = "${jar.path}!/$resource"

    private const val JSON = ".json"
}
