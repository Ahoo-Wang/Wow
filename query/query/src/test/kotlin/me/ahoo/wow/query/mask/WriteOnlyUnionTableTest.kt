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

package me.ahoo.wow.query.mask

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * The build and the read side decide a write-only removal by two derivations (#7711, D503 ⑫): the build's walk
 * (`SensitiveSchemas.removals`, which `manifest-tools` asks) refuses early, and the read side decides where it joins a
 * union's alternatives, refusing where it compiles the payload's model. This table holds the two together, one row a
 * shape: the generated shapes, the shapes the reviews named of a union or a null alternative, and the probes'. Where
 * they differ, the row says which way and why it is closed. No row reads "the build accepts, the read answers the
 * value", and none loses a readable value (a one-position tuple of no `items`, `items: true` or `items: null` whose
 * prefix removes a write-only property is refused on the read side too, #7747). One shape a review named is not here:
 * a typed map beside a property whose name no query path takes (#7746), which is no union and which
 * `WriteOnlyUnqueriedNamesTest` shows.
 *
 * A stored value holds write-only values `W…` and readable ones `R…`: a read decides a removal when it answers no `W`
 * and every `R`, through the read's mask and the writer's.
 *
 * The build's verdict is `SensitiveSchemas.removals` for a state, with the build's own segment rule
 * (`QueryField.isSegment`), as `manifest-tools`' `UnmaskableSensitives.writeOnly` asks it. That entry is not on this
 * module's class path (`:query` does not depend on `:manifest-tools`), and what it adds is left out here: its cycle
 * walk, which refuses a recursive type that holds a write-only value. No row here is recursive.
 */
class WriteOnlyUnionTableTest {
    private enum class Build { ACCEPTS, REFUSES }

    /** A read refuses the schema, decides each removal, answers a write-only value, loses a readable one, or fails. */
    private enum class Read { DECIDES, REFUSES, ANSWERS, OVER_REMOVES, FAILS_AT_RESPONSE }

    /** One shape: the state property `v`'s [schema] among [defs], the [stored] values of `v`, and the two verdicts. */
    private class Row(
        val schema: Map<String, Any?>,
        val stored: List<String>,
        val build: Build,
        val read: Read,
        val defs: Map<String, Any?> = emptyMap(),
    )

    private val pin = mapOf("type" to "string", "writeOnly" to true)
    private val string = mapOf("type" to "string")

    private fun cls(name: String, vararg properties: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "x-wow-class" to "shop.$name", "properties" to mapOf(*properties))

    private fun ref(name: String) = mapOf("\$ref" to Manifest.schemaRef(name))

    private fun list(items: Any?) = mapOf("type" to "array", "items" to items)

    private fun map(values: Any?) = mapOf("type" to "object", "additionalProperties" to values)

    private fun oneOf(vararg alternatives: Any?) = mapOf("oneOf" to listOf(*alternatives))

    private fun anyOf(vararg alternatives: Any?) = mapOf("anyOf" to listOf(*alternatives))

    private fun tuple(vararg positions: Any?) = mapOf("type" to "array", "prefixItems" to listOf(*positions))

    private val card = cls("Card", "number" to pin, "last4" to string)
    private val note = cls("Note", "number" to string, "text" to string)
    private val memo = cls("Memo", "memo" to string)

    /** The shapes the generator writes for Kotlin classes, the write-only mark declared on one of their properties. */
    private fun generated(): Map<String, Row> = mapOf(
        "a class's property" to Row(ref("Card"), listOf("""{"number":"W1","last4":"R1"}"""), Build.ACCEPTS, Read.DECIDES),
        "a list of classes" to Row(list(ref("Card")), listOf("""[{"number":"W1","last4":"R1"}]"""), Build.ACCEPTS, Read.DECIDES),
        "a map of classes" to Row(map(ref("Card")), listOf("""{"k":{"number":"W1","last4":"R1"}}"""), Build.ACCEPTS, Read.DECIDES),
        "a nullable reference" to
            Row(anyOf(mapOf("type" to "null"), ref("Card")), listOf("""{"number":"W1","last4":"R1"}""", "null"), Build.ACCEPTS, Read.DECIDES),
        "a declared name beside a typed map" to Row(
            cls("Tags", "secret" to pin, "label" to string) + ("additionalProperties" to string),
            listOf("""{"secret":"W1","label":"R1","other":"R2"}"""),
            Build.ACCEPTS,
            Read.DECIDES,
        ),
        "an any-getter's class" to Row(
            cls("Bag", "secret" to pin) + ("additionalProperties" to true),
            listOf("""{"secret":"W1","other":"R1"}"""),
            Build.ACCEPTS,
            Read.DECIDES,
        ),
        "a sealed type's data object beside a subtype that removes" to Row(
            oneOf(card, mapOf("type" to "object", "x-wow-class" to "shop.None")),
            listOf("{}"),
            Build.REFUSES,
            Read.REFUSES,
        ),
    )

    /**
     * The forms the generator writes for a sealed type whose base property `pin` (`val pin: String` of the sealed
     * type, which each subtype overrides) a declared schema marks write-only: copied into each subtype's own properties,
     * so it lies below the union in each form that has one. Without `@JsonTypeInfo` the type is its base class alone.
     * The wrapper's ids are named by `@JsonTypeName`: a nested class's default id (`Outer${'$'}Inner`) is a name no query
     * path takes, below which the build refuses a write-only property for any payload.
     */
    private val polymorphic: Map<String, Map<String, Any?>> = mapOf(
        "without @JsonTypeInfo" to """{"type":"object","properties":{"pin":$PIN},"required":["pin"],""" +
            """"x-wow-class":"shop.Untyped"}""",
        "its id a property (PROPERTY)" to """{"anyOf":[""" +
            """{"allOf":[{"type":"object","properties":{"last4":$STRING,"pin":$PIN},"required":["last4","pin"],""" +
            """"x-wow-class":"shop.P${'$'}Card"},{"type":"object","properties":{"kind":{"const":"P${'$'}Card"}},""" +
            """"required":["kind"]}],"x-wow-class":"shop.P${'$'}Card"},""" +
            """{"allOf":[{"type":"object","properties":{"pin":$PIN,"text":$STRING},"required":["pin","text"],""" +
            """"x-wow-class":"shop.P${'$'}Note"},{"type":"object","properties":{"kind":{"const":"P${'$'}Note"}},""" +
            """"required":["kind"]}],"x-wow-class":"shop.P${'$'}Note"}],"x-wow-class":"shop.P"}""",
        "its id a tuple's first position (WRAPPER_ARRAY)" to """{"anyOf":[""" +
            """{"type":"array","prefixItems":[{"type":"string","const":"A${'$'}Card"},{"type":"object",""" +
            """"properties":{"last4":$STRING,"pin":$PIN},"required":["last4","pin"],"x-wow-class":"shop.A${'$'}Card"}],""" +
            """"x-wow-class":"shop.A${'$'}Card"},""" +
            """{"type":"array","prefixItems":[{"type":"string","const":"A${'$'}Note"},{"type":"object",""" +
            """"properties":{"pin":$PIN,"text":$STRING},"required":["pin","text"],"x-wow-class":"shop.A${'$'}Note"}],""" +
            """"x-wow-class":"shop.A${'$'}Note"}],"x-wow-class":"shop.A"}""",
        "its id a wrapper's name (WRAPPER_OBJECT)" to """{"anyOf":[""" +
            """{"type":"object","properties":{"OCard":{"type":"object","properties":{"last4":$STRING,"pin":$PIN},""" +
            """"required":["last4","pin"],"x-wow-class":"shop.OCard"}},"required":["OCard"],""" +
            """"x-wow-class":"shop.OCard"},""" +
            """{"type":"object","properties":{"ONote":{"type":"object","properties":{"pin":$PIN,"text":$STRING},""" +
            """"required":["pin","text"],"x-wow-class":"shop.ONote"}},"required":["ONote"],""" +
            """"x-wow-class":"shop.ONote"}],"x-wow-class":"shop.O"}""",
    ).mapValues { (_, json) -> schemaOf(json) }

    /** A value of each [polymorphic] form, as Jackson writes it, its `pin` stored `W1`. */
    private val polymorphicValues: Map<String, String> = mapOf(
        "without @JsonTypeInfo" to """{"pin":"W1"}""",
        "its id a property (PROPERTY)" to """{"kind":"P${'$'}Note","pin":"W1","text":"R1"}""",
        "its id a tuple's first position (WRAPPER_ARRAY)" to """["A${'$'}Note",{"pin":"W1","text":"R1"}]""",
        "its id a wrapper's name (WRAPPER_OBJECT)" to """{"ONote":{"pin":"W1","text":"R1"}}""",
    )

    /** A state of each [polymorphic] form: taken where no union is above `pin`, else refused by both. */
    private fun generatedForms(): Map<String, Row> = polymorphic.mapKeys { (form, _) -> "a sealed type, $form" }
        .mapValues { (name, schema) ->
            val form = name.removePrefix("a sealed type, ")
            val taken = form == "without @JsonTypeInfo"
            Row(
                schema,
                listOf(checkNotNull(polymorphicValues[form])),
                if (taken) Build.ACCEPTS else Build.REFUSES,
                if (taken) Read.DECIDES else Read.REFUSES,
            )
        }

    /** The several kinds one `type` names, or a schema without `type` holding the keywords of both, read as a union. */
    private fun severalKinds(): Map<String, Row> {
        val named = mapOf("pin" to pin, "a" to string)
        return mapOf(
            "an object or an array, by its type" to Row(
                mapOf("type" to listOf("object", "array"), "properties" to named, "items" to string),
                listOf("""{"pin":"W1","a":"R1"}""", """["R2"]"""),
                Build.REFUSES,
                Read.REFUSES,
            ),
            "an object or a string, by its type" to Row(
                mapOf("type" to listOf("object", "string"), "properties" to named),
                listOf("""{"pin":"W1","a":"R1"}""", """"R2""""),
                Build.REFUSES,
                Read.REFUSES,
            ),
            "an object or an array, by its keywords" to Row(
                mapOf("properties" to named, "items" to string),
                listOf("""{"pin":"W1","a":"R1"}""", """["R2"]"""),
                Build.REFUSES,
                Read.REFUSES,
            ),
            "an object or null, by its type" to Row(
                mapOf("type" to listOf("object", "null"), "properties" to named),
                listOf("""{"pin":"W1","a":"R1"}""", "null"),
                Build.ACCEPTS,
                Read.DECIDES,
            ),
        )
    }

    /** A null alternative or a tuple's `items` in the spellings the reader folds: no union to it. */
    private fun spellings(): Map<String, Row> {
        val stored = listOf("""{"number":"W1","last4":"R1"}""", "null")
        val tuple = listOf("""[{"number":"W1","last4":"R1"}]""")
        val tupleRest = listOf("""[{"number":"W1","last4":"R1"},{"number":"R2"}]""")
        fun refusedTuple(schema: Map<String, Any?>, values: List<String> = tupleRest) =
            Row(schema, values, Build.REFUSES, Read.REFUSES)
        return mapOf(
            "a null alternative written as a type list" to
                Row(oneOf(card, mapOf("type" to listOf("null"))), stored, Build.ACCEPTS, Read.DECIDES),
            // The walk reads no reference nor part to tell a null alternative: it counts one, and refuses earlier.
            "a null alternative by a reference" to
                Row(oneOf(card, ref("Null")), stored, Build.REFUSES, Read.DECIDES, mapOf("Null" to mapOf("type" to "null"))),
            "a null alternative as a part" to
                Row(oneOf(card, mapOf("allOf" to listOf(mapOf("type" to "null")))), stored, Build.REFUSES, Read.DECIDES),
            "a tuple whose items are false" to
                Row(tuple(card) + ("items" to false), tuple, Build.ACCEPTS, Read.DECIDES),
            // No `items`, `items: null`, or `items: true` allows any value after the prefix: when the sole prefix
            // removes a write-only name, the read side refuses the union rather than over-removing later elements (#7747).
            "a tuple of no items" to refusedTuple(tuple(card)),
            // An `items` of JSON null, the key present, is read as an absent one: any value after the prefix.
            "a tuple whose items are null" to refusedTuple(tuple(card) + ("items" to null)),
            // A property write-only in its one alternative not null, by either spelling of null: removed by its name.
            "a write-only alternative beside a null written as a type list" to
                Row(oneOf(pin, mapOf("type" to listOf("null"))), listOf(""""W1"""", "null"), Build.ACCEPTS, Read.DECIDES),
            "a tuple whose items are true" to refusedTuple(tuple(card) + ("items" to true)),
            "a tuple of no items with nested removal in property" to
                refusedTuple(tuple(cls("ByCard", "card" to card)), listOf("""[{"card":{"number":"W1"}},{"card":{"number":"R2"}}]""")),
            "a tuple of no items with nested removal in list" to
                refusedTuple(tuple(list(card)), listOf("""[[{"number":"W1"}],[{"number":"R2"}]]""")),
            "a tuple of no items with nested removal in map" to
                refusedTuple(tuple(map(card)), listOf("""[{"k":{"number":"W1"}},{"k":{"number":"R2"}}]""")),
            "a tuple of no items without any removal stays an array of that position" to
                Row(tuple(note), listOf("""[{"number":"R1","text":"R2"}]"""), Build.ACCEPTS, Read.DECIDES),
        )
    }

    /** The shapes the four review rounds named. */
    private fun reviewed(): Map<String, Row> {
        fun refused(schema: Map<String, Any?>, stored: String) =
            Row(schema, listOf(stored), Build.REFUSES, Read.REFUSES)
        return mapOf(
            "alternatives that agree" to refused(oneOf(card, cls("Pan", "number" to pin)), """{"number":"W1"}"""),
            "alternatives that disagree" to refused(oneOf(card, note), """{"number":"R1"}"""),
            "a disagreement one level down" to
                refused(oneOf(cls("ByCard", "card" to card), cls("ByNote", "card" to note)), """{"card":{"number":"R1"}}"""),
            "a map beside a removing object" to refused(oneOf(card, map(string)), """{"number":"R1"}"""),
            "an open map one level down" to
                refused(oneOf(cls("ByCard", "card" to card), cls("ByMap", "card" to map(string))), """{"card":{"number":"R1"}}"""),
            "a map of the removing class beside an object's map" to
                refused(oneOf(cls("A", "card" to map(string)), map(card)), """{"card":{"number":"R1"}}"""),
            "a class of no type beside a removal" to refused(oneOf(card, mapOf("x-wow-class" to "shop.X")), """{"number":"R1"}"""),
            "a sibling held" to refused(
                oneOf(cls("Password", "secret" to pin), cls("Mfa", "primary" to cls("Primary", "secret" to pin))),
                """{"secret":"W1"}""",
            ),
            "an array of scalars beside a removal one level down" to refused(
                oneOf(cls("Keys", "secret" to list(string)), cls("Pwd", "secret" to cls("Secret", "value" to pin))),
                """{"secret":["R1"]}""",
            ),
            "a tuple of a map and a removing class" to refused(tuple(map(string), card), """[{"number":"R1"},{"number":"W1"}]"""),
            "a free map in another subtype" to
                refused(oneOf(card, cls("Attrs", "attributes" to map(string))), """{"attributes":{"number":"R1"}}"""),
            "a removing object beside a list" to refused(oneOf(card, list(string)), """["R1"]"""),
            "a removing object beside a scalar" to refused(oneOf(card, string), """"R1""""),
            // A mark on one alternative of a property not write-only as a whole marks no property: no name to remove.
            "a write-only mark on one alternative" to refused(oneOf(pin, mapOf("type" to "integer")), """"W1""""),
        )
    }

    /** The shapes this lane's probes found: a tuple of one position and `items`, and a union beside an object's names. */
    private fun probed(): Map<String, Row> = mapOf(
        "a tuple's position that removes, its items readable" to Row(
            mapOf("type" to "array", "prefixItems" to listOf(card), "items" to note),
            listOf("""[{"number":"W1","last4":"R1"},{"number":"R2","text":"R3"}]"""),
            Build.REFUSES,
            Read.REFUSES,
        ),
        "a tuple's position readable, its items removing" to Row(
            mapOf("type" to "array", "prefixItems" to listOf(note), "items" to card),
            listOf("""[{"number":"R1","text":"R2"},{"number":"W1","last4":"R3"}]"""),
            Build.REFUSES,
            Read.REFUSES,
        ),
        "a tuple whose items hold a map where its position removes" to Row(
            mapOf("type" to "array", "prefixItems" to listOf(cls("ByCard", "card" to card)), "items" to cls("ByMap", "card" to map(string))),
            listOf("""[{"card":{"number":"W1"}},{"card":{"number":"R1"}}]"""),
            Build.REFUSES,
            Read.REFUSES,
        ),
        // The build counts anyOf and oneOf together, two alternatives; the reader reads each list of one as one value and
        // merges the two as parts of one object, so a removal is decided there: the build refuses earlier, closed.
        "one alternative in anyOf and one in oneOf" to Row(
            mapOf("anyOf" to listOf(card), "oneOf" to listOf(cls("K", "k" to string))),
            listOf("""{"number":"W1","last4":"R1","k":"R2"}"""),
            Build.REFUSES,
            Read.DECIDES,
        ),
        // No union lies above the name, so the build takes it; the reader refuses an object merged with a union, a
        // write-only name or not: the read fails closed.
        "a write-only name beside a union in one object" to Row(
            mapOf("type" to "object", "properties" to mapOf("pin" to pin, "tag" to string), "oneOf" to listOf(note, memo)),
            listOf("""{"pin":"W1","tag":"R1","text":"R2"}"""),
            Build.ACCEPTS,
            Read.REFUSES,
        ),
        "a write-only name in a part beside a union" to Row(
            mapOf("allOf" to listOf(mapOf("properties" to mapOf("pin" to pin)), oneOf(note, memo))),
            listOf("""{"pin":"W1","text":"R1"}"""),
            Build.ACCEPTS,
            Read.REFUSES,
        ),
        "a write-only name beside a reference to a union" to Row(
            mapOf("\$ref" to Manifest.schemaRef("U"), "properties" to mapOf("pin" to pin)),
            listOf("""{"pin":"W1","text":"R1"}"""),
            Build.ACCEPTS,
            Read.REFUSES,
            defs = mapOf("U" to oneOf(note, memo)),
        ),
    )

    private fun manifestOf(row: Row) =
        ManifestFixtures.stateManifest(mapOf("v" to row.schema), extra = mapOf("Card" to card) + row.defs)

    private fun buildOf(row: Row): Build {
        val manifest = manifestOf(row)
        val problems =
            SensitiveSchemas.removals(ref("State"), manifest.defs, "state", unions = true) { QueryField.isSegment(it) }
        return if (problems.isEmpty()) Build.ACCEPTS else Build.REFUSES
    }

    /** The read side's verdict: refused where its model is compiled, else what a read and a writer's mask answer. */
    private fun readOf(row: Row): Read {
        val manifest = manifestOf(row)
        try {
            runBlocking { ManifestFixtures.schemaOf(ManifestQuerySchemaSource(manifest)) }
        } catch (_: QuerySchemaConflictException) {
            return Read.REFUSES
        }
        val masks = PayloadMasks(manifest)
        val answers = runCatching { answersOf(masks, row) }.getOrElse { return Read.FAILS_AT_RESPONSE }
        val readable = Regex("\"(R\\d+)\"")
        return when {
            answers.any { (_, answer) -> "\"W" in answer } -> Read.ANSWERS
            answers.any { (stored, answer) -> readable.findAll(stored).any { it.value !in answer } } ->
                Read.OVER_REMOVES
            else -> Read.DECIDES
        }
    }

    /** Each stored value of [row] with what a read and a writer's mask answer for it. */
    private fun answersOf(masks: PayloadMasks, row: Row): List<Pair<String, String>> =
        row.stored.flatMap { value ->
            val state = WowJson.mapper.readTree("""{"v":$value}""")
            listOf(
                masks.state(ManifestFixtures.ORDER, state.deepCopy()).toString(),
                // No writer's mask publishes the state as it is.
                (masks.stateMaskOf(ManifestFixtures.ORDER, revealsDisplay = false)?.invoke(state.deepCopy()) ?: state)
                    .toString(),
            ).map { value to it }
        }

    @Test
    fun `the build and the read side decide each shape as the table says`() {
        val rows = generated() + generatedForms() + severalKinds() + spellings() + reviewed() + probed()
        val verdicts = rows.mapValues { (_, row) -> buildOf(row) to readOf(row) }
        verdicts.assert().isEqualTo(rows.mapValues { (_, row) -> row.build to row.read })
        verdicts.values.assert().noneMatch { (build, read) -> build == Build.ACCEPTS && read == Read.ANSWERS }
            .noneMatch { (build, read) -> build == Build.ACCEPTS && read == Read.OVER_REMOVES }
    }

    /** The body a schedule of a command of schema [schema] answers for [command], read and published. */
    private fun scheduled(schema: Map<String, Any?>, command: String): List<String> {
        val type = ManifestFixtures.ORDER
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    type.context,
                    aggregates = listOf(
                        AggregateManifest(
                            type.name,
                            state = StateManifest(Manifest.schemaRef("Card")),
                            commands = listOf(CommandManifest("Charge", schema = Manifest.schemaRef("Charge"))),
                        ),
                    ),
                ),
            ),
            defs = mapOf("Card" to card, "Charge" to mapOf("type" to "object", "properties" to mapOf("v" to schema))),
        )
        val masks = PayloadMasks(manifest)
        val event = """{"commandType":"${type.context}.${type.name}.Charge","command":{"v":$command}}"""
        return listOf(
            masks.event(type, Schedules.SCHEDULE_SET, 1, WowJson.mapper.readTree(event))["command"].toString(),
            checkNotNull(masks.eventMaskOf(type, Schedules.SCHEDULE_SET, revealsDisplay = false)).written(
                WowJson.mapper.readTree(event),
            )["command"].toString(),
        )
    }

    @Test
    fun `a scheduled command of each generated form is answered null below a union, and decided without one`() {
        polymorphic.mapValues { (form, schema) -> scheduled(schema, checkNotNull(polymorphicValues[form])) }.assert()
            .isEqualTo(
                mapOf(
                    "without @JsonTypeInfo" to listOf("""{"v":{}}""", """{"v":{}}"""),
                    "its id a property (PROPERTY)" to listOf("null", "null"),
                    "its id a tuple's first position (WRAPPER_ARRAY)" to listOf("null", "null"),
                    "its id a wrapper's name (WRAPPER_OBJECT)" to listOf("null", "null"),
                ),
            )
    }

    @Test
    fun `a scheduled command is answered null where the read side does not decide its removal, as it reads it`() {
        val tuple = mapOf("type" to "array", "prefixItems" to listOf(card), "items" to note)
        scheduled(tuple, """[{"number":"W1","last4":"R1"}]""").assert().containsOnly("null")
        val openTuple = mapOf("type" to "array", "prefixItems" to listOf(card))
        scheduled(openTuple, """[{"number":"W1","last4":"R1"},{"number":"R2"}]""").assert().containsOnly("null")
        val parts = mapOf("anyOf" to listOf(card), "oneOf" to listOf(cls("K", "k" to string)))
        scheduled(parts, """{"number":"W1","last4":"R1","k":"R2"}""").assert()
            .containsOnly("""{"v":{"last4":"R1","k":"R2"}}""")
    }

    private companion object {
        const val STRING = """{"type":"string"}"""
        const val PIN = """{"type":"string","writeOnly":true}"""

        @Suppress("UNCHECKED_CAST")
        fun schemaOf(json: String): Map<String, Any?> =
            WowJson.mapper.readValue(json, Map::class.java) as Map<String, Any?>
    }
}
