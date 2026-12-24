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
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** The classification table of [SchemaCompatibility]: each schema change kind, additive or breaking. */
class SchemaCompatibilityTest {
    companion object {
        private val STRING = mapOf("type" to "string")
        private val NUMBER = mapOf("type" to "number")
        private val ARRAY = mapOf("type" to "array")
        private val NULLABLE_INTEGER = mapOf("type" to listOf("integer", "null"))

        private fun obj(vararg properties: Pair<String, Any?>, required: List<String> = emptyList()): Map<String, Any?> =
            mapOf("type" to "object", "properties" to mapOf(*properties), "required" to required)

        private fun row(name: String, old: Any?, new: Any?, vararg expected: String): Arguments =
            Arguments.of(name, old, new, expected.toList())

        /** Each row: the baseline schema, the current one, and the expected changes as `KIND path: description`. */
        @JvmStatic
        @Suppress("LongMethod") // The table.
        fun table(): List<Arguments> = listOf(
            row("no change", obj("a" to STRING), obj("a" to STRING)),
            row("field removed", obj("a" to STRING, "b" to STRING), obj("a" to STRING), "BREAKING s.b: field removed"),
            row(
                "optional field added",
                obj("a" to STRING),
                obj("a" to STRING, "b" to STRING),
                "ADDITIVE s.b: optional field added",
            ),
            row(
                "required field added",
                obj("a" to STRING),
                obj("a" to STRING, "b" to STRING, required = listOf("b")),
                "BREAKING s.b: required field added",
            ),
            row(
                "field made required",
                obj("a" to STRING),
                obj("a" to STRING, required = listOf("a")),
                "BREAKING s.a: field made required",
            ),
            row(
                "field made optional",
                obj("a" to STRING, required = listOf("a")),
                obj("a" to STRING),
                "ADDITIVE s.a: field made optional",
            ),
            row(
                "nullability removed",
                mapOf("type" to listOf("string", "null")),
                STRING,
                "BREAKING s: type narrowed from [null, string] to [string]",
            ),
            row(
                "nullability added",
                STRING,
                mapOf("type" to listOf("string", "null")),
                "ADDITIVE s: type widened from [string] to [null, string]",
            ),
            row(
                "number narrowed to integer",
                mapOf("type" to "number"),
                mapOf("type" to "integer"),
                "BREAKING s: type narrowed from [number] to [integer]",
                "BREAKING s: range changed from no format (a Double) to no format (a BigInteger): a BigInteger reads no Double, which Wow's JSON always writes with a point or an exponent",
            ),
            row(
                "integer widened to number",
                mapOf("type" to "integer"),
                mapOf("type" to "number"),
                "ADDITIVE s: type widened from [integer] to [number]",
                "BREAKING s: range changed from no format (a BigInteger) to no format (a Double): a Double rounds a BigInteger past 2^53",
            ),
            row(
                "type changed",
                STRING,
                mapOf("type" to "boolean"),
                "BREAKING s: type narrowed from [string] to [boolean]"
            ),
            row("any narrowed", emptyMap<String, Any?>(), STRING, "BREAKING s: type narrowed from any to [string]"),
            row("any widened", STRING, emptyMap<String, Any?>(), "ADDITIVE s: type widened from [string] to any"),
            row(
                "enum value removed",
                STRING + ("enum" to listOf("A", "B")),
                STRING + ("enum" to listOf("A")),
                "BREAKING s: enum value B removed",
            ),
            row(
                "enum value added",
                STRING + ("enum" to listOf("A")),
                STRING + ("enum" to listOf("A", "B")),
                "ADDITIVE s: enum value B added",
            ),
            row(
                "enum imposed",
                STRING,
                STRING + ("enum" to listOf("A")),
                "BREAKING s: values restricted to the enum [A]"
            ),
            row("enum lifted", STRING + ("enum" to listOf("A")), STRING, "ADDITIVE s: enum lifted"),
            row(
                "array item narrowed",
                mapOf("type" to "array", "items" to mapOf("type" to "number")),
                mapOf("type" to "array", "items" to mapOf("type" to "integer")),
                "BREAKING s[]: type narrowed from [number] to [integer]",
                "BREAKING s[]: range changed from no format (a Double) to no format (a BigInteger): a BigInteger reads no Double, which Wow's JSON always writes with a point or an exponent",
            ),
            row(
                "map value field removed",
                mapOf("type" to "object", "additionalProperties" to obj("a" to STRING)),
                mapOf("type" to "object", "additionalProperties" to obj()),
                "BREAKING s{}.a: field removed",
            ),
            row(
                "additional properties refused",
                mapOf("type" to "object"),
                mapOf("type" to "object", "additionalProperties" to false),
                "BREAKING s{}: no value accepted any more",
            ),
            row(
                "additional properties accepted",
                mapOf("type" to "object", "additionalProperties" to false),
                mapOf("type" to "object"),
                "ADDITIVE s{}: values accepted",
            ),
            row(
                "alternative removed",
                mapOf("anyOf" to listOf(STRING, mapOf("type" to "integer"))),
                mapOf("anyOf" to listOf(STRING)),
                "BREAKING s.anyOf[1]: alternative no longer accepted",
            ),
            row(
                "alternative added",
                mapOf("oneOf" to listOf(STRING)),
                mapOf("oneOf" to listOf(STRING, mapOf("type" to "integer"))),
                "ADDITIVE s.oneOf[1]: alternative added",
            ),
            row(
                "alternatives imposed",
                emptyMap<String, Any?>(),
                mapOf("anyOf" to listOf(STRING)),
                "BREAKING s.anyOf[0]: alternative no longer accepted",
                "ADDITIVE s.anyOf[0]: alternative added",
            ),
            row("format imposed", STRING, STRING + ("format" to "date"), "BREAKING s: format date imposed"),
            row("format lifted", STRING + ("format" to "date"), STRING, "ADDITIVE s: format date lifted"),
            // A numeric format is a range of its type: an input that refuses a number old clients sent breaks.
            row(
                "numeric format imposed",
                mapOf("type" to "integer"),
                mapOf("type" to "integer", "format" to "int64"),
                "BREAKING s: range changed from no format (a BigInteger) to int64 (a Long): a Long cannot hold every BigInteger",
            ),
            row(
                "Long narrowed to Int",
                mapOf("type" to "integer", "format" to "int64"),
                mapOf("type" to "integer", "format" to "int32"),
                "BREAKING s: range changed from int64 (a Long) to int32 (an Int): an Int cannot hold every Long",
            ),
            row(
                "Int widened to Long",
                mapOf("type" to "integer", "format" to "int32"),
                mapOf("type" to "integer", "format" to "int64"),
                "ADDITIVE s: range changed from int32 (an Int) to int64 (a Long)",
            ),
            row(
                "numeric format lifted",
                mapOf("type" to "integer", "format" to "int64"),
                mapOf("type" to "integer"),
                "ADDITIVE s: range changed from int64 (a Long) to no format (a BigInteger)",
            ),
            row(
                "Double narrowed to Float",
                NUMBER,
                NUMBER + ("format" to "float"),
                "BREAKING s: range changed from no format (a Double) to float (a Float): a Float rounds a Double's digits, and reads one past its range as an infinity",
            ),
            row(
                "numeric formats neither holding the other",
                NUMBER + ("format" to "int64"),
                NUMBER + ("format" to "float"),
                "BREAKING s: range changed from int64 (a Long) to float (a Float): a Float rounds a Long past 2^24",
            ),
            row(
                "Long widened to BigDecimal",
                mapOf("type" to "integer", "format" to "int64"),
                mapOf("type" to "number", "format" to "decimal"),
                "ADDITIVE s: type widened from [integer] to [number]",
                "ADDITIVE s: range changed from int64 (a Long) to decimal (a BigDecimal)",
            ),
            // The Jakarta constraints of a command's field (decision D380): a tighter one is breaking for the
            // input old clients send, a looser one additive (D349 ③).
            row("minLength imposed", STRING, STRING + ("minLength" to 1), "BREAKING s: minLength 1 imposed"),
            row(
                "minLength raised",
                STRING + ("minLength" to 1),
                STRING + ("minLength" to 3),
                "BREAKING s: minLength raised from 1 to 3",
            ),
            row(
                "maxLength raised",
                STRING + ("maxLength" to 8),
                STRING + ("maxLength" to 16),
                "ADDITIVE s: maxLength raised from 8 to 16",
            ),
            row(
                "exclusiveMinimum imposed",
                NUMBER,
                NUMBER + ("exclusiveMinimum" to 0),
                "BREAKING s: exclusiveMinimum 0 imposed",
            ),
            row(
                "maximum lowered",
                NUMBER + ("maximum" to 10),
                NUMBER + ("maximum" to 9.5),
                "BREAKING s: maximum lowered from 10 to 9.5",
            ),
            row(
                "minimum lowered",
                NUMBER + ("minimum" to 1),
                NUMBER + ("minimum" to 0),
                "ADDITIVE s: minimum lowered from 1 to 0",
            ),
            row("minItems the same number", ARRAY + ("minItems" to 1), ARRAY + ("minItems" to 1.0)),
            row(
                "pattern changed",
                STRING + ("pattern" to "a"),
                STRING + ("pattern" to "b"),
                "BREAKING s: pattern changed from a to b",
            ),
            row(
                "query semantics changed",
                STRING + ("x-wow-temporal" to mapOf("unit" to "seconds")),
                STRING,
                "BREAKING s: x-wow-temporal changed from {unit=seconds} to null",
            ),
            row(
                "annotations ignored",
                STRING + ("description" to "a") + ("x-wow-index" to listOf("i")),
                STRING + ("description" to "b"),
            ),
            row(
                "query text marker removed, ignored",
                STRING + ("x-wow-text" to emptyMap<String, Any?>()),
                STRING,
            ),
            row(
                "query text marker added, ignored",
                STRING,
                STRING + ("x-wow-text" to emptyMap<String, Any?>()),
            ),
            row(
                "array class ignored",
                mapOf("type" to "array", "x-wow-class" to "a.B"),
                mapOf("type" to "array", "x-wow-class" to "a.C"),
            ),
            row(
                "set uniqueness imposed",
                mapOf("type" to "array", "x-wow-class" to "a.B"),
                mapOf("type" to "array", "x-wow-class" to "a.C", "uniqueItems" to true),
                "BREAKING s: uniqueItems true imposed",
            ),
            row(
                "set uniqueness lifted",
                mapOf("type" to "array", "uniqueItems" to true),
                mapOf("type" to "array"),
                "ADDITIVE s: uniqueItems true lifted",
            ),
            row(
                "query alias removed",
                obj("a" to STRING + ("x-wow-alias" to listOf("state.x"))),
                obj("a" to STRING),
                "BREAKING s.a: query alias state.x removed",
            ),
            row(
                "query alias added",
                obj("a" to STRING),
                obj("a" to STRING + ("x-wow-alias" to listOf("state.x"))),
                "ADDITIVE s.a: query alias state.x added",
            ),
            row(
                "allOf member changed",
                mapOf("allOf" to listOf(obj("a" to STRING, "b" to STRING), obj("kind" to STRING))),
                mapOf("allOf" to listOf(obj("a" to STRING), obj("kind" to STRING))),
                "BREAKING s.b: field removed",
            ),
            row(
                "allOf member added",
                mapOf("allOf" to listOf(obj("a" to STRING))),
                mapOf("allOf" to listOf(obj("a" to STRING), obj("kind" to STRING, required = listOf("kind")))),
                "BREAKING s.kind: required field added",
            ),
            row(
                "allOf member removed",
                mapOf("allOf" to listOf(obj("a" to STRING), obj("kind" to STRING))),
                mapOf("allOf" to listOf(obj("a" to STRING))),
                "BREAKING s.kind: field removed",
            ),
            row("no value accepted", STRING, false, "BREAKING s: no value accepted any more"),
            row("still no value accepted", false, false),
        )

        private fun changes(
            old: Any?,
            new: Any?,
            queryRoot: Boolean = false,
            oldDefs: Map<String, Any?> = emptyMap(),
            newDefs: Map<String, Any?> = emptyMap(),
        ): List<String> = SchemaCompatibility(oldDefs + ("t" to old), newDefs + ("t" to new))
            .compare("s", "#/\$defs/t", "#/\$defs/t", queryRoot)
            .map { it.toString() }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("table")
    fun `each schema change should be classified`(name: String, old: Any?, new: Any?, expected: List<String>) {
        changes(old, new).assert().describedAs(name).containsExactlyInAnyOrderElementsOf(expected)
    }

    @Test
    fun `a renamed definition of the same shape should be no change`() {
        val item = obj("a" to STRING)
        SchemaCompatibility(
            mapOf("t" to obj("item" to mapOf("\$ref" to "#/\$defs/old.Item")), "old.Item" to item),
            mapOf("t" to obj("item" to mapOf("\$ref" to "#/\$defs/new.Item")), "new.Item" to item),
        ).compare("s", "#/\$defs/t", "#/\$defs/t").assert().isEmpty()
    }

    @Test
    fun `a nullable value should be no change from one of its two forms to the other`() {
        val map = mapOf("type" to "object", "additionalProperties" to mapOf("type" to "integer"))
        // A null alternative beside a reference, as a nullable class is written, and a type union.
        val alternative = obj("m" to mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/M"))))
        val union = obj("m" to map + ("type" to listOf("object", "null")))
        SchemaDirection.entries.forEach { direction ->
            SchemaCompatibility(mapOf("t" to alternative, "M" to map), mapOf("t" to union))
                .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction).assert().isEmpty()
            SchemaCompatibility(mapOf("t" to union), mapOf("t" to alternative, "M" to map))
                .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction).assert().isEmpty()
        }
        // Either form, its value is still compared: here a map's values made nullable.
        val loosened = obj("m" to mapOf("type" to listOf("object", "null"), "additionalProperties" to NULLABLE_INTEGER))
        SchemaCompatibility(mapOf("t" to alternative, "M" to map), mapOf("t" to loosened))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT)
            .map { it.toString() }.assert()
            .containsExactly("BREAKING s.m{}: type widened from [integer] to [integer, null]")
    }

    @Test
    fun `a polymorphic field made nullable should be read as its subtypes and null, of an anyOf or a oneOf`() {
        // A polymorphic definition has no type, only its subtypes: anyOf [null, it] is them and null (#6843).
        val subtypes = listOf(obj("a" to STRING, required = listOf("a")), obj("b" to NUMBER, required = listOf("b")))
        listOf("anyOf", "oneOf").forEach { keyword ->
            val defs = mapOf("C" to mapOf(keyword to subtypes))
            val required = obj("c" to mapOf("\$ref" to "#/\$defs/C"), required = listOf("c"))
            val nullable = obj("c" to mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/C"))))
            changes(required, nullable, oldDefs = defs, newDefs = defs).assert().withFailMessage { keyword }
                .containsExactlyInAnyOrder(
                    "ADDITIVE s.c: field made optional",
                    "ADDITIVE s.c.$keyword[0]: alternative added",
                )
        }
    }

    @Test
    fun `a change behind a reference of an allOf member should be compared, either way it flows`() {
        val subtype = mapOf("allOf" to listOf(obj("p" to mapOf("\$ref" to "#/\$defs/P")), obj("kind" to STRING)))
        val payload = obj("secret" to STRING, required = listOf("secret"))
        val relaxed = obj("secret" to STRING)
        changes(subtype, subtype, oldDefs = mapOf("P" to payload), newDefs = mapOf("P" to relaxed))
            .assert().containsExactly("ADDITIVE s.p.secret: field made optional")
        SchemaCompatibility(mapOf("t" to subtype, "P" to payload), mapOf("t" to subtype, "P" to relaxed))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT)
            .map { it.toString() }.assert().containsExactly("BREAKING s.p.secret: field made optional")
        changes(subtype, subtype, oldDefs = mapOf("P" to payload), newDefs = mapOf("P" to obj()))
            .assert().containsExactly("BREAKING s.p.secret: field removed")
    }

    @Test
    fun `the properties beside a reference should hold with its definition's`() {
        // A recursive subtype: a reference to its class's schema beside its discriminator.
        val node = mapOf("\$ref" to "#/\$defs/N", "type" to "object", "properties" to mapOf("kind" to STRING))
        val children = obj("children" to ARRAY, required = listOf("children"))
        changes(node, node, oldDefs = mapOf("N" to children), newDefs = mapOf("N" to obj()))
            .assert().containsExactly("BREAKING s.children: field removed")
        changes(node, node, oldDefs = mapOf("N" to children), newDefs = mapOf("N" to children)).assert().isEmpty()
    }

    @Test
    fun `what a reference's definition requires should hold beside a required sibling`() {
        // The reference adds a required name and no property: the definition still requires its own.
        val node = mapOf("\$ref" to "#/\$defs/N", "required" to listOf("kind"))
        val strict = obj("a" to STRING, "kind" to STRING, required = listOf("a"))
        val relaxed = obj("a" to STRING, "kind" to STRING)
        fun compared(direction: SchemaDirection) =
            SchemaCompatibility(mapOf("t" to node, "N" to strict), mapOf("t" to node, "N" to relaxed))
                .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction).map { it.toString() }
        compared(SchemaDirection.OUTPUT).assert().containsExactly("BREAKING s.a: field made optional")
        compared(SchemaDirection.INPUT).assert().containsExactly("ADDITIVE s.a: field made optional")
    }

    @Test
    fun `a property both a reference's definition and its siblings declare should hold as both`() {
        // The class declares its discriminator too; the reference narrows it to its constant.
        val node = mapOf("\$ref" to "#/\$defs/N", "properties" to mapOf("kind" to mapOf("const" to "node")))
        val declared = obj("kind" to STRING, required = listOf("kind"))
        changes(node, node, oldDefs = mapOf("N" to declared), newDefs = mapOf("N" to declared)).assert().isEmpty()
        // The definition's own schema of it is still compared, not hidden behind the sibling's constant.
        val retyped = obj("kind" to NUMBER, required = listOf("kind"))
        changes(node, node, oldDefs = mapOf("N" to declared), newDefs = mapOf("N" to retyped))
            .assert().containsExactly("BREAKING s.kind.allOf[0]: type narrowed from [string] to [number]")
    }

    @Test
    fun `a definition that is gone should be read as any value`() {
        changes(obj("a" to STRING), obj("a" to mapOf("\$ref" to "#/\$defs/missing")))
            .assert().containsExactly("ADDITIVE s.a: type widened from [string] to any")
    }

    @Test
    fun `a recursive definition should be compared once per path`() {
        val node = obj("next" to mapOf("\$ref" to "#/\$defs/t"), "value" to STRING)
        val narrowed = obj("next" to mapOf("\$ref" to "#/\$defs/t"), "value" to mapOf("type" to "integer"))
        changes(node, narrowed).assert().containsExactly("BREAKING s.value: type narrowed from [string] to [integer]")
    }

    @Test
    fun `an alternative that still takes the old one's values should report its own changes at its index`() {
        val old = mapOf("anyOf" to listOf(STRING, obj("a" to STRING)))
        val new = mapOf("anyOf" to listOf(STRING, obj("a" to STRING, "b" to STRING)))
        changes(old, new).assert().containsExactly("ADDITIVE s.anyOf[1].b: optional field added")
        // A stored record is read as an input is.
        SchemaCompatibility(mapOf("t" to old), mapOf("t" to new))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.STORED).map { it.toString() }
            .assert().containsExactly("ADDITIVE s.anyOf[1].b: optional field added")
        // Matched by two old alternatives, it reports a change of the same line once.
        val twice = mapOf("anyOf" to listOf(obj("a" to STRING), obj("a" to STRING)))
        changes(twice, mapOf("anyOf" to listOf(obj("a" to STRING, "b" to STRING)))).assert()
            .containsExactly("ADDITIVE s.anyOf[0].b: optional field added")
    }

    @Test
    fun `an output's matched alternative should report its own changes at its index`() {
        val oldAnyOf = mapOf("anyOf" to listOf(STRING, obj("a" to STRING, "b" to STRING)))
        val newAnyOf = mapOf("anyOf" to listOf(STRING, obj("a" to STRING)))
        SchemaCompatibility(mapOf("t" to oldAnyOf), mapOf("t" to newAnyOf))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT).map { it.toString() }
            .assert().containsExactly("ADDITIVE s.anyOf[1].b: optional field removed")

        val oldOneOf = mapOf("oneOf" to listOf(STRING, obj("a" to STRING, "b" to STRING)))
        val newOneOf = mapOf("oneOf" to listOf(STRING, obj("a" to STRING, "c" to STRING)))
        SchemaCompatibility(mapOf("t" to oldOneOf), mapOf("t" to newOneOf))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT).map { it.toString() }
            .assert().containsExactlyInAnyOrder(
                "ADDITIVE s.oneOf[1].b: optional field removed",
                "ADDITIVE s.oneOf[1].c: optional field added",
            )
    }

    @Test
    fun `an alternative of oneOf that may match a value another matches should break what is read`() {
        val integer = mapOf("type" to "integer", "format" to "int32") // An Int, which a number (a Double) holds.
        fun alternatives(keyword: String, vararg types: String) =
            mapOf(keyword to types.map { if (it == "integer") integer else mapOf("type" to it) })
        // 7 matched [integer] alone; with number beside it, it matches two, and oneOf refuses it.
        changes(alternatives("oneOf", "integer"), alternatives("oneOf", "integer", "number")).assert()
            .containsExactlyInAnyOrder(
                "ADDITIVE s.oneOf[1]: alternative added",
                "BREAKING s.oneOf[1]: alternative overlaps alternative 0: a value both accept is refused",
            )
        // An alternative widened into another's type: the widening at its index, and the overlap it makes.
        changes(
            alternatives("oneOf", "integer", "string"),
            mapOf("oneOf" to listOf(integer, mapOf("type" to listOf("number", "string")))),
        ).assert().containsExactly(
            "ADDITIVE s.oneOf[1]: type widened from [string] to [number, string]",
            "BREAKING s.oneOf[1]: alternative overlaps alternative 0: a value both accept is refused",
        )
        // The neighbouring extensions keep every old value matching once: a disjoint oneOf alternative, a widened one
        // that stays disjoint, and any alternative of anyOf.
        changes(alternatives("oneOf", "integer"), alternatives("oneOf", "integer", "string")).assert()
            .containsExactly("ADDITIVE s.oneOf[1]: alternative added")
        changes(alternatives("oneOf", "integer", "string"), alternatives("oneOf", "number", "string")).assert()
            .containsExactly(
                "ADDITIVE s.oneOf[0]: type widened from [integer] to [number]",
                "ADDITIVE s.oneOf[0]: range changed from int32 (an Int) to no format (a Double)",
            )
        changes(alternatives("anyOf", "integer"), alternatives("anyOf", "integer", "number")).assert()
            .containsExactly("ADDITIVE s.anyOf[1]: alternative added")
        // Two alternatives added that overlap each other: reported once, on the first. A number placed before the
        // integer it now matches too: the overlap read from either side.
        changes(alternatives("oneOf", "string"), alternatives("oneOf", "string", "integer", "number")).assert()
            .containsExactlyInAnyOrder(
                "ADDITIVE s.oneOf[1]: alternative added",
                "ADDITIVE s.oneOf[2]: alternative added",
                "BREAKING s.oneOf[1]: alternative overlaps alternative 2: a value both accept is refused",
            )
        changes(alternatives("oneOf", "integer"), alternatives("oneOf", "number", "integer")).assert()
            .contains("BREAKING s.oneOf[0]: alternative overlaps alternative 1: a value both accept is refused")
        // Two old alternatives collapsed into one, the second widened: nothing left for it to overlap, and the second's
        // bound lifted at the index of the one that takes its values.
        changes(
            mapOf("oneOf" to listOf(integer, integer + ("minimum" to 0))),
            mapOf("oneOf" to listOf(integer)),
        ).assert().containsExactly("ADDITIVE s.oneOf[0]: minimum 0 lifted")
        // An alternative of no JSON type, an `enum` say, is not proven apart from another: either side.
        val one = mapOf("enum" to listOf(1))
        changes(mapOf("oneOf" to listOf(integer)), mapOf("oneOf" to listOf(integer, one))).assert()
            .contains("BREAKING s.oneOf[1]: alternative overlaps alternative 0: a value both accept is refused")
        changes(mapOf("oneOf" to listOf(one)), mapOf("oneOf" to listOf(one, STRING))).assert()
            .contains("BREAKING s.oneOf[1]: alternative overlaps alternative 0: a value both accept is refused")
        // A stored record is read back as an input is.
        SchemaCompatibility(
            mapOf("t" to alternatives("oneOf", "integer")),
            mapOf("t" to alternatives("oneOf", "integer", "number")),
        ).compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.STORED).map { it.toString() }.assert()
            .contains("BREAKING s.oneOf[1]: alternative overlaps alternative 0: a value both accept is refused")
    }

    @Test
    fun `a subtype of a discriminated oneOf should be told apart by the constant both require`() {
        fun subtype(kind: Any?, required: Boolean = true, key: String = "const") = obj(
            "kind" to (if (kind == null) STRING else mapOf(key to kind)),
            "number" to STRING,
            required = if (required) listOf("kind") else emptyList(),
        )
        val payments = listOf(subtype("card"), subtype("bank"))
        fun added(subtype: Map<String, Any?>) = changes(
            mapOf("oneOf" to payments),
            mapOf("oneOf" to payments + subtype)
        )
        val overlaps = "BREAKING s.oneOf[2]: alternative overlaps alternative"
        // A new constant: no value matches two, the canonical compatible extension.
        added(subtype("wallet")).assert().containsExactly("ADDITIVE s.oneOf[2]: alternative added")
        // A constant another alternative has, no constant, or one not required by both: a value may match two.
        added(subtype("card")).assert().contains("$overlaps 0: a value both accept is refused")
        added(subtype(null)).assert().contains("$overlaps 0: a value both accept is refused")
            .contains("$overlaps 1: a value both accept is refused")
        added(subtype("wallet", required = false)).assert().contains("$overlaps 0: a value both accept is refused")
        val loose = listOf(subtype("card", required = false))
        changes(mapOf("oneOf" to loose), mapOf("oneOf" to loose + subtype("wallet"))).assert()
            .contains("BREAKING s.oneOf[1]: alternative overlaps alternative 0: a value both accept is refused")
        // An enum is a set of constants: apart when no value is in both.
        val tiers = listOf(subtype(listOf("gold", "silver"), key = "enum"))
        changes(mapOf("oneOf" to tiers), mapOf("oneOf" to tiers + subtype(listOf("bronze"), key = "enum")))
            .assert().containsExactly("ADDITIVE s.oneOf[1]: alternative added")
        changes(mapOf("oneOf" to tiers), mapOf("oneOf" to tiers + subtype(listOf("silver", "bronze"), key = "enum")))
            .assert().contains(
                "BREAKING s.oneOf[1]: alternative overlaps alternative 0: a value both accept is refused"
            )
        // Subtypes referred to by `$ref`: their definitions are read.
        val refs = listOf(mapOf("\$ref" to "#/\$defs/card"), mapOf("\$ref" to "#/\$defs/wallet"))
        changes(
            mapOf("oneOf" to refs.take(1)),
            mapOf("oneOf" to refs),
            oldDefs = mapOf("card" to subtype("card")),
            newDefs = mapOf("card" to subtype("card"), "wallet" to subtype("wallet")),
        ).assert().containsExactly("ADDITIVE s.oneOf[1]: alternative added")
    }

    @Test
    fun `an output should only produce less`() {
        fun output(old: Any?, new: Any?) = SchemaCompatibility(mapOf("t" to old), mapOf("t" to new))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT)
            .map { it.toString() }
        output(obj("a" to STRING, required = listOf("a")), obj("a" to STRING))
            .assert().containsExactly("BREAKING s.a: field made optional")
        output(obj("a" to STRING), obj("a" to STRING, "b" to STRING, required = listOf("b")))
            .assert().containsExactly("ADDITIVE s.b: required field added")
        output(obj("a" to STRING, "b" to STRING), obj("a" to STRING))
            .assert().containsExactly("ADDITIVE s.b: optional field removed")
        output(obj("a" to STRING, "b" to STRING, required = listOf("b")), obj("a" to STRING))
            .assert().containsExactly("BREAKING s.b: field removed")
        output(obj("a" to mapOf("type" to "string")), obj("a" to mapOf("type" to listOf("string", "null"))))
            .assert().containsExactly("BREAKING s.a: type widened from [string] to [null, string]")
        output(obj("a" to mapOf("enum" to listOf("x"))), obj("a" to mapOf("enum" to listOf("x", "y"))))
            .assert().containsExactly("BREAKING s.a: enum value y added")
        output(obj("a" to mapOf("enum" to listOf("x", "y"))), obj("a" to mapOf("enum" to listOf("x"))))
            .assert().containsExactly("ADDITIVE s.a: enum value y removed")
        // A state's constraint tightened: it produces less, which old readers take.
        output(obj("a" to STRING), obj("a" to STRING + ("minLength" to 1)))
            .assert().containsExactly("ADDITIVE s.a: minLength 1 imposed")
        output(obj("a" to STRING + ("maxLength" to 8)), obj("a" to STRING + ("maxLength" to 16)))
            .assert().containsExactly("BREAKING s.a: maxLength raised from 8 to 16")
        output(
            obj("a" to mapOf("anyOf" to listOf(mapOf("type" to "string")))),
            obj("a" to mapOf("anyOf" to listOf(mapOf("type" to "string"), mapOf("type" to "integer")))),
        ).assert().containsExactly("BREAKING s.a.anyOf[1]: alternative added")
        // An input reads the same changes the other way.
        changes(obj("a" to STRING, required = listOf("a")), obj("a" to STRING))
            .assert().containsExactly("ADDITIVE s.a: field made optional")
    }

    @Test
    fun `stored records should be read back as an input whose constraints no record is checked against`() {
        fun stored(old: Any?, new: Any?) = SchemaCompatibility(mapOf("t" to old), mapOf("t" to new))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.STORED)
            .map { it.toString() }
        // The structure is read back as an input's: an old record without a field the class now requires no longer
        // reads, which no version changes (#8431).
        stored(obj("a" to STRING), obj("a" to STRING, "b" to STRING, required = listOf("b")))
            .assert().containsExactly("UNREADABLE s.b: required field added")
        stored(obj("a" to mapOf("enum" to listOf("x", "y"))), obj("a" to mapOf("enum" to listOf("x"))))
            .assert().containsExactly("UNREADABLE s.a: enum value y removed")
        // A format says how a value is decoded: changed, a stored value no longer reads.
        stored(obj("a" to STRING + ("format" to "date-time")), obj("a" to STRING + ("format" to "date")))
            .assert().containsExactly("UNREADABLE s.a: format changed from date-time to date")
        // A name the class no longer has is ignored when a record is read: a field removed is its readers' break.
        stored(obj("a" to STRING, "b" to STRING), obj("a" to STRING))
            .assert().containsExactly("BREAKING s.b: field removed")
        // A constraint, whichever way it moves, is additive: no stored record is checked against it.
        stored(obj("a" to STRING), obj("a" to STRING + ("minLength" to 1)))
            .assert().containsExactly("ADDITIVE s.a: minLength 1 imposed")
        stored(obj("a" to STRING + ("maxLength" to 16)), obj("a" to STRING + ("maxLength" to 8)))
            .assert().containsExactly("ADDITIVE s.a: maxLength lowered from 16 to 8")
        stored(obj("a" to STRING + ("maxLength" to 8)), obj("a" to STRING + ("maxLength" to 16)))
            .assert().containsExactly("ADDITIVE s.a: maxLength raised from 8 to 16")
        stored(obj("a" to STRING + ("pattern" to "^a")), obj("a" to STRING + ("pattern" to "^b")))
            .assert().containsExactly("ADDITIVE s.a: pattern changed from ^a to ^b")
        stored(obj("a" to NUMBER + ("multipleOf" to 2)), obj("a" to NUMBER))
            .assert().containsExactly("ADDITIVE s.a: multipleOf 2 lifted")
    }

    @Test
    fun `an anyOf or a oneOf of number and integer compared with itself should be no change`() {
        // An old alternative is matched with its identical new one first, not the first that accepts it (#6880): a
        // oneOf's alternatives each matched unchanged are not checked again for a value two may share.
        listOf("anyOf", "oneOf").forEach { keyword ->
            val schema = mapOf(keyword to listOf(mapOf("type" to "number"), mapOf("type" to "integer")))
            SchemaCompatibility(mapOf("t" to schema), mapOf("t" to schema))
                .compare("s", "#/\$defs/t", "#/\$defs/t", false).map { it.toString() }.assert()
                .withFailMessage { keyword }.isEmpty()
        }
    }

    @Test
    fun `tuple prefixItems should be compared recursively position by position and through refs`() {
        fun tuple(vararg positions: Any?, items: Any? = null): Map<String, Any?> = buildMap {
            put("type", "array")
            put("prefixItems", positions.toList())
            if (items != null) put("items", items)
        }
        val tag = mapOf("type" to "string", "const" to "card")
        // Non-contract edits (description, x-wow-class) inside an inline position are no change.
        changes(
            tuple(tag, obj("a" to STRING) + mapOf("description" to "old", "x-wow-class" to "Old")),
            tuple(tag, obj("a" to STRING) + mapOf("description" to "new", "x-wow-class" to "New")),
        ).assert().isEmpty()
        // Optional property added inside an inline position is additive, not "prefixItems changed".
        changes(
            tuple(tag, obj("a" to STRING)),
            tuple(tag, obj("a" to STRING, "b" to STRING)),
        ).assert().containsExactly("ADDITIVE s[1].b: optional field added")
        // A referenced position follows $ref into $defs and reports changes in the referenced definition.
        val ref = mapOf("\$ref" to "#/\$defs/payload")
        changes(
            tuple(tag, ref),
            tuple(tag, ref),
            oldDefs = mapOf("payload" to obj("a" to STRING, "b" to STRING, required = listOf("a", "b"))),
            newDefs = mapOf("payload" to obj("a" to STRING, required = listOf("a"))),
        ).assert().containsExactly("BREAKING s[1].b: field removed")
        // Recursive $ref inside prefixItems terminates cleanly.
        val recursive = mapOf("node" to tuple(tag, mapOf("\$ref" to "#/\$defs/node")))
        SchemaCompatibility(recursive, recursive).compare("s", "#/\$defs/node", "#/\$defs/node").assert().isEmpty()
        // Tuple length changes respect items (false vs default true) and direction (INPUT vs OUTPUT).
        changes(
            tuple(STRING, items = false),
            tuple(STRING, NUMBER, items = false),
        ).assert().containsExactly("ADDITIVE s[1]: values accepted")
        SchemaCompatibility(
            mapOf("t" to tuple(STRING, items = false)),
            mapOf("t" to tuple(STRING, NUMBER, items = false)),
        ).compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT).map { it.toString() }
            .assert().containsExactly("BREAKING s[1]: values accepted")
        changes(
            tuple(STRING, NUMBER, items = false),
            tuple(STRING, items = false),
        ).assert().containsExactly("BREAKING s[1]: no value accepted any more")
        changes(
            tuple(STRING),
            tuple(STRING, STRING),
        ).assert().containsExactly("BREAKING s[1]: type narrowed from any to [string]")
    }

    @Test
    fun `keywords of the wrong JSON type should fail with source, path and expected type instead of ClassCastException`() {
        val badArrays = listOf(
            "allOf" to mapOf("allOf" to "not-a-list"),
            "anyOf" to mapOf("anyOf" to mapOf("type" to "string")),
            "oneOf" to mapOf("oneOf" to 42),
            "enum" to mapOf("type" to "string", "enum" to "A"),
            "required" to mapOf("type" to "object", "required" to "id"),
            "prefixItems" to mapOf("type" to "array", "prefixItems" to mapOf("type" to "string")),
        )
        badArrays.forEach { (keyword, badSchema) ->
            org.junit.jupiter.api.assertThrows<IllegalStateException> {
                SchemaCompatibility(mapOf("t" to badSchema), mapOf("t" to STRING), "baseline.json", "current.json")
                    .compare("s", "#/\$defs/t", "#/\$defs/t")
            }.message.assert().describedAs("baseline $keyword")
                .contains("baseline.json", "s.$keyword", "expected a JSON array")
        }
        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            SchemaCompatibility(
                mapOf("t" to STRING),
                mapOf("t" to mapOf("type" to "object", "properties" to listOf("a"))),
                "baseline.json",
                "current.json",
            ).compare("s", "#/\$defs/t", "#/\$defs/t")
        }.message.assert().contains("current.json", "s.properties", "expected a JSON object", "array")

        // Wrong x-wow-alias type on a property schema.
        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            SchemaCompatibility(
                mapOf("t" to obj("a" to (STRING + ("x-wow-alias" to "state.old")))),
                mapOf("t" to obj("a" to STRING)),
                "baseline.json",
                "current.json",
            ).compare("s", "#/\$defs/t", "#/\$defs/t")
        }.message.assert().contains("baseline.json", "s.a.x-wow-alias", "expected a JSON array", "string")
    }

    @Test
    fun `cyclic ref definitions should be refused instead of overflowing the stack`() {
        val direct = mapOf("a" to mapOf("\$ref" to "#/\$defs/a"))
        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            SchemaCompatibility(direct, mapOf("a" to STRING), "baseline.json", "current.json")
                .compare("s", "#/\$defs/a", "#/\$defs/a")
        }.message.assert().contains("baseline.json", "s", "Cyclic \$ref", "#/\$defs/a -> #/\$defs/a")

        val indirect = mapOf(
            "a" to mapOf("\$ref" to "#/\$defs/b"),
            "b" to mapOf("\$ref" to "#/\$defs/a"),
        )
        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            SchemaCompatibility(indirect, mapOf("a" to STRING), "baseline.json", "current.json")
                .compare("s", "#/\$defs/a", "#/\$defs/a")
        }.message.assert().contains("baseline.json", "s", "Cyclic \$ref", "#/\$defs/a -> #/\$defs/b -> #/\$defs/a")

        val nullableCycle = mapOf(
            "a" to mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/a"))),
        )
        org.junit.jupiter.api.assertThrows<IllegalStateException> {
            SchemaCompatibility(nullableCycle, mapOf("a" to STRING), "baseline.json", "current.json")
                .compare("s", "#/\$defs/a", "#/\$defs/a")
        }.message.assert().contains("baseline.json", "s", "Cyclic \$ref", "#/\$defs/a -> #/\$defs/a")
    }
}
