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
import me.ahoo.wow.spi.config.WowConfigurationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.context.properties.bind.BindContext
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.BindHandler
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.bind.validation.ValidationBindHandler
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.diagnostics.FailureAnalyzer
import org.springframework.core.annotation.AnnotationAwareOrderComparator
import org.springframework.util.unit.DataSize
import org.springframework.validation.Errors
import org.springframework.validation.Validator
import java.math.BigDecimal
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.time.Duration
import java.time.Period
import java.time.temporal.ChronoUnit

/** What [WowBindFailureAnalyzer] reports, and that Spring Boot asks it before its own analyzer (#7640). */
class WowBindFailureAnalyzerTest {
    /** The messages of [failure], its causes and the failures each suppressed: what a logged stack prints. */
    private fun messagesOf(failure: Throwable?): List<String> = generateSequence(failure) { it.cause }.take(16)
        .flatMap { sequenceOf(it) + it.suppressed.asSequence() }.map { it.message.orEmpty() }.toList()

    private fun refused(key: String): BindException = assertThrows<BindException> {
        Binder(MapConfigurationPropertySource(mapOf(key to "http://admin:s3cret@[bad/"))).bind(key, URI::class.java)
    }

    @Test
    fun `it should be asked before Spring Boot's analyzer, whichever comes first on the class path`() {
        val spring = Class.forName("org.springframework.boot.diagnostics.analyzer.BindFailureAnalyzer")
            .getDeclaredConstructor().apply { isAccessible = true }.newInstance() as FailureAnalyzer
        val analyzers = mutableListOf(spring, WowBindFailureAnalyzer(), WowConfigurationFailureAnalyzer())
        AnnotationAwareOrderComparator.sort(analyzers)
        analyzers.map<FailureAnalyzer, Class<*>> { it.javaClass }.assert().containsExactly(
            WowConfigurationFailureAnalyzer::class.java,
            WowBindFailureAnalyzer::class.java,
            spring.javaClass,
        )
    }

    /**
     * A [WowConfigurationException] thrown during a `wow.*` bind is answered by [WowConfigurationFailureAnalyzer]
     * with its own key, value and fix, not by [WowBindFailureAnalyzer] (#8080).
     */
    @Test
    fun `a WowConfigurationException thrown inside a bind should be left to WowConfigurationFailureAnalyzer`() {
        val configurationFailure = WowConfigurationException(
            "wow.x",
            "bad",
            "wow.x is invalid.",
            "Set wow.x to a valid value.",
        )
        val handler = object : BindHandler {
            override fun onSuccess(
                name: ConfigurationPropertyName,
                target: Bindable<*>,
                context: BindContext,
                result: Any,
            ): Any = throw configurationFailure
        }
        val refused = assertThrows<BindException> {
            Binder(MapConfigurationPropertySource(mapOf("wow.x" to "bad")))
                .bind("wow.x", Bindable.of(String::class.java), handler)
        }
        WowBindFailureAnalyzer().analyze(refused).assert().isNull()
        val analysis = WowConfigurationFailureAnalyzer().analyze(refused)!!
        analysis.description.assert().contains("wow.x is invalid.", "Property: wow.x", "Value: bad")
        analysis.action.assert().isEqualTo("Set wow.x to a valid value.")
        analysis.cause.assert().isSameAs(configurationFailure)
    }

    @Test
    fun `a setting under another prefix should be left to Spring Boot's analyzers`() {
        WowBindFailureAnalyzer().analyze(refused("spring.x")).assert().isNull()
        WowBindFailureAnalyzer().analyze(refused("wowx.url")).assert().isNull()
        // A hidden value's conversion failure: the cause Spring Boot logs at DEBUG holds no value either.
        val hidden = WowBindFailureAnalyzer().analyze(refused("wow.x"))!!
        messagesOf(hidden.cause).forEach { it.assert().doesNotContain("s3cret") }
        WowBindFailureAnalyzer().analyze(refused("wow"))!!.description.assert().contains("Property: wow\n")
    }

    /**
     * A value that failed to convert has arbitrary shape — a credential pasted under a duration, number or enum key
     * must not reach the analysis or the cause Spring Boot logs at DEBUG (#8210).
     */
    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("conversionTargets")
    fun `a failed conversion should show no raw value whichever the target type is`(
        key: String,
        target: Class<*>,
    ) {
        val raw = "http://admin:s3cret@[bad/"
        val refused = assertThrows<BindException> {
            Binder(MapConfigurationPropertySource(mapOf(key to raw))).bind(key, Bindable.of(target))
        }
        val analysis = WowBindFailureAnalyzer().analyze(refused)!!
        analysis.description.assert()
            .contains(
                "Property: $key",
                "Origin: ",
                "failed to convert java.lang.String to ${target.name}",
                "the value is not shown",
            )
            .doesNotContain("Value:", "s3cret")
        messagesOf(analysis.cause).forEach { it.assert().doesNotContain("s3cret") }
        if (target.isEnum) {
            analysis.action.assert().contains(
                "The following values are valid:",
                target.enumConstants.first().toString(),
            )
        }
    }

