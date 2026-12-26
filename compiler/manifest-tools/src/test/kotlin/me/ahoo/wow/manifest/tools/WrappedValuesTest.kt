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
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnheldEventMembers
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test

/**
 * What Wow's JSON writes in the place of a value (a value class's, a `@JsonValue` class's) or as an any-getter's entry
 * is checked as what is held directly is: for the members a snapshot or the log does not hold (#11158), and for what is
 * written and not read back (#10531).
 */
class WrappedValuesTest {
    /** The payload that holds a class at each place, the path of it there, and the class whose schema is declared. */
    private class Place(val payload: Class<*>, val path: String, val wrapper: Class<*>? = null) {
        val declared: Map<String, String> = wrapper?.let { mapOf(it.name to ANY_OBJECT) }.orEmpty()
    }

    /** What nothing reads back: the [text] of the refusal, at [at] below each of [places]. */
    private class Hazard(val at: String, val text: String, val places: List<Place>)

    private val hazards = listOf(
        Hazard(
            "",
            "(${WvUnpaired::class.java.name}): declares @JsonAnyGetter without @JsonAnySetter",
            unpaired,
        ),
        Hazard(
            "",
            "(${S4ObjectEnum::class.java.name}): enum written as JSON object",
            listOf(
                Place(WvEnumDirect::class.java, ".held"),
                Place(WvEnumBoxed::class.java, ".box"),
                Place(WvEnumValued::class.java, ".valued", WvEnumValue::class.java),
                Place(WvEnumEntries::class.java, "{}"),
            ),
        ),
        Hazard(
            ".home",
            "(${NuGetter::class.java.name}#home)",
            listOf(
                Place(WvNullDirect::class.java, ".held"),
                Place(WvNullBoxed::class.java, ".box"),
                Place(WvNullValued::class.java, ".valued", WvNullValue::class.java),
                Place(WvNullEntries::class.java, "{}"),
            ),
        ),
        Hazard(
            "",
            "(${S4DelegatingOnly::class.java.name}): written as a JSON object but read by a delegating",
            listOf(
                Place(WvTextMadeDirect::class.java, ".held"),
                Place(WvTextMadeBoxed::class.java, ".box"),
                Place(WvTextMadeValued::class.java, ".valued", WvTextMadeValue::class.java),
                Place(WvTextMadeEntries::class.java, "{}"),
            ),
        ),
        Hazard(
            "",
            "(${InLines.Line::class.java.name}): is an inner class",
            listOf(
                Place(WvInnerDirect::class.java, ".held"),
                Place(WvInnerBoxed::class.java, ".box"),
                Place(WvInnerValued::class.java, ".valued", WvInnerValue::class.java),
                Place(WvInnerEntries::class.java, "{}"),
            ),
        ),
        Hazard(
            ".counts{key}",
            "(${UnreadableJsonKey::class.java.name}): map key has no KeyDeserializer",
            listOf(
                Place(WvKeyedDirect::class.java, ".held"),
                Place(WvKeyedBoxed::class.java, ".box"),
                Place(WvKeyedValued::class.java, ".valued", WvKeyedValue::class.java),
                Place(WvKeyedEntries::class.java, "{}"),
            ),
        ),
    )

    /** What [WrittenModelRefusals] alone stops with, for [type] as a state or an event, or as a [command]. */
    private fun refusalOf(type: Class<*>, command: Boolean, declared: Set<String> = emptySet()): String? = runCatching {
        WrittenModelRefusals.requireSupported(
            all = emptyList(),
            statesAndEvents = listOf(type).filterNot { command },
            commands = listOf(type).filter { command },
            declared = declared,
            models = WrittenModels(),
        )
    }.exceptionOrNull()?.let { it.message.orEmpty() }

    @Test
    fun `what does not read back is refused at each of the four places, whatever schema is declared (#10531)`() {
        hazards.forEach { hazard ->
            hazard.places.forEach { place ->
                listOf(false, true).forEach { command ->
                    val at = "${place.payload.simpleName}, command: $command"
                    listOf(emptySet<String>(), place.declared.keys + place.payload.name).forEach { declared ->
                        refusalOf(place.payload, command, declared).assert().describedAs("$at, $declared declared")
                            .isNotNull().contains("${place.payload.name}${place.path}${hazard.at} ${hazard.text}")
                    }
                }
            }
        }
    }

