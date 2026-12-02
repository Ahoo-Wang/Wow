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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.hostProperties
import me.ahoo.wow.spring.boot.transport.InMemoryTopicsAutoConfiguration
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.core.io.DefaultResourceLoader
import java.io.File
import java.net.URLClassLoader

/**
 * A host's start refuses an own fragment whose state the read side refuses (#7725), whether it serves reads or
 * publishes the stream: before, a host serving reads started and failed the state's first read, and one publishing the
 * stream failed where it assembled its sinks, so whether it started depended on whether the stream was published. Now
 * both refuse at the start with one line naming the fragment, the payload and the place. A fragment the read side
 * accepts starts either way.
 *
 * The host serves the bank's context and the vault's module ([me.ahoo.wow.spring.boot.VaultModels]), whose fragment,
 * a copy of `host-test-vault/`'s, holds the locker's state of the row, as a fragment the build did not write would.
 */
class HostReadSideStartTest {
    @TempDir
    lateinit var classPath: File

    /** How the node runs: its reads on, as by default; or its locker's stream published, its reads off. */
    private enum class Running(val publishes: Boolean, val properties: Map<String, Any>) {
        READS(publishes = false, properties = emptyMap()),
        PUBLISHED(publishes = true, properties = mapOf("wow.transport" to "memory", "wow.query.enabled" to false)),
    }

    /** A class loader over the vault's module whose locker's state is [cards] beside its owner. */
    private fun vault(cards: Map<String, Any?>, publishes: Boolean): ClassLoader {
        val source = File(checkNotNull(javaClass.getResource("/host-test-vault/")).toURI())
        source.copyRecursively(classPath, overwrite = true)
        val fragment = File(classPath, FRAGMENT)

        @Suppress("UNCHECKED_CAST")
        val tree = WowJson.mapper.readValue(fragment, Map::class.java) as Map<String, Any?>
        val defs = tree.getValue("\$defs") as Map<*, *>
        val locker = mapOf(
            "type" to "object",
            "properties" to mapOf("owner" to mapOf("type" to "string"), "cards" to cards),
        )
        val contexts = (tree.getValue("contexts") as List<*>).map { context ->
            val published = listOf(mapOf("aggregate" to "locker", "topic" to "wow.vault.locker.state"))
            (context as Map<*, *>) + ("published" to if (publishes) published else emptyList())
        }
        WowJson.mapper.writeValue(fragment, tree + ("contexts" to contexts) + ("\$defs" to defs + (LOCKER to locker)))
        return URLClassLoader(arrayOf(classPath.toURI().toURL()), javaClass.classLoader)
    }

    private fun start(loader: ClassLoader, running: Running): Host = Host(
        SpringApplicationBuilder(HostTestApp::class.java)
            .resourceLoader(DefaultResourceLoader(loader))
            .properties(hostProperties + running.properties)
            .run(),
    )

    @TestFactory
    fun `a fragment whose state the read side refuses fails the start, read or published`(): List<DynamicTest> =
        Running.entries.map { running ->
            DynamicTest.dynamicTest(running.name) {
                val cards = mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to SENSITIVE))
                val loader = vault(cards, running.publishes)
                val failure = runCatching { start(loader, running).close() }.exceptionOrNull()
                generateSequence(failure) { it.cause }.joinToString(" | ") { "${it.message}" }.assert().contains(
                    "fragment $FRAGMENT: the read side refuses the state of vault.locker, #/\$defs/$LOCKER: Masked " +
                        "query schema holds a @Sensitive value below patternProperties at [state.cards], which no " +
                        "read walks; generate the fragment with the Wow Gradle plugin",
                )
            }
        }

    @TestFactory
    fun `a fragment whose state the read side accepts starts, read or published`(): List<DynamicTest> =
        Running.entries.map { running ->
            DynamicTest.dynamicTest(running.name) {
                val loader = vault(mapOf("type" to "object", "additionalProperties" to SENSITIVE), running.publishes)
                start(loader, running).use { host ->
                    host.node.contexts.keys.assert().contains("vault")
                    // The sinks are assembled, the published locker's state mask compiled with them.
                    host.context.getBean(InMemoryTopicsAutoConfiguration.IN_MEMORY_SINKS, PublishedSinks::class.java)
                        .assert().isNotNull()
                }
            }
        }

    private companion object {
        const val FRAGMENT = "META-INF/wow/manifest/host-test-vault.json"
        const val LOCKER = "me.ahoo.wow.spring.boot.Locker"
        val SENSITIVE = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
    }
}