    /**
     * A failure of a shown type that no converter made (a bind handler's, a placeholder's) may quote any value: neither
     * its message nor the cause Spring Boot logs at DEBUG holds it.
     */
    @Test
    fun `a failure without a conversion should show no message and hand Spring Boot no cause holding it`() {
        val handler = object : BindHandler {
            override fun onSuccess(
                name: ConfigurationPropertyName,
                target: Bindable<*>,
                context: BindContext,
                result: Any,
            ): Any = throw IllegalStateException("refused beside wow.y = s3cret")
        }
        val refused = assertThrows<BindException> {
            Binder(MapConfigurationPropertySource(mapOf("wow.x" to "9")))
                .bind("wow.x", Bindable.of(Int::class.java), handler)
        }
        val analysis = WowBindFailureAnalyzer().analyze(refused)!!
        analysis.description.assert().contains("Property: wow.x", "java.lang.IllegalStateException")
            .doesNotContain("s3cret")
        messagesOf(analysis.cause).forEach { it.assert().doesNotContain("s3cret") }
    }

    @Test
    fun `a bind failure without a bound property or nested cause should still analyze without leaking values`() {
        val failingStart = object : BindHandler {
            override fun <T : Any> onStart(
                name: ConfigurationPropertyName,
                target: Bindable<T>,
                context: BindContext,
            ): Bindable<T> = throw IllegalStateException("refused with s3cret")
        }
        val withoutProperty = assertThrows<BindException> {
            Binder(MapConfigurationPropertySource(mapOf("wow.x.port" to "9")))
                .bind("wow.x", Bindable.of(Validated::class.java), failingStart)
        }
        withoutProperty.property.assert().isNull()
        val propertyless = WowBindFailureAnalyzer().analyze(withoutProperty)!!
        propertyless.description.assert()
            .contains("java.lang.IllegalStateException", "the value is not shown")
            .doesNotContain("Property:", "s3cret")
        messagesOf(propertyless.cause).forEach { it.assert().doesNotContain("s3cret") }

        val ctor = BindException::class.java.declaredConstructors.single().apply { isAccessible = true }
        val withoutCause = ctor.newInstance(
            ConfigurationPropertyName.of("wow.x"),
            Bindable.of(Int::class.java),
            null,
            null,
        ) as BindException
        val causeless = WowBindFailureAnalyzer().analyze(withoutCause)!!
        causeless.description.assert()
            .contains(BindException::class.java.name, "the value is not shown")
            .doesNotContain("Property:")
    }

    /** A bean a validator refuses: Spring Boot's analysis prints each rejected value; Wow's, those of a shown type. */
    @Test
    fun `a failed validation should name each field and show no value that may hold a credential`() {
        val refuse = object : Validator {
            override fun supports(clazz: Class<*>): Boolean = clazz == Validated::class.java

            override fun validate(target: Any, errors: Errors) {
                errors.rejectValue("url", "refused", "is refused")
                errors.rejectValue("port", "refused", "is refused")
                // A field never set: no value, no origin. And an error of the whole bean, of no field.
                errors.rejectValue("name", "refused", "is required")
                errors.reject("refused", "the pair is refused")
            }
        }
        val source = MapConfigurationPropertySource(
            mapOf("wow.x.url" to "http://admin:s3cret@node", "wow.x.port" to "9"),
        )
        val refused = assertThrows<BindException> {
            Binder(source).bind("wow.x", Bindable.of(Validated::class.java), ValidationBindHandler(refuse))
        }
        val analyzed = WowBindFailureAnalyzer().analyze(refused)!!
        messagesOf(analyzed.cause).forEach { it.assert().doesNotContain("s3cret") }
        val analysis = analyzed.description
        analysis.assert()
            .contains("Property: wow.x.url", "Property: wow.x.port", "Value: \"9\"", "Reason: is refused")
            .contains("Property: wow.x.name\n    Reason: is required", "Reason: the pair is refused")
            .doesNotContain("s3cret")
    }

    /** A bean of a URL and a port, which a validator checks. */
    class Validated {
        var url: URI? = null
        var port: Int = 0
        var name: String? = null
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("types")
    fun `a value should be shown only for a type that cannot hold a credential`(type: Class<*>, shown: Boolean) {
        WowBindFailureAnalyzer.showsValue(type).assert().isEqualTo(shown)
    }

    companion object {
        @JvmStatic
        fun conversionTargets(): List<Arguments> = listOf(
            Arguments.of("wow.wait.default-timeout", Duration::class.java),
            Arguments.of("wow.memory.topic-retention", Int::class.javaObjectType),
            Arguments.of("wow.cosec.mode", ChronoUnit::class.java),
        )

        @JvmStatic
        fun types(): List<Arguments> = listOf(
            Arguments.of(Int::class.javaPrimitiveType, true),
            Arguments.of(Int::class.javaObjectType, true),
            Arguments.of(Long::class.javaObjectType, true),
            Arguments.of(Boolean::class.javaObjectType, true),
            Arguments.of(BigDecimal::class.java, true),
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