    @Test
    fun `none of them builds in a state, an event or a command (#10531)`() {
        val schemas = mapOf(S4ObjectEnum::class.java.name to ANY_OBJECT)
        hazards.flatMap { it.places }.forEach { place ->
            stored.forEach { payload ->
                outcomeOf(place.payload, payload, place.declared + schemas).assert()
                    .describedAs("${place.payload.simpleName} as $payload").isNotNull()
            }
        }
    }

    @Test
    fun `a value that reads back builds at each of the four places`() {
        parts.forEach { place ->
            stored.forEach { payload ->
                val outcome = outcomeOf(place.payload, payload, place.declared)
                if (place.payload == WvPartEntries::class.java && payload != ValueClassPayload.STATE) {
                    outcome.orEmpty().assert().describedAs("${place.payload.simpleName} as $payload")
                        .contains("@JsonAnySetter", "Any? or JsonNode")
                } else {
                    outcome.assert().describedAs("${place.payload.simpleName} as $payload").isNull()
                }
            }
        }
    }

    /** The members of [type] that [payload], a state or an [event], does not hold, by name, and why. */
    private fun unheldOf(payload: Class<*>, type: Class<*>, event: Boolean): List<Pair<String, String>> {
        val found = if (event) {
            UnheldEventMembers.problems("e", payload, WrittenModels())
        } else {
            UnheldStateMembers.problems("s", payload, WrittenModels())
        }
        return found.filter { it.type == type }.map { it.name to it.why.name }
    }

    private fun assertUnheldAlike(type: Class<*>, member: String, places: List<Place>, event: Boolean) {
        val direct = unheldOf(places.first().payload, type, event)
        direct.map { it.first }.assert().describedAs("${type.simpleName} held directly").containsExactly(member)
        places.drop(1).forEach { place ->
            unheldOf(place.payload, type, event).assert().describedAs(place.payload.simpleName).isEqualTo(direct)
        }
    }

    @Test
    fun `a member no snapshot holds is found at each of the four places (#11158)`() {
        assertUnheldAlike(WvReadOnly::class.java, "seen", readOnly, event = false)
        assertUnheldAlike(WvIgnored::class.java, "attempts", ignored, event = false)
        assertUnheldAlike(WvUnpaired::class.java, "extras", unpaired, event = false)
        assertUnheldAlike(WvFilled::class.java, "refunded", filled, event = false)
        assertUnheldAlike(WvReadOnly::class.java, "seen", readOnly.take(1) + deep, event = false)
    }

    @Test
    fun `a member the log does not hold is found at each of the four places (#11158)`() {
        assertUnheldAlike(WvReadOnly::class.java, "seen", readOnly, event = true)
        assertUnheldAlike(WvIgnored::class.java, "attempts", ignored, event = true)
        assertUnheldAlike(WvUnpaired::class.java, "extras", unpaired, event = true)
        assertUnheldAlike(WvReadOnly::class.java, "seen", readOnly.take(1) + deep, event = true)
    }

    @Test
    fun `a state or an event with such a member does not build, by the member's name (#11158)`() {
        val members = mapOf(
            "${WvReadOnly::class.java.name}#seen" to readOnly,
            "${WvIgnored::class.java.name}#attempts" to ignored,
        )
        members.forEach { (member, places) ->
            places.forEach { place ->
                listOf(ValueClassPayload.STATE, ValueClassPayload.EVENT).forEach { payload ->
                    outcomeOf(place.payload, payload, place.declared).assert()
                        .describedAs("${place.payload.simpleName} as $payload").isNotNull().contains(member)
                }
            }
        }
        filled.forEach { place ->
            outcomeOf(place.payload, ValueClassPayload.STATE, place.declared).assert()
                .describedAs(place.payload.simpleName).isNotNull().contains("${WvFilled::class.java.name}#refunded")
        }
    }

    @Test
    fun `what is held only by a class with a reader of its own is that reader's to keep`() {
        val type = WvOwnReadHeld::class.java
        unheldOf(type, WvReadOnly::class.java, event = false).assert().isEmpty()
        unheldOf(type, WvReadOnly::class.java, event = true).assert().isEmpty()
        listOf(false, true).forEach { command -> refusalOf(type, command).assert().isNull() }
    }

