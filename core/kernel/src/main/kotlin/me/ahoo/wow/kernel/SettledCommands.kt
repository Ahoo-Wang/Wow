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

package me.ahoo.wow.kernel

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.module.SimpleModule
import java.lang.reflect.Array
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Optional

/**
 * The commands built in process (an in-process client's, a saga's, a test's) as those read from JSON are, by a node
 * they are forwarded to or from a request: a decimal of negative scale (`1E+3`) is the integer `1000` (#10418), so that
 * a decide function that compares it with its state's (`command.price == state.price`) decides alike for both.
 *
 * A command that holds none is itself, and costs the look for one ([NegativeScales]). One that does is written as a
 * forward writes it ([CommandBodyJson], its write-only values included) and read back with [readerOf]. It is taken only
 * when nothing but its decimals' scale changed: a command built in process keeps what its JSON does not carry, a value
 * its class ignores or never gives back, and is then decided as it was built. Its events and state are settled all the
 * same ([EventCodec.settledEvents], [EventCodec.settledState]).
 */
internal class SettledCommands(private val readerOf: (Class<*>) -> ObjectReader) {
    fun of(command: Command<*>): Command<*> {
        val body = command.body
        if (!heldScales.isIn(body)) {
            return command
        }
        val read = try {
            readerOf(body.javaClass).readValue<Any?>(CommandBodyJson.text(body))
        } catch (_: JacksonException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        if (read == null || !Fields().areSame(body, read)) {
            return command
        }
        @Suppress("UNCHECKED_CAST") // Of the body's own class, as Fields told.
        return (command as Command<Any>).copyWith(body = read)
    }

    /** Whether two objects are of one class and hold the same in every field, whatever its marks; decimals by value. */
    private class Fields {
        private val met = IdentityHashMap<Any, MutableSet<Any>>()

        fun areSame(built: Any?, read: Any?): Boolean = when {
            built === read -> true
            built == null || read == null -> false
            // Where nothing says a decimal is meant, it reads as an integer.
            built is BigDecimal -> read is Number && built.compareTo(read.toDecimal()) == 0
            kindOf(built) != kindOf(read) -> false
            else -> {
                val items = itemsOf(built)
                if (items == null) holdSame(built, read) else areAllSame(items, itemsOf(read).orEmpty())
            }
        }

        private fun areAllSame(built: List<Any?>, read: List<Any?>): Boolean =
            built.size == read.size && built.indices.all { areSame(built[it], read[it]) }

        private fun holdSame(built: Any, read: Any): Boolean = when {
            JAVA_PACKAGES.any { built.javaClass.name.startsWith(it) } -> built == read
            // Met again as the same pair, as an object its parts refer back to is, it is compared where it was met first.
            // Keyed on the (built, read) identity pair so a shared instance in two members still checks each read copy.
            !met.computeIfAbsent(built) { Collections.newSetFromMap(IdentityHashMap()) }.add(read) -> true
            else -> fieldsOf(built.javaClass).all { it.trySetAccessible() && areSame(it.get(built), it.get(read)) }
        }

        private fun Number.toDecimal(): BigDecimal = this as? BigDecimal ?: BigDecimal(toString())
    }

    private companion object {
        val JAVA_PACKAGES = listOf("java.", "javax.")

        /** What a value is declared as when it is one of these, whichever class of it holds its items. */
        val CONTAINERS = listOf(Map::class.java, List::class.java, Set::class.java)

        /** Finds a decimal wherever a forward writes one: write-only properties included, unmarked private fields untouched. */
        val heldScales = NegativeScales(
            WowJson.builder()
                .addModule(WriteOnlyToo)
                .build(),
        )

        fun kindOf(value: Any): Class<*> = CONTAINERS.firstOrNull { it.isInstance(value) } ?: value.javaClass

        /** What a container holds, in its order, a map's keys before its values; null of any other value. */
        fun itemsOf(value: Any): List<Any?>? = when (value) {
            is Map<*, *> -> value.keys.toList() + value.values
            is Collection<*> -> value.toList()
            is Optional<*> -> listOf(value.orElse(null))
            else -> if (value.javaClass.isArray) List(Array.getLength(value)) { Array.get(value, it) } else null
        }

        fun fieldsOf(type: Class<*>): Sequence<Field> = generateSequence(type) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filterNot { Modifier.isStatic(it.modifiers) || it.type.isLazy() }

        /** Whether this is what a lazy property keeps, which is computed from the others. */
        fun Class<*>.isLazy(): Boolean = Lazy::class.java.isAssignableFrom(this)
    }

    /** Has a write-only property written as any other, matching [CommandBodyJson]'s visibility. */
    private object WriteOnlyToo : SimpleModule("wow-settled-commands") {
        override fun setupModule(context: SetupContext) {
            super.setupModule(context)
            context.insertAnnotationIntrospector(WriteOnlyAsRead)
        }
    }

    private object WriteOnlyAsRead : NopAnnotationIntrospector() {
        override fun findPropertyAccess(config: MapperConfig<*>, ann: Annotated): JsonProperty.Access? =
            JsonProperty.Access.READ_WRITE
                .takeIf { ann.getAnnotation(JsonProperty::class.java)?.access == JsonProperty.Access.WRITE_ONLY }
    }
}
