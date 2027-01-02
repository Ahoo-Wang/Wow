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
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.module.SimpleModule

/**
 * The commands built in process (an in-process client's, a saga's, a test's) as those read from JSON are, by a node
 * they are forwarded to or from a request: a decimal of negative scale (`1E+3`) is the integer `1000` (#10418), so that
 * a decide function that compares it with its state's (`command.price == state.price`) decides alike for both.
 *
 * A command that holds none is itself, and costs the look for one ([NegativeScales]). One that does is written as a
 * forward writes it ([CommandBodyJson], its write-only values included) and read back with [readerOf]. It is taken only
 * when nothing but its decimals' scale changed ([SameValues]): a command built in process keeps what its JSON does not carry, a value
 * its class ignores or never gives back, and is then decided as it was built. Its events and state are settled all the
 * same ([EventCodec.settledEvents], [EventCodec.settledState]).
 */
internal class SettledCommands(private val readerOf: (Class<*>) -> ObjectReader) {
    fun of(command: Command<*>): Command<*> {
        val body = command.body
        val hasNegativeScale = try {
            heldScales.isIn(body)
        } catch (_: Misuse.State) {
            return command
        }
        if (!hasNegativeScale) {
            return command
        }
        val read = try {
            readerOf(body.javaClass).readValue<Any?>(CommandBodyJson.text(body))
        } catch (_: JacksonException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: Misuse.State) {
            null
        }
        if (read == null || !SameValues().areSame(body, read)) {
            return command
        }
        @Suppress("UNCHECKED_CAST") // Of the body's own class, as SameValues told.
        return (command as Command<Any>).copyWith(body = read)
    }

    private companion object {
        /** Finds a decimal wherever a forward writes one: write-only properties included, unmarked private fields untouched. */
        val heldScales = NegativeScales(
            StateJson.guardDomainWriting(
                WowJson.builder()
                    .addModule(WriteOnlyToo)
                    .build(),
            ),
        )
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
