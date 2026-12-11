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

package me.ahoo.wow.spi.config

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import java.time.format.DateTimeParseException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinDuration

/**
 * One setting a provider (a store's, a dataset backend's) reads from its configuration, as it declares it: its [key],
 * what it means ([description], the configuration reference's text), the [type] of its value and its [default]
 * (`null` when it has none), and where it may be set ([scope]). A provider lists every option it reads, and reads
 * each through it, so the host binds, checks and documents exactly those: an option of [Scope.TYPE] is set for every
 * instance of the provider's type under `wow.<type>.<key>`, and each instance may set it over that; a key a provider
 * does not declare fails the start, naming the declared ones.
 *
 * A provider declares its options with the factories ([string], [duration], [int], [boolean], [enumeration], [map]). Given a default,
 * a factory returns a [Defaulted] option, which a config reads as a value that is always there (`config.option(o)` is a
 * `T`); without one, the value may be missing (a `T?`). A [map] option is a prefix whose sub-keys pass through as they
 * are (`properties.*` of a client): a config reads it with its `options(option)`. An [enumeration] lists its [values],
 * which the host's configuration metadata offers as hints.
 */
@WowSpi
open class ProviderOption<T : Any> @InternalWowApi constructor(
    val key: String,
    val description: String,
    val type: Class<T>,
    open val default: T?,
    val scope: Scope,
    /** The values it takes, for an [enumeration]; empty for any other option. */
    val values: List<String> = emptyList(),
    internal val parser: (String) -> T,
) {
    init {
        require(KEY.matches(key)) { "An option key is kebab-case words separated by dots: [$key]." }
        require(description.isNotBlank()) { "Option [$key] needs a description." }
    }

    /**
     * Where an option may be set.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Scope {
        /** For every instance of the provider's type (`wow.<type>.<key>`), and each instance over that. */
        TYPE,

        /**
         * Only in one instance's own settings, never for the type under `wow.<type>.<key>`: a store's
         * (`wow.stores.<name>.<key>`, such as the name of the resource it opens over), or those the host gives one sink
         * (the ClickHouse Sink's per-aggregate history). A provider whose instances have no settings of their own (a
         * transport, a dataset, a peer discovery) has nowhere to set one, so it declares none.
         */
        INSTANCE,
    }

    /** Whether this option is a prefix of free sub-keys ([map]). */
    val isMap: Boolean get() = type == Map::class.java

    /** This option, set only in one instance's own settings ([Scope.INSTANCE]). */
    open fun perInstance(): ProviderOption<T> =
        ProviderOption(key, description, type, default, Scope.INSTANCE, values, parser)

    /** An option with a [default]: a config reads its value, set or not, as a `T`. */
    class Defaulted<T : Any> @InternalWowApi constructor(
        key: String,
        description: String,
        type: Class<T>,
        override val default: T,
        scope: Scope,
        values: List<String> = emptyList(),
        parser: (String) -> T,
    ) : ProviderOption<T>(key, description, type, default, scope, values, parser) {
        override fun perInstance(): Defaulted<T> =
            Defaulted(key, description, type, default, Scope.INSTANCE, values, parser)
    }

    /**
     * [text] as this option's value; fails naming [where], the key it was set under, and the type it takes when it is
     * not one, never showing the raw text since an unparsed value has arbitrary shape and may hold a credential
     * (#8723).
     */
    fun parse(text: String, where: String): T = try {
        parser(text.trim())
    } catch (_: IllegalArgumentException) {
        val detail = when {
            isMap -> " (a map option is read by its sub-keys)"
            values.isNotEmpty() -> " (not one of ${values.joinToString()})"
            else -> ""
        }
        throw WowConfigurationException(
            where,
            null,
            "$where is not a valid ${type.simpleName}$detail; the value is not shown, as it may hold a credential.",
            "Set it to $description",
        )
    }

    override fun toString(): String = "ProviderOption(key=$key, type=${type.simpleName}, default=$default, scope=$scope)"

    companion object {
        private val KEY = Regex("[a-z][a-z0-9]*(?:-[a-z0-9]+)*(?:\\.[a-z][a-z0-9]*(?:-[a-z0-9]+)*)*")

        /** A text setting, missing when it is not set. */
        @JvmStatic
        fun string(key: String, description: String): ProviderOption<String> =
            ProviderOption(key, description, String::class.java, null, Scope.TYPE) { it }

        /** A text setting, [default] when it is not set. */
        @JvmStatic
        fun string(key: String, description: String, default: String): Defaulted<String> =
            Defaulted(key, description, String::class.java, default, Scope.TYPE) { it }

        /**
         * A duration, read as a Spring `Duration` property reads one, so a store's or a transport's key reads as the
         * host's do: ISO-8601 (`PT5S`, any case), or a whole number with an optional unit, `ns`, `us`, `ms`,
         * `s`, `m`, `h` or `d`, any case (`500ms`, `5s`, `5S`), a bare number being milliseconds (`500`); missing when it
         * is not set.
         */
        @JvmStatic
        fun duration(key: String, description: String): ProviderOption<Duration> =
            ProviderOption(key, description, Duration::class.java, null, Scope.TYPE, parser = ::parseDuration)

        /** A duration, as [duration] reads one, [default] when it is not set. */
        @JvmStatic
        fun duration(key: String, description: String, default: Duration): Defaulted<Duration> =
            Defaulted(key, description, Duration::class.java, default, Scope.TYPE, parser = ::parseDuration)

        /** A whole number, missing when it is not set. */
        @JvmStatic
        fun int(key: String, description: String): ProviderOption<Int> =
            ProviderOption(key, description, Int::class.javaObjectType, null, Scope.TYPE, parser = ::parseInt)

        /** A whole number, [default] when it is not set. */
        @JvmStatic
        fun int(key: String, description: String, default: Int): Defaulted<Int> =
            Defaulted(key, description, Int::class.javaObjectType, default, Scope.TYPE, parser = ::parseInt)

        /** `true` or `false`, missing when it is not set. */
        @JvmStatic
        fun boolean(key: String, description: String): ProviderOption<Boolean> =
            ProviderOption(key, description, Boolean::class.javaObjectType, null, Scope.TYPE, parser = ::parseBoolean)

        /** `true` or `false`, [default] when it is not set. */
        @JvmStatic
        fun boolean(key: String, description: String, default: Boolean): Defaulted<Boolean> =
            Defaulted(key, description, Boolean::class.javaObjectType, default, Scope.TYPE, parser = ::parseBoolean)

        /**
         * One of the constants of [type], written as the configuration writes a value: lower case, words joined by
         * dashes (`WAIT_FOR` is `wait-for`); missing when it is not set.
         */
        @JvmStatic
        fun <E : Enum<E>> enumeration(key: String, description: String, type: Class<E>): ProviderOption<E> =
            ProviderOption(key, description, type, null, Scope.TYPE, valuesOf(type), enumParser(type))

        /** One of the constants of [type], as [enumeration] reads one, [default] when it is not set. */
        @JvmStatic
        fun <E : Enum<E>> enumeration(key: String, description: String, type: Class<E>, default: E): Defaulted<E> =
            Defaulted(key, description, type, default, Scope.TYPE, valuesOf(type), enumParser(type))

        /** [constant] as the configuration writes it: lower case, words joined by dashes. */
        @JvmStatic
        fun valueOf(constant: Enum<*>): String = constant.name.lowercase().replace('_', '-')

        private fun <E : Enum<E>> valuesOf(type: Class<E>): List<String> = type.enumConstants.map(::valueOf)

        private fun <E : Enum<E>> enumParser(type: Class<E>): (String) -> E = { text ->
            requireNotNull(type.enumConstants.firstOrNull { valueOf(it) == text.lowercase() }) {
                "not one of ${valuesOf(type).joinToString()}"
            }
        }

        /**
         * The settings under [prefix], each sub-key passed through as it is (a client's `properties.*`, a server's
         * `settings.*`): any sub-key is accepted, none is checked.
         */
        @JvmStatic
        fun map(prefix: String, description: String): ProviderOption<Map<String, String>> {
            @Suppress("UNCHECKED_CAST")
            val type = Map::class.java as Class<Map<String, String>>
            return ProviderOption(prefix, description, type, null, Scope.TYPE) {
                throw IllegalArgumentException("a map option is read by its sub-keys")
            }
        }

        private fun parseInt(text: String): Int = requireNotNull(text.toIntOrNull()) { "not a whole number" }

        private fun parseBoolean(text: String): Boolean =
            requireNotNull(text.lowercase().toBooleanStrictOrNull()) { "neither true nor false" }

        /** `<number><unit>`, Spring's simple form: a whole number, signed or not, and a unit of up to two letters. */
        private val SIMPLE_DURATION = Regex("([+-]?\\d+)([a-zA-Z]{0,2})")

        private fun parseDuration(text: String): Duration {
            SIMPLE_DURATION.matchEntire(text)?.let { simple ->
                val amount = requireNotNull(simple.groupValues[1].toLongOrNull()) { "duration amount is out of range" }
                return when (simple.groupValues[2].lowercase()) {
                    "", "ms" -> amount.milliseconds
                    "ns" -> amount.nanoseconds
                    "us" -> amount.microseconds
                    "s" -> amount.seconds
                    "m" -> amount.minutes
                    "h" -> amount.hours
                    "d" -> amount.days
                    else -> throw IllegalArgumentException("unknown unit: ns, us, ms, s, m, h or d")
                }
            }
            return try {
                java.time.Duration.parse(text).toKotlinDuration()
            } catch (_: DateTimeParseException) {
                throw IllegalArgumentException("neither ISO-8601 nor a number and a unit")
            }
        }
    }
}
