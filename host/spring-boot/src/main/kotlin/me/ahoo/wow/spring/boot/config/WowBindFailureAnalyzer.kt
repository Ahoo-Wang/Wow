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

import me.ahoo.wow.spi.causesOf
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.UnboundConfigurationPropertiesException
import org.springframework.boot.context.properties.bind.validation.BindValidationException
import org.springframework.boot.context.properties.source.ConfigurationProperty
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer
import org.springframework.boot.diagnostics.FailureAnalysis
import org.springframework.boot.origin.Origin
import org.springframework.core.Ordered
import org.springframework.core.convert.ConversionFailedException
import org.springframework.util.ClassUtils
import org.springframework.util.unit.DataSize
import org.springframework.validation.FieldError
import java.time.Duration
import java.time.Period

/**
 * Reports a `wow.*` setting that Spring Boot's binding refuses, ahead of Spring Boot's own analyzers, which print the
 * value whole and again in the converter's reason, so a peer's or a webhook's URL went to the log with its credentials
 * (#7640). It names the key, where it was set and the type it takes; the value, and the reason that repeats it, only
 * when that type cannot hold a credential ([showsValue]): a number, a boolean, an enum, a duration, a period or a data
 * size. An element left unbound has no type and never shows its value; a failed validation shows a rejected value of
 * such a type alone. A setting under another prefix is left to Spring Boot's analyzers.
 */
internal class WowBindFailureAnalyzer :
    AbstractFailureAnalyzer<BindException>(),
    Ordered {
    override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

    override fun analyze(rootFailure: Throwable, cause: BindException): FailureAnalysis? {
        if (WOW != cause.name && !WOW.isAncestorOf(cause.name)) {
            return null
        }
        return when (val reason = cause.cause) {
            is UnboundConfigurationPropertiesException -> unbound(cause, reason)
            is BindValidationException -> invalid(cause, reason)
            else -> refused(cause)
        }
    }

    /** A setting whose value does not convert to the type it takes, or that binding refused for another reason. */
    private fun refused(cause: BindException): FailureAnalysis {
        val conversion = causesOf(cause).filterIsInstance<ConversionFailedException>().firstOrNull()
        val type = conversion?.targetType?.objectType ?: cause.target.type.resolve()
        val shows = type != null && showsValue(type)
        val root = causesOf(cause).last().takeIf { it !== cause }
        val reason = buildString {
            if (conversion != null) {
                append("failed to convert ${conversion.sourceType} to ${conversion.targetType}")
                root?.let { append(" (caused by ${described(it, shows)})") }
            } else {
                // Without a conversion the root's message is no converter's, and may quote any value: never shown.
                append(described(root ?: cause, shows = false))
            }
            if (!shows) {
                append("; the value is not shown, as a value of this type may hold a credential")
            }
        }
        val description = buildString {
            appendLine("${cause.message}:")
            cause.property?.let { described(it, shows) }
            append("\n    Reason: $reason")
        }
        val values = type?.enumConstants?.map(Any::toString)?.sorted().orEmpty()
        val action = if (values.isEmpty()) {
            ACTION
        } else {
            "$ACTION. The following values are valid:\n" + values.joinToString("") { "\n    $it" }
        }
        // A converter's message only of a shown type: the cause is Spring Boot's to log then, as it is on main.
        val logged = if (shows && conversion != null) cause else standIn(description, cause)
        return FailureAnalysis(description, action, logged)
    }

    /** Elements of a list or a map binding left unbound: each named with where it was set, never with its value. */
    private fun unbound(cause: BindException, unbound: UnboundConfigurationPropertiesException): FailureAnalysis {
        val description = buildString {
            appendLine("Binding to target ${cause.target} failed:")
            unbound.unboundProperties.forEach { property ->
                described(property, shows = false)
                append("\n    Reason: ${unbound.message}")
            }
        }
        return FailureAnalysis(description, ACTION, standIn(description, cause))
    }

    /** A validation that refused bound values: each field named with where it was set, its value only if shown. */
    private fun invalid(cause: BindException, validation: BindValidationException): FailureAnalysis {
        val description = buildString {
            appendLine("Binding to target ${cause.target} failed:")
            validation.validationErrors.allErrors.forEach { error ->
                if (error is FieldError) {
                    append("\n    Property: ${error.objectName}.${error.field}")
                    error.rejectedValue?.takeIf { showsValue(it.javaClass) }?.let { append("\n    Value: \"$it\"") }
                    Origin.from(error)?.let { append("\n    Origin: $it") }
                }
                append("\n    Reason: ${error.defaultMessage}\n")
            }
        }
        return FailureAnalysis(description, ACTION, standIn(description, cause))
    }

    /**
     * What the analysis hands Spring Boot as its cause in place of [cause], whose messages and causes' may hold the
     * value: Spring Boot logs the analysis' cause at DEBUG. It holds [description] alone, at [cause]'s stack.
     */
    private fun standIn(description: String, cause: BindException): Throwable =
        IllegalStateException(description).apply { stackTrace = cause.stackTrace }

    private fun StringBuilder.described(property: ConfigurationProperty, shows: Boolean) {
        append("\n    Property: ${property.name}")
        if (shows) {
            append("\n    Value: \"${property.value}\"")
        }
        append("\n    Origin: ${property.origin}")
    }

    /** [failure]'s type, and its message only when [shows]: a converter's message repeats the value it refused. */
    private fun described(failure: Throwable, shows: Boolean): String =
        failure.javaClass.name + (failure.message?.takeIf { shows && it.isNotBlank() }?.let { ": $it" } ?: "")

    companion object {
        private val WOW: ConfigurationPropertyName = ConfigurationPropertyName.of("wow")
        private const val ACTION: String = "Update your application's configuration"

        /** The types whose values cannot hold a credential, which the analysis shows. */
        private val SHOWN: Set<Class<*>> =
            setOf(Duration::class.java, Period::class.java, DataSize::class.java)

        /** Whether a value of [type] is shown: a number, a boolean, a character, an enum, or one of [SHOWN]. */
        internal fun showsValue(type: Class<*>): Boolean =
            ClassUtils.isPrimitiveOrWrapper(type) || Number::class.java.isAssignableFrom(type) || type.isEnum ||
                type in SHOWN
    }
}