    @Test
    fun `a value that holds itself through a value class ends each walk`() {
        val type = WvRecursive::class.java
        UnheldStateMembers.problems("s", type, WrittenModels()).assert().isEmpty()
        UnheldEventMembers.problems("e", type, WrittenModels()).assert().isEmpty()
        listOf(false, true).forEach { command -> refusalOf(type, command).assert().isNull() }
    }

    @Test
    fun `holder property ignorals and inclusions apply inside boxed value classes and JsonValue wrappers`() {
        listOf(
            WvHolderIgnoreList::class.java to "IGNORED",
            WvHolderIgnoreOptional::class.java to "IGNORED",
            WvHolderIgnoreMap::class.java to "IGNORED",
            WvHolderIgnoreNullable::class.java to "IGNORED",
            WvHolderIncludeList::class.java to "EXCLUDED",
        ).forEach { (payload, expectedWhy) ->
            listOf(false, true).forEach { event ->
                unheldOf(payload, WvHolderLine::class.java, event).assert()
                    .describedAs("${payload.simpleName}, event=$event")
                    .containsExactly("attempts" to expectedWhy)
            }
        }
        // On a @JsonValue wrapper, holder @JsonIgnoreProperties suppresses writing `attempts` while Jackson's delegate
        // deserializer still reads it — so it loses `attempts` on round-trip and UnwrittenReads refuses it (once).
        val mapper = StateJson.mapper
        val ignored = WvHolderIgnoreValued(WvHolderLineValue(WvHolderLine("s1").apply { attempts = 3 }))
        val ignoredJson = mapper.writeValueAsString(ignored)
        ignoredJson.assert().doesNotContain("attempts")
        mapper.readValue(ignoredJson, WvHolderIgnoreValued::class.java).line.line.attempts.assert().isZero()
        unheldOf(WvHolderIgnoreValued::class.java, WvHolderLine::class.java, event = false).assert().isEmpty()
        unheldOf(WvHolderIgnoreValued::class.java, WvHolderLine::class.java, event = true).assert().isEmpty()
        listOf(UnwrittenReads.Writer.SNAPSHOT, UnwrittenReads.Writer.WOW_JSON).forEach { writer ->
            UnwrittenReads.problems("p", WvHolderIgnoreValued::class.java, writer, WrittenModels())
                .map { it.what }
                .assert()
                .describedAs("WvHolderIgnoreValued as $writer")
                .containsExactly("line.attempts, a setter of ${WvHolderLine::class.java.name}")
        }
    }

    @Test
    fun `WRITE_ONLY members behind value classes, JsonValue, and any-getter entries are refused on states and events (#11158)`() {
        val places = listOf(
            Place(WvWriteOnlyDirect::class.java, "held.secret"),
            Place(WvWriteOnlyBoxed::class.java, "lines[].secret"),
            Place(WvWriteOnlyValued::class.java, "valued.secret", WvWriteOnlyValue::class.java),
            Place(WvWriteOnlyEntries::class.java, "{}.secret"),
        )
        places.forEach { place ->
            listOf(UnwrittenReads.Writer.SNAPSHOT, UnwrittenReads.Writer.WOW_JSON).forEach { writer ->
                UnwrittenReads.problems("p", place.payload, writer, WrittenModels())
                    .map { it.what }
                    .assert()
                    .describedAs("${place.payload.simpleName} as $writer")
                    .containsExactly("${place.path}, a setter of ${WvWriteOnly::class.java.name}")
            }
            unheldOf(place.payload, WvWriteOnly::class.java, event = false).assert().isEmpty()
            unheldOf(place.payload, WvWriteOnly::class.java, event = true).assert().isEmpty()
            listOf(ValueClassPayload.STATE, ValueClassPayload.EVENT).forEach { payload ->
                outcomeOf(place.payload, payload, place.declared).assert()
                    .describedAs("${place.payload.simpleName} as $payload")
                    .isNotNull()
                    .contains("secret")
            }
        }
    }

