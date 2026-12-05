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

package me.ahoo.wow.spring.boot.config

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.diagnostics.FailureAnalyzer
import org.springframework.core.annotation.AnnotationAwareOrderComparator
import org.springframework.util.unit.DataSize
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.time.Duration
import java.time.Period
import java.time.temporal.ChronoUnit

/** What [WowBindFailureAnalyzer] reports, and that Spring Boot asks it before its own analyzer (#7640). */
class WowBindFailureAnalyzerTest {
    private fun refused(key: String): BindException = assertThrows<BindException> {
        Binder(MapConfigurationPropertySource(mapOf(key to "http://admin:s3cret@[bad/"))).bind(key, URI::class.java)
    }

    @Test
    fun `it should be asked before Spring Boot's analyzer, whichever comes first on the class path`() {
        val spring = Class.forName("org.springframework.boot.diagnostics.analyzer.BindFailureAnalyzer")
            .getDeclaredConstructor().apply { isAccessible = true }.newInstance() as FailureAnalyzer
        val analyzers = mutableListOf(spring, WowBindFailureAnalyzer())
        AnnotationAwareOrderComparator.sort(analyzers)
        analyzers.first().assert().isInstanceOf(WowBindFailureAnalyzer::class.java)
    }

    @Test
    fun `a setting under another prefix should be left to Spring Boot's analyzers`() {
        WowBindFailureAnalyzer().analyze(refused("spring.x")).assert().isNull()
        WowBindFailureAnalyzer().analyze(refused("wowx.url")).assert().isNull()
        WowBindFailureAnalyzer().analyze(refused("wow.x")).assert().isNotNull()
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("types")
    fun `a value should be shown only for a type that cannot hold a credential`(type: Class<*>, shown: Boolean) {
        WowBindFailureAnalyzer.showsValue(type).assert().isEqualTo(shown)
    }

    companion object {
        @JvmStatic
        fun types(): List<Arguments> = listOf(
            Arguments.of(Int::class.javaPrimitiveType, true),
            Arguments.of(Int::class.javaObjectType, true),
            Arguments.of(Long::class.javaObjectType, true),
            Arguments.of(Boolean::class.javaObjectType, true),
            Arguments.of(ChronoUnit::class.java, true),
            Arguments.of(Duration::class.java, true),
            Arguments.of(Period::class.java, true),
            Arguments.of(DataSize::class.java, true),
            Arguments.of(String::class.java, false),
            Arguments.of(URI::class.java, false),
            Arguments.of(URL::class.java, false),
            Arguments.of(InetAddress::class.java, false),
            Arguments.of(List::class.java, false),
            Arguments.of(Map::class.java, false),
        )
    }
}
