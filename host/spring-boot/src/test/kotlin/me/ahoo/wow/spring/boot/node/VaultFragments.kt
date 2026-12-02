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

package me.ahoo.wow.spring.boot.node

import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.hostProperties
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.core.io.DefaultResourceLoader
import java.io.File
import java.net.URLClassLoader

/** How a host runs: its reads on, as by default; or its locker's stream published, its reads off. */
enum class Running(val publishes: Boolean, val properties: Map<String, Any>) {
    READS(publishes = false, properties = emptyMap()),
    PUBLISHED(publishes = true, properties = mapOf("wow.transport" to "memory", "wow.query.enabled" to false)),
}

/**
 * The vault's module ([me.ahoo.wow.spring.boot.VaultModels]) on a class path of its own under [classPath], its
 * fragment a copy of `host-test-vault/`'s whose locker state and `LockerRented` event hold a row's properties beside
 * their owner, as a fragment the build did not write, or wrote, would hold them.
 */
class VaultFragments(private val classPath: File) {
    /**
     * A class loader over the vault's module, the locker's state holding [locker] and `LockerRented` [rented] beside
     * their `owner` (which each may replace), the state's schema holding [lockerKeywords] too, [publishes] the
     * locker's stream or not, and the query models its Manifest lists, [queries] (`snapshot`, `events`).
     */
    fun loader(
        locker: Map<String, Any?> = emptyMap(),
        lockerKeywords: Map<String, Any?> = emptyMap(),
        rented: Map<String, Any?> = emptyMap(),
        publishes: Boolean = false,
        queries: List<String> = emptyList(),
    ): ClassLoader {
        val source = File(checkNotNull(javaClass.getResource("/host-test-vault/")).toURI())
        source.copyRecursively(classPath, overwrite = true)
        val fragment = File(classPath, FRAGMENT)

        @Suppress("UNCHECKED_CAST")
        val tree = WowJson.mapper.readValue(fragment, Map::class.java) as Map<String, Any?>
        val defs = tree.getValue("\$defs") as Map<*, *>
        val contexts = (tree.getValue("contexts") as List<*>).map { context ->
            val published = listOf(mapOf("aggregate" to "locker", "topic" to "wow.vault.locker.state"))
            val aggregates = ((context as Map<*, *>)["aggregates"] as List<*>).map { aggregate ->
                (aggregate as Map<*, *>) + ("queries" to queries.map(::queryOf))
            }
            context + ("published" to if (publishes) published else emptyList()) + ("aggregates" to aggregates)
        }
        val written = defs + (LOCKER to owned(locker) + lockerKeywords) + (RENTED to owned(rented))
        WowJson.mapper.writeValue(fragment, tree + ("contexts" to contexts) + ("\$defs" to written))
        return URLClassLoader(arrayOf(classPath.toURI().toURL()), javaClass.classLoader)
    }

    private fun queryOf(model: String): Map<String, Any?> = mapOf(
        "model" to model,
        "routes" to listOf("POST", "GET").map { mapOf("method" to it, "path" to "/vault/locker/$model/query") },
    )

    private fun owned(properties: Map<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "properties" to mapOf("owner" to mapOf("type" to "string")) + properties)

    /** A host of the application [sources] started over [loader], running as [running]. */
    fun start(loader: ClassLoader, running: Running, sources: List<Class<*>> = APPLICATION): Host = Host(
        SpringApplicationBuilder(*sources.toTypedArray())
            .resourceLoader(DefaultResourceLoader(loader))
            .properties(hostProperties + running.properties)
            .run(),
    )

    /** The messages of the failure, and of its causes, a host's start over [loader] fails with; empty when it starts. */
    fun failure(loader: ClassLoader, running: Running, sources: List<Class<*>> = APPLICATION): String =
        causes(loader, running, sources).joinToString(" | ") { "${it.message}" }

    /** The message of the root cause of the failure a host's start over [loader] fails with; empty when it starts. */
    fun rootCause(loader: ClassLoader, running: Running): String =
        causes(loader, running).lastOrNull()?.message.orEmpty()

    private fun causes(loader: ClassLoader, running: Running, sources: List<Class<*>> = APPLICATION): List<Throwable> {
        val failure = runCatching { start(loader, running, sources).close() }.exceptionOrNull()
        return generateSequence(failure) { it.cause }.toList()
    }

    companion object {
        const val FRAGMENT = "META-INF/wow/manifest/host-test-vault.json"
        const val LOCKER = "me.ahoo.wow.spring.boot.Locker"
        const val RENTED = "me.ahoo.wow.spring.boot.LockerRented"
        val SENSITIVE = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
        val APPLICATION: List<Class<*>> = listOf(HostTestApp::class.java)
    }
}