    @Test
    fun `a value class written by its own JsonValue function is checked like other wrappers`() {
        unheldOf(WvReadOnlyFunBoxed::class.java, WvReadOnly::class.java, event = false).assert()
            .containsExactly("seen" to "UNREAD")
        unheldOf(WvReadOnlyFunBoxed::class.java, WvReadOnly::class.java, event = true).assert()
            .containsExactly("seen" to "UNREAD")
        listOf(false, true).forEach { command ->
            refusalOf(WvUnpairedFunBoxed::class.java, command).assert().isNotNull()
                .contains("(${WvUnpaired::class.java.name}): declares @JsonAnyGetter without @JsonAnySetter")
            refusalOf(WvNullFunBoxed::class.java, command).assert().isNotNull()
                .contains("(${NuGetter::class.java.name}#home)")
        }
    }

    @Test
    fun `any-getter entries read back via JsonNode any-setter or custom deserializer are not falsely refused`() {
        listOf(WvJsonNodeAnySetter::class.java, WvCustomAnyGetterOwner::class.java).forEach { type ->
            listOf(false, true).forEach { command ->
                refusalOf(type, command).assert().describedAs("${type.simpleName}, command=$command").isNull()
            }
        }
        UnheldStateMembers.problems("s", WvJsonNodeAnySetter::class.java, WrittenModels()).assert().isEmpty()
        UnheldEventMembers.problems("e", WvJsonNodeAnySetter::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `a JsonValue class writing an object whose only creator takes a scalar or enum is refused (#10531)`() {
        val declared = setOf(
            WvMismatchedKind::class.java.name,
            WvMismatchedMap::class.java.name,
            WvMismatchedUuid::class.java.name,
            WvMismatchedUuidMap::class.java.name,
            WvMismatchedEnum::class.java.name,
            S4ObjectEnum::class.java.name,
        )
        listOf(
            WvMismatchedKindHeld::class.java to WvMismatchedKind::class.java,
            WvMismatchedMapHeld::class.java to WvMismatchedMap::class.java,
            WvMismatchedUuidHeld::class.java to WvMismatchedUuid::class.java,
            WvMismatchedUuidMapHeld::class.java to WvMismatchedUuidMap::class.java,
            WvMismatchedEnumHeld::class.java to WvMismatchedEnum::class.java,
        ).forEach { (holder, wrapper) ->
            listOf(false, true).forEach { command ->
                refusalOf(holder, command, declared).assert()
                    .describedAs("${holder.simpleName}, command=$command")
                    .isNotNull()
                    .contains("(${wrapper.name}): written as a JSON object")
            }
        }
    }

    private inline fun <reified T> roundTrip(value: T): T =
        StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(value), T::class.java)

    @Test
    fun `valid JsonValue object creators, computed getters, and custom owners stay accepted and round-trip`() {
        roundTrip(WvPropCreatorHeld(WvPropCreatorValue.of("alpha"))).value.name.assert().isEqualTo("alpha")
        roundTrip(WvDefaultAndScalarHeld(WvDefaultAndScalarValue.of("beta"))).value.name.assert().isEqualTo("beta")
        roundTrip(WvMapDelegateHeld(WvMapDelegateValue(mapOf("name" to "m1")))).value.name.assert().isEqualTo("m1")
        val nodeValue = WvJsonNodeDelegateValue.of(StateJson.mapper.readTree("""{"code":"n1"}"""))
        roundTrip(WvJsonNodeDelegateHeld(nodeValue)).value.name.assert().isEqualTo("n1")
        roundTrip(WvComputedMismatchedHeld("gamma")).id.assert().isEqualTo("gamma")
        roundTrip(WvCustomMismatchedOwner("delta", WvMismatchedKind("delta"))).id.assert().isEqualTo("delta")
        roundTrip(WvCustomPropMismatchedHeld("eps", WvMismatchedKindHeld(WvMismatchedKind("eps"))))
            .id.assert().isEqualTo("eps")

        val declared = setOf(
            WvPropCreatorValue::class.java.name,
            WvDefaultAndScalarValue::class.java.name,
            WvMapDelegateValue::class.java.name,
            WvJsonNodeDelegateValue::class.java.name,
            WvMismatchedKind::class.java.name,
            WvCustomMismatchedOwner::class.java.name,
        )
        listOf(
            WvPropCreatorHeld::class.java,
            WvDefaultAndScalarHeld::class.java,
            WvMapDelegateHeld::class.java,
            WvJsonNodeDelegateHeld::class.java,
            WvComputedMismatchedHeld::class.java,
            WvCustomMismatchedOwner::class.java,
            WvCustomPropMismatchedHeld::class.java,
        ).forEach { type ->
            listOf(false, true).forEach { command ->
                refusalOf(type, command, declared).assert()
                    .describedAs("${type.simpleName}, command=$command")
                    .isNull()
            }
        }
    }

    @Test
    fun `list-valued any-getter and JsonValue paired with JsonNode reader are not falsely refused`() {
        val mapper = StateJson.mapper
        val listNodeEntries = WvListJsonNodeAnySetter("id-1").apply {
            put("a", mapper.readTree("""[{"sku":"s1"}]"""))
        }
        val readEntries = mapper.readValue(
            mapper.writeValueAsString(listNodeEntries),
            WvListJsonNodeAnySetter::class.java,
        )
        readEntries.entries()["a"]?.single()?.sku.assert().isEqualTo("s1")

        val listValued = WvListJsonNodeValued(WvListJsonNodeValue.of(mapper.readTree("""[{"sku":"s2"}]""")))
        val readValued = mapper.readValue(
            mapper.writeValueAsString(listValued),
            WvListJsonNodeValued::class.java,
        )
        readValued.items.json().single().sku.assert().isEqualTo("s2")

        listOf(
            WvListJsonNodeAnySetter::class.java,
            WvListOfJsonNodeAnySetter::class.java,
            WvListJsonNodeValued::class.java,
        ).forEach { type ->
            listOf(false, true).forEach { command ->
                refusalOf(type, command).assert().describedAs("${type.simpleName}, command=$command").isNull()
            }
            UnheldStateMembers.problems("s", type, WrittenModels()).assert().isEmpty()
            UnheldEventMembers.problems("e", type, WrittenModels()).assert().isEmpty()
        }
    }

    @Test
    fun `holder allowGetters ignoral on a JsonValue wrapper still round-trips the inner property`() {
        val mapper = StateJson.mapper
        val orig = WvHolderAllowGettersValued(WvHolderLineValue(WvHolderLine("s1").apply { attempts = 3 }))
        val readBack = mapper.readValue(mapper.writeValueAsString(orig), WvHolderAllowGettersValued::class.java)
        readBack.line.line.attempts.assert().isEqualTo(3)

        unheldOf(WvHolderAllowGettersValued::class.java, WvHolderLine::class.java, event = false).assert().isEmpty()
        unheldOf(WvHolderAllowGettersValued::class.java, WvHolderLine::class.java, event = true).assert().isEmpty()
    }

    private companion object {
        val stored = listOf(ValueClassPayload.STATE, ValueClassPayload.EVENT, ValueClassPayload.COMMAND)

        val parts = listOf(
            Place(WvPartDirect::class.java, ".held"),
            Place(WvPartBoxed::class.java, ".box"),
            Place(WvPartValued::class.java, ".valued", WvPartValue::class.java),
            Place(WvPartEntries::class.java, "{}"),
        )

        val readOnly = listOf(
            Place(WvReadOnlyDirect::class.java, ".held"),
            Place(WvReadOnlyBoxed::class.java, ".box"),
            Place(WvReadOnlyValued::class.java, ".valued", WvReadOnlyValue::class.java),
            Place(WvReadOnlyEntries::class.java, "{}"),
        )

        val deep = Place(WvReadOnlyDeep::class.java, ".all[]")

        val ignored = listOf(
            Place(WvIgnoredDirect::class.java, ".held"),
            Place(WvIgnoredBoxed::class.java, ".box"),
            Place(WvIgnoredValued::class.java, ".valued", WvIgnoredValue::class.java),
            Place(WvIgnoredEntries::class.java, "{}"),
        )

        val unpaired = listOf(
            Place(WvUnpairedDirect::class.java, ".held"),
            Place(WvUnpairedBoxed::class.java, ".box"),
            Place(WvUnpairedValued::class.java, ".valued", WvUnpairedValue::class.java),
            Place(WvUnpairedEntries::class.java, "{}"),
        )

        val filled = listOf(
            Place(WvFilledDirect::class.java, ".held"),
            Place(WvFilledBoxed::class.java, ".box"),
            Place(WvFilledValued::class.java, ".valued", WvFilledValue::class.java),
            Place(WvFilledEntries::class.java, "{}"),
        )
    }
}
