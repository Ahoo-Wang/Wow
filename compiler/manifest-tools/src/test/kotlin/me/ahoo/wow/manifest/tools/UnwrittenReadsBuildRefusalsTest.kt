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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.DatabindException
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.json.JsonMapper

/**
 * End-to-end build refusal checks ([SchemaIntrospector.complete]) for the rows where [UnwrittenReads] passes now
 * because [WrittenModel] says `Unknown` (abstract classes with no subtype named — group 2a — and unbuildable or
 * growing types — E− categories): each is still refused end-to-end by the build, naming the check and message.
 */
class UnwrittenReadsBuildRefusalsTest {
    private fun reserve(type: Class<*>) = CommandManifest("Reserve", schema = schemaRef(type.name))

    private fun reserved(type: Class<*>) = EventManifest("Reserved", schema = schemaRef(type.name))

    private fun fragment(command: Class<*>? = null, event: Class<*>? = null) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "stock",
                        state = StateManifest(schemaRef(UnwrittenReadsTest.Account::class.java.name)),
                        commands = listOfNotNull(command).map(::reserve),
                        events = listOfNotNull(event).map(::reserved),
                    ),
                ),
            ),
        ),
    )

    private fun complete(command: Class<*>? = null, event: Class<*>? = null): Manifest = try {
        SchemaIntrospector(javaClass.classLoader, models = WrittenModels()).complete(fragment(command, event))
    } finally {
        mappers.forEach { it.clearCaches() }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("abstractEvents")
    fun `each uninstantiable abstract event class (2a) is still refused end-to-end by SchemaOverrides`(
        payload: Class<*>,
        abstractType: Class<*>,
    ) {
        val message = assertThrows<IllegalStateException> { complete(event = payload) }.message.orEmpty()
        message.assert().contains(
            "Wow's JSON writes a value held as ${abstractType.name}, an abstract class with no type id",
        )
    }

    @Test
    fun `representative E- categories are still refused end-to-end by earlier checks before UnwrittenReads runs`() {
        assertThrows<InvalidDefinitionException> { complete(command = CsFilter::class.java) }
        assertThrows<InvalidDefinitionException> { complete(event = CsFilter::class.java) }

        assertThrows<IllegalArgumentException> { complete(command = WoConflicting::class.java) }
        assertThrows<DatabindException> { complete(event = WoConflicting::class.java) }

        assertThrows<IllegalArgumentException> { complete(command = UcHoldsFlatConflict::class.java) }
        assertThrows<DatabindException> { complete(event = UcHoldsFlatConflict::class.java) }

        assertThrows<StackOverflowError> { onSmallStack { complete(command = WmChain::class.java) } }
        assertThrows<StackOverflowError> { onSmallStack { complete(event = WmChain::class.java) } }

        assertThrows<StackOverflowError> { onSmallStack { complete(command = WmDeep::class.java) } }
        assertThrows<StackOverflowError> { onSmallStack { complete(event = WmDeep::class.java) } }

        assertThrows<StackOverflowError> { onSmallStack { complete(command = UpGrowRaw::class.java) } }
        assertThrows<StackOverflowError> { onSmallStack { complete(event = UpGrowRaw::class.java) } }

        assertThrows<StackOverflowError> { onSmallStack { complete(command = UpGrowArrayList::class.java) } }
        assertThrows<StackOverflowError> { onSmallStack { complete(event = UpGrowArrayList::class.java) } }

        listOf(GtThroughArray::class.java, UpGrowArray::class.java).forEach { type ->
            val commandError = runCatching { onSmallStack { complete(command = type) } }.exceptionOrNull()
            (commandError is DatabindException || commandError is StackOverflowError).assert()
                .describedAs("${type.simpleName} command: $commandError").isTrue()
            val eventError = runCatching { onSmallStack { complete(event = type) } }.exceptionOrNull()
            (eventError is DatabindException || eventError is StackOverflowError).assert()
                .describedAs("${type.simpleName} event: $eventError").isTrue()
        }
    }

    companion object {
        private val mappers: List<JsonMapper> = listOf(StateJson.mapper, WowJson.mapper) +
            listOf("mapper", "whole", "wholeWithTypeId").map { name ->
                CommandBodyJson::class.java.getDeclaredField(name).apply { isAccessible = true }.get(null) as JsonMapper
            }

        /** All 19 group-2a abstract-class event payloads and the abstract type [SchemaOverrides] names. */
        @JvmStatic
        fun abstractEvents(): List<Arguments> = listOf(
            AttrKept::class.java to AttrKept::class.java,
            AttrSealed::class.java to AttrSealed::class.java,
            PinPlaced::class.java to PinPlaced::class.java,
            PlacedValue::class.java to PlacedValue::class.java,
            UrAbstractTarget::class.java to UrAbstractTarget::class.java,
            UrAsAbstract::class.java to UrAsAbstract::class.java,
            UrAsUnrelated::class.java to UrAsUnrelated::class.java,
            UrBareField::class.java to UrBareField::class.java,
            UrPlain::class.java to UrPlain::class.java,
            UrHoldsAsAbstract::class.java to UrAsAbstract::class.java,
            UrHoldsAsUnrelated::class.java to UrAsUnrelated::class.java,
            UrHoldsKept::class.java to AttrKept::class.java,
            UrHoldsPinPlaced::class.java to PinPlaced::class.java,
            UrHoldsPlacedValue::class.java to PlacedValue::class.java,
            UrHoldsPropertyUnrelated::class.java to UrBareField::class.java,
            UrHoldsSealed::class.java to AttrSealed::class.java,
            UrListOfKept::class.java to AttrKept::class.java,
            WoKeptByKey::class.java to AttrKept::class.java,
            WoMaybeKept::class.java to AttrKept::class.java,
        ).map { (payload, abstractType) -> Arguments.of(payload, abstractType) }
    }
}
