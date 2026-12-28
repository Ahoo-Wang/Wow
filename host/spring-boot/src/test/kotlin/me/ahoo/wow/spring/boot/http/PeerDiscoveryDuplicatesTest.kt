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

package me.ahoo.wow.spring.boot.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.transport.providerSettings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.net.URI
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

/**
 * Two peer discoveries of one normalized type from one source, the classpath or the beans (#8045): startup is refused,
 * naming each discovery, its source, and its normalized type, as the stores and transports refuse duplicates.
 */
class PeerDiscoveryDuplicatesTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedArrangements")
    fun `two discoveries of one type from one source should refuse startup`(
        case: String,
        classpath: List<Class<out PeerDiscovery>>,
        beans: List<PeerDiscovery>,
        expectedMessages: List<String>,
        @TempDir dir: Path,
    ) {
        // Loading for key checks collects duplicates without throwing.
        val discoveries = PeerDiscoveries.load(loaderOf(dir, classpath), beans)
        discoveries.duplicates.assert().describedAs(case).isNotEmpty()
        val refused = assertThrows<IllegalStateException> { endpointsOf(discoveries) }
        refused.message.assert().describedAs(case).isEqualTo(expectedMessages.joinToString(" "))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allowedArrangements")
    fun `single discovery per source or cross-source override should start without refusal`(
        case: String,
        classpath: List<Class<out PeerDiscovery>>,
        beans: List<PeerDiscovery>,
        used: Map<String, Class<out PeerDiscovery>>,
        @TempDir dir: Path,
    ) {
        val discoveries = PeerDiscoveries.load(loaderOf(dir, classpath), beans)
        discoveries.duplicates.assert().describedAs(case).isEmpty()
        used.forEach { (type, discovery) ->
            discoveries.discoveries.getValue(type).assert().describedAs(case).isInstanceOf(discovery)
            discoveries.of(type).assert().describedAs(case).isInstanceOf(discovery)
        }
        endpointsOf(discoveries)
    }

    @Test
    fun `type spelling variants should be normalized for selection, declared options, and duplicate checks`() {
        val upperDns = UpperDns()
        val discoveries = PeerDiscoveries.load(javaClass.classLoader, listOf(upperDns))
        discoveries.duplicates.assert().isEmpty()
        discoveries.of("dns").assert().isSameAs(upperDns)
        discoveries.of("  DNS ").assert().isSameAs(upperDns)
        discoveries.declared.assert().anyMatch { it.first == "peer.dns" && it.second == upperDns.options }
        endpointsOf(discoveries)
    }

    @Test
    fun `a discovery whose type changes between two reads should be loaded as before, and not refused`() {
        val first = Shifting("a")
        val second = Shifting("b")
        val discoveries = PeerDiscoveries.load(javaClass.classLoader, listOf(first, second))
        discoveries.discoveries["a"].assert().isSameAs(first)
        discoveries.discoveries["b"].assert().isSameAs(second)
        discoveries.duplicates.assert().isEmpty()
        endpointsOf(discoveries)
    }

    private fun endpointsOf(discoveries: PeerDiscoveries) {
        val properties = WowProperties().apply { peer.discovery = "static" }
        PeerEndpoints.of(properties, discoveries, providerSettings(), emptySet(), { null }).close()
    }

    /** A class loader whose `ServiceLoader` finds [classpath], in order, as the providers of a jar's service file. */
    private fun loaderOf(dir: Path, classpath: List<Class<out PeerDiscovery>>): ClassLoader {
        val services = dir.resolve("META-INF/services").also(Files::createDirectories)
        Files.writeString(services.resolve(PeerDiscovery::class.java.name), classpath.joinToString("\n") { it.name })
        return URLClassLoader(arrayOf(dir.toUri().toURL()), javaClass.classLoader)
    }

    /** A discovery of [type] that finds no target. */
    abstract class Discovery(override val type: String) : PeerDiscovery {
        override fun open(config: PeerDiscoveryConfig): PeerTargets = object : PeerTargets {
            override suspend fun targetsOf(service: String, context: String): List<URI> = emptyList()
        }
    }

    class FirstX : Discovery("x")

    class SecondX : Discovery("x")

    class UpperSpacedX : Discovery(" X ")

    class ThirdX : Discovery("x")

    class FirstY : Discovery("y")

    class SecondY : Discovery("y")

    class OwnDns : Discovery("dns")

    class UpperDns : Discovery(" DNS ") {
        override val options: List<ProviderOption<*>> = listOf(ProviderOption.string("zone", "DNS zone"))
    }

    /** A discovery of [first] when its type is first read, of `k` after. */
    class Shifting(private val first: String) : PeerDiscovery {
        private var reads = 0

        override val type: String
            get() = if (reads++ == 0) first else "k"

        override fun open(config: PeerDiscoveryConfig): PeerTargets = error("not opened")
    }

    companion object {
        private val X1 = FirstX::class.java.name
        private val X2 = SecondX::class.java.name
        private val XU = UpperSpacedX::class.java.name
        private val Y1 = FirstY::class.java.name
        private val Y2 = SecondY::class.java.name

        private fun refusal(source: String, type: String, vararg found: String): String =
            "The ${source}s ${found.toList()} are all peer discoveries of the type $type: keep one of them."

        @JvmStatic
        fun refusedArrangements(): List<Arguments> = listOf(
            Arguments.of(
                "two beans of one type",
                emptyList<Class<*>>(),
                listOf(FirstX(), SecondX()),
                listOf(refusal("bean", "x", X1, X2)),
            ),
            Arguments.of(
                "two classpath providers of one type",
                listOf(FirstX::class.java, SecondX::class.java),
                emptyList<PeerDiscovery>(),
                listOf(refusal("classpath provider", "x", X1, X2)),
            ),
            Arguments.of(
                "two classpath providers with different case and whitespace",
                listOf(FirstX::class.java, UpperSpacedX::class.java),
                emptyList<PeerDiscovery>(),
                listOf(refusal("classpath provider", "x", X1, XU)),
            ),
            Arguments.of(
                "two beans with different case and whitespace",
                emptyList<Class<*>>(),
                listOf(FirstX(), UpperSpacedX()),
                listOf(refusal("bean", "x", X1, XU)),
            ),
            Arguments.of(
                "two classpath providers and a bean of one type",
                listOf(FirstX::class.java, SecondX::class.java),
                listOf(ThirdX()),
                listOf(refusal("classpath provider", "x", X1, X2)),
            ),
            Arguments.of(
                "two types each duplicated from either source",
                listOf(FirstY::class.java, SecondY::class.java),
                listOf(FirstX(), SecondX()),
                listOf(
                    refusal("classpath provider", "y", Y1, Y2),
                    refusal("bean", "x", X1, X2),
                ),
            ),
        )

        @JvmStatic
        fun allowedArrangements(): List<Arguments> = listOf(
            Arguments.of(
                "a bean in place of a classpath provider of its type",
                listOf(FirstX::class.java),
                listOf(SecondX()),
                mapOf("x" to SecondX::class.java),
            ),
            Arguments.of(
                "a bean with different case replacing a classpath provider",
                listOf(FirstX::class.java),
                listOf(UpperSpacedX()),
                mapOf("x" to UpperSpacedX::class.java),
            ),
            Arguments.of(
                "a provider of dns in place of Wow's, on the classpath and as a bean",
                listOf(OwnDns::class.java),
                listOf(OwnDns()),
                mapOf("dns" to OwnDns::class.java, "static" to StaticPeerDiscovery::class.java),
            ),
            Arguments.of(
                "a classpath provider of uppercase DNS replacing Wow's built-in dns",
                listOf(UpperDns::class.java),
                emptyList<PeerDiscovery>(),
                mapOf("dns" to UpperDns::class.java, "static" to StaticPeerDiscovery::class.java),
            ),
        )
    }
}
