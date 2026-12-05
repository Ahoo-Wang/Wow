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
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.transport.providerSettings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.net.URI
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

/**
 * Two peer discoveries of one type from one source, the classpath or the beans (#7517): the last found is used, as
 * before, and the node that uses them warns once of each such type, naming each discovery and the one used.
 */
@ExtendWith(OutputCaptureExtension::class)
class PeerDiscoveryDuplicatesTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("arrangements")
    fun `two discoveries of one type from one source should be warned of once, the last found used`(
        case: String,
        classpath: List<Class<out PeerDiscovery>>,
        beans: List<PeerDiscovery>,
        used: Map<String, Class<out PeerDiscovery>>,
        warned: List<String>,
        @TempDir dir: Path,
        output: CapturedOutput,
    ) {
        val discoveries = PeerDiscoveries.load(loaderOf(dir, classpath), beans)
        used.forEach { (type, discovery) ->
            discoveries.discoveries.getValue(type).assert().describedAs(case).isInstanceOf(discovery)
        }
        // The key check loads them too, and says nothing.
        output.out.assert().doesNotContain("are all peer discoveries")
        endpointsOf(discoveries)
        output.out.lines().filter { "are all peer discoveries" in it }.map { it.substringAfter("The ") }
            .assert().describedAs(case).isEqualTo(warned)
    }

    @Test
    fun `the warning should name the type, each discovery with its source, and the one used`(output: CapturedOutput) {
        endpointsOf(PeerDiscoveries.load(javaClass.classLoader, listOf(FirstX(), SecondX())))
        output.out.assert().contains(
            "The beans [${FirstX::class.java.name}, ${SecondX::class.java.name}] are all peer discoveries of the " +
                "type x; ${SecondX::class.java.name} is used, the last one found. Keep one of them.",
        )
    }

    @Test
    fun `a discovery whose type changes between two reads should be loaded as before, and not warned of`(
        output: CapturedOutput,
    ) {
        val first = Shifting("a")
        val second = Shifting("b")
        val discoveries = PeerDiscoveries.load(javaClass.classLoader, listOf(first, second))
        discoveries.discoveries["a"].assert().isSameAs(first)
        discoveries.discoveries["b"].assert().isSameAs(second)
        endpointsOf(discoveries)
        output.out.assert().doesNotContain("are all peer discoveries")
    }

    private fun endpointsOf(discoveries: PeerDiscoveries) {
        val properties = WowProperties().apply { peer.discovery = "static" }
        PeerEndpoints.of(properties, discoveries, providerSettings(), emptySet()) { null }.close()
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

    class ThirdX : Discovery("x")

    class FirstY : Discovery("y")

    class SecondY : Discovery("y")

    class OwnDns : Discovery("dns")

    /** A discovery of `x` equal to every other [AlikeX]: the one used is told apart by identity. */
    open class AlikeX : Discovery("x") {
        override fun equals(other: Any?): Boolean = other is AlikeX

        override fun hashCode(): Int = 1
    }

    class OtherAlikeX : AlikeX()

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
        private val X3 = ThirdX::class.java.name
        private val Y1 = FirstY::class.java.name
        private val Y2 = SecondY::class.java.name
        private val A1 = AlikeX::class.java.name
        private val A2 = OtherAlikeX::class.java.name

        /** The warning of [found] of [source], all of [type], [used] the one used: the last of them, or another. */
        private fun warning(source: String, type: String, used: String, vararg found: String): String =
            "${source}s ${found.toList()} are all peer discoveries of the type $type; $used is used" +
                if (used in found) ", the last one found. Keep one of them." else " in their place."

        /** The warning of [found] of [source], all of [type], [used] of the other source in their place. */
        private fun inTheirPlace(source: String, type: String, used: String, vararg found: String): String =
            "${source}s ${found.toList()} are all peer discoveries of the type $type; $used is used in their place."

        @JvmStatic
        fun arrangements(): List<Arguments> = listOf(
            Arguments.of(
                "two beans of one type: the last used, one warning",
                emptyList<Class<*>>(),
                listOf(FirstX(), SecondX()),
                mapOf("x" to SecondX::class.java),
                listOf(warning("bean", "x", X2, X1, X2)),
            ),
            Arguments.of(
                "two classpath providers of one type: the last used, one warning",
                listOf(FirstX::class.java, SecondX::class.java),
                emptyList<PeerDiscovery>(),
                mapOf("x" to SecondX::class.java),
                listOf(warning("classpath provider", "x", X2, X1, X2)),
            ),
            Arguments.of(
                "two classpath providers and a bean of one type: the bean used, the classpath's warned of",
                listOf(FirstX::class.java, SecondX::class.java),
                listOf(ThirdX()),
                mapOf("x" to ThirdX::class.java),
                listOf(warning("classpath provider", "x", X3, X1, X2)),
            ),
            Arguments.of(
                "two classpath providers and a bean equal to one of them: the bean used in their place",
                listOf(AlikeX::class.java, OtherAlikeX::class.java),
                listOf(AlikeX()),
                mapOf("x" to AlikeX::class.java),
                listOf(inTheirPlace("classpath provider", "x", A1, A1, A2)),
            ),
            Arguments.of(
                "two types each twice, from either source: one warning a type",
                listOf(FirstY::class.java, SecondY::class.java),
                listOf(FirstX(), SecondX()),
                mapOf("x" to SecondX::class.java, "y" to SecondY::class.java),
                listOf(
                    warning("classpath provider", "y", Y2, Y1, Y2),
                    warning("bean", "x", X2, X1, X2),
                ),
            ),
            Arguments.of(
                "a bean in place of a classpath provider of its type: no warning",
                listOf(FirstX::class.java),
                listOf(SecondX()),
                mapOf("x" to SecondX::class.java),
                emptyList<String>(),
            ),
            Arguments.of(
                "a provider of dns in place of Wow's, on the classpath and as a bean: no warning",
                listOf(OwnDns::class.java),
                listOf(OwnDns()),
                mapOf("dns" to OwnDns::class.java, "static" to StaticPeerDiscovery::class.java),
                emptyList<String>(),
            ),
        )
    }
}
