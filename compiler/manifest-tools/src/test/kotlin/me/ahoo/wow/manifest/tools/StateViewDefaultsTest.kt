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

import com.fasterxml.jackson.annotation.JsonProperty
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.codegen.ContractSources
import me.ahoo.wow.manifest.tools.codegen.StateViewDefaults
import me.ahoo.wow.manifest.tools.codegen.StateViewSources
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.databind.cfg.EnumFeature
import java.math.BigDecimal
import java.net.URLClassLoader

/**
 * Default parameter values on generated `@StateView` constructors (#9049).
 */
class StateViewDefaultsTest {
    enum class ReviewStatus { PENDING, CONFIRMED, REJECTED }

    data class CtorDefaultsState(
        val id: String,
        @param:JsonProperty(defaultValue = "ok") val label: String = "ok",
        @param:JsonProperty(defaultValue = "not-an-empty-list") val badList: List<String> = emptyList(),
        @param:JsonProperty(defaultValue = "not-an-empty-map") val badMap: Map<String, String> = emptyMap(),
        @param:JsonProperty(defaultValue = "ab") val badChar: Char = 'a',
        @param:JsonProperty(defaultValue = "NaN") val badDouble: Double = 0.0,
        @param:JsonProperty(defaultValue = "raw") val unsupported: java.time.Instant = java.time.Instant.EPOCH,
    )

    class ProfileState(val id: String) {
        @JsonProperty(defaultValue = "CONFIRMED")
        var reviewStatus: ReviewStatus = ReviewStatus.CONFIRMED

        @JsonProperty(defaultValue = "note")
        var reviewNote: String = "note"

        @JsonProperty(defaultValue = "0")
        var retries: Int = 0

        @JsonProperty(defaultValue = "false")
        var archived: Boolean = false

        @JsonProperty(defaultValue = "100")
        var versionHint: Long = 100L

        @JsonProperty(defaultValue = "1.5")
        var weight: Double = 1.5

        @JsonProperty(defaultValue = "9.99")
        var fee: java.math.BigDecimal = java.math.BigDecimal("9.99")

        @JsonProperty(defaultValue = "42")
        var big: java.math.BigInteger = java.math.BigInteger.valueOf(42)

        @JsonProperty(defaultValue = "Z")
        var grade: Char = 'Z'

        @JsonProperty(defaultValue = "[]")
        var tags: List<String> = emptyList()

        @JsonProperty(defaultValue = "{}")
        var labels: Map<String, String> = emptyMap()
    }

    private fun viewFromSchema(
        properties: Map<String, Any?>,
        required: List<String> = properties.keys.toList(),
        extraDefs: Map<String, Any?> = emptyMap(),
        onClassPath: (String) -> Boolean = { it.startsWith("java.") },
    ): String {
        val stateKey = "shop.profile"
        val defs = extraDefs + (
            stateKey to mapOf(
                "type" to "object",
                "properties" to properties,
                "required" to required,
                CLASS_KEYWORD to ProfileState::class.java.name,
            )
            )
        val context = ContextManifest(
            "shop",
            aggregates = listOf(
                AggregateManifest(
                    name = "profile",
                    state = StateManifest(Manifest.schemaRef(stateKey)),
                ),
            ),
        )
        return StateViewSources(defs, mapOf("shop" to "shop.contract"), onClassPath)
            .of(context)
            .single()
            .text
    }

    @Test
    fun `emits string, boolean, numeric, and char defaults from schema default keywords`() {
        val text = viewFromSchema(
            properties = linkedMapOf(
                "id" to mapOf("type" to "string"),
                "note" to mapOf("type" to "string", "default" to ""),
                "quoted" to mapOf("type" to "string", "default" to "a\"b\$c\\d"),
                "flag" to mapOf("type" to "boolean", "default" to true),
                "count" to mapOf("type" to "integer", "format" to "int32", "default" to 7),
                "epoch" to mapOf("type" to "integer", "format" to "int64", "default" to 42L),
                "small" to mapOf(
                    "type" to "integer",
                    "format" to "int32",
                    CLASS_KEYWORD to "java.lang.Short",
                    "default" to 3,
                ),
                "tiny" to mapOf(
                    "type" to "integer",
                    "format" to "int32",
                    CLASS_KEYWORD to "java.lang.Byte",
                    "default" to 1,
                ),
                "ratio" to mapOf("type" to "number", "format" to "float", "default" to 1.5),
                "score" to mapOf("type" to "number", "default" to 2.25),
                "bigInt" to mapOf("type" to "integer", "format" to "bigint", "default" to 99),
                "amount" to mapOf("type" to "number", "format" to "decimal", "default" to 10.5),
                "letter" to mapOf("type" to "string", CLASS_KEYWORD to "java.lang.Character", "default" to "A"),
            ),
        )

        text.assert().contains(
            "val id: kotlin.String,",
            "val note: kotlin.String = \"\",",
            "val quoted: kotlin.String = \"a\\\"b\\\$c\\\\d\",",
            "val flag: kotlin.Boolean = true,",
            "val count: kotlin.Int = 7,",
            "val epoch: kotlin.Long = 42L,",
            "val small: kotlin.Short = 3.toShort(),",
            "val tiny: kotlin.Byte = 1.toByte(),",
            "val ratio: kotlin.Float = 1.5f,",
            "val score: kotlin.Double = 2.25,",
            "val bigInt: java.math.BigInteger = java.math.BigInteger(\"99\"),",
            "val amount: java.math.BigDecimal = java.math.BigDecimal(\"10.5\"),",
            "val letter: kotlin.Char = 'A',",
        )
    }

    @Test
    fun `emits unsigned, enum, and empty-collection defaults from schema default keywords`() {
        val statusKey = "shop.profile.ReviewStatus"
        val text = viewFromSchema(
            properties = linkedMapOf(
                "uByte" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "kotlin.UByte", "default" to 2),
                "uShort" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "kotlin.UShort", "default" to 5),
                "uInt" to mapOf("type" to "integer", "format" to "int64", CLASS_KEYWORD to "kotlin.UInt", "default" to 10),
                "uLong" to mapOf("type" to "integer", "format" to "bigint", CLASS_KEYWORD to "kotlin.ULong", "default" to 20),
                "status" to mapOf("\$ref" to Manifest.schemaRef(statusKey), "default" to "CONFIRMED"),
                "items" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "default" to emptyList<Any>()),
                "tags" to mapOf(
                    "type" to "array",
                    "items" to mapOf("type" to "string"),
                    "uniqueItems" to true,
                    "default" to emptyList<Any>(),
                ),
                "attrs" to mapOf(
                    "type" to "object",
                    "additionalProperties" to mapOf("type" to "string"),
                    "default" to emptyMap<String, Any>(),
                ),
            ),
            extraDefs = mapOf(
                statusKey to mapOf(
                    "type" to "string",
                    "enum" to listOf("PENDING", "CONFIRMED", "REJECTED"),
                    CLASS_KEYWORD to ReviewStatus::class.java.name,
                ),
            ),
        )

        text.assert().contains(
            "val uByte: kotlin.UByte = 2.toUByte(),",
            "val uShort: kotlin.UShort = 5.toUShort(),",
            "val uInt: kotlin.UInt = 10u,",
            "val uLong: kotlin.ULong = 20uL,",
            "val status: ProfileStateView.ReviewStatus = ProfileStateView.ReviewStatus.CONFIRMED,",
            "val items: kotlin.collections.List<kotlin.String> = kotlin.collections.emptyList(),",
            "val tags: kotlin.collections.Set<kotlin.String> = kotlin.collections.emptySet(),",
            "val attrs: kotlin.collections.Map<kotlin.String, kotlin.String> = kotlin.collections.emptyMap(),",
        )
    }

    @Test
    fun `keeps non-required non-null field non-null when schema has a default, and ignores unrenderable defaults`() {
        val statusKey = "shop.profile.ReviewStatus"
        val text = viewFromSchema(
            properties = linkedMapOf(
                "optionalWithDefault" to mapOf("type" to "string", "default" to "ready"),
                "nullableWithDefault" to mapOf("type" to listOf("string", "null"), "default" to "fallback"),
                "nullableEnumDefault" to mapOf(
                    "anyOf" to listOf(
                        mapOf("\$ref" to Manifest.schemaRef(statusKey)),
                        mapOf("type" to "null"),
                    ),
                    "default" to "PENDING",
                ),
                "escapedChar" to mapOf("type" to "string", CLASS_KEYWORD to "java.lang.Character", "default" to "\n"),
                "nullableWithNull" to mapOf("type" to listOf("string", "null"), "default" to null),
                "nonEmptyList" to mapOf(
                    "type" to "array",
                    "items" to mapOf("type" to "string"),
                    "default" to listOf("a"),
                ),
                "nonEmptyMap" to mapOf(
                    "type" to "object",
                    "additionalProperties" to mapOf("type" to "string"),
                    "default" to mapOf("k" to "v"),
                ),
                "badTypeDefault" to mapOf("type" to "integer", "format" to "int32", "default" to "not-a-number"),
                "unknownEnum" to mapOf("\$ref" to Manifest.schemaRef(statusKey), "default" to "UNKNOWN_VALUE"),
            ),
            required = listOf("nonEmptyList", "nonEmptyMap", "badTypeDefault", "unknownEnum"),
            extraDefs = mapOf(
                statusKey to mapOf(
                    "type" to "string",
                    "enum" to listOf("PENDING", "CONFIRMED"),
                    CLASS_KEYWORD to ReviewStatus::class.java.name,
                ),
            ),
        )

        text.assert().contains(
            "val optionalWithDefault: kotlin.String = \"ready\",",
            "val nullableWithDefault: kotlin.String? = \"fallback\",",
            "val nullableEnumDefault: ProfileStateView.ReviewStatus? = ProfileStateView.ReviewStatus.PENDING,",
            "val escapedChar: kotlin.Char = '\\n',",
            "val nullableWithNull: kotlin.String? = null,",
            "val nonEmptyList: kotlin.collections.List<kotlin.String>,",
            "val nonEmptyMap: kotlin.collections.Map<kotlin.String, kotlin.String>,",
            "val badTypeDefault: kotlin.Int,",
            "val unknownEnum: ProfileStateView.ReviewStatus,",
        )
    }

    @Test
    fun `carries @JsonProperty defaultValue from SchemaIntrospector into generated @StateView`() {
        val context = ContextManifest(
            "shop",
            aggregates = listOf(
                AggregateManifest(
                    name = "profile",
                    state = StateManifest(Manifest.schemaRef(ProfileState::class.java.name)),
                    commands = listOf(CommandManifest("Create", schema = Manifest.schemaRef("shop.api.Create"))),
                    events = listOf(EventManifest("Created", schema = Manifest.schemaRef("shop.api.Created"))),
                ),
            ),
        )
        val fragment = Manifest(contexts = listOf(context)).copyWith(
            defs = mapOf(
                "shop.api.Create" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.Create"),
                "shop.api.Created" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.Created"),
            ),
        )
        val completed = SchemaIntrospector(javaClass.classLoader).complete(fragment)
        val view = StateViewSources(completed.defs, mapOf("shop" to "shop.contract")) { it.startsWith("java.") }
            .of(completed.contexts.single())
            .single()
            .text

        view.assert().contains(
            "val reviewStatus: ProfileStateView.ReviewStatus = ProfileStateView.ReviewStatus.CONFIRMED,",
            "val reviewNote: kotlin.String = \"note\",",
            "val retries: kotlin.Int = 0,",
            "val archived: kotlin.Boolean = false,",
            "val versionHint: kotlin.Long = 100L,",
            "val weight: kotlin.Double = 1.5,",
            "val fee: java.math.BigDecimal = java.math.BigDecimal(\"9.99\"),",
            "val big: java.math.BigInteger = java.math.BigInteger(\"42\"),",
            "val grade: kotlin.Char = 'Z',",
            "val tags: kotlin.collections.List<kotlin.String> = kotlin.collections.emptyList(),",
            "val labels: kotlin.collections.Map<kotlin.String, kotlin.String> = kotlin.collections.emptyMap(),",
        )
    }

    @Test
    fun `reads @JsonProperty defaultValue from constructor parameters and ignores unparseable values`() {
        val context = ContextManifest(
            "shop",
            aggregates = listOf(
                AggregateManifest(
                    name = "ctor",
                    state = StateManifest(Manifest.schemaRef(CtorDefaultsState::class.java.name)),
                    commands = listOf(CommandManifest("Create", schema = Manifest.schemaRef("shop.api.Create"))),
                    events = listOf(EventManifest("Created", schema = Manifest.schemaRef("shop.api.Created"))),
                ),
            ),
        )
        val fragment = Manifest(contexts = listOf(context)).copyWith(
            defs = mapOf(
                "shop.api.Create" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.Create"),
                "shop.api.Created" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.Created"),
            ),
        )
        val completed = SchemaIntrospector(javaClass.classLoader).complete(fragment)
        val view = StateViewSources(completed.defs, mapOf("shop" to "shop.contract")) { it.startsWith("java.") }
            .of(completed.contexts.single())
            .single()
            .text

        view.assert().contains(
            "val label: kotlin.String = \"ok\",",
            "val badList: kotlin.collections.List<kotlin.String>? = null,",
            "val badMap: kotlin.collections.Map<kotlin.String, kotlin.String>? = null,",
            "val unsupported: java.time.Instant? = null,",
        )
    }

    @Test
    fun `handles char escapes and big number variants`() {
        val text = viewFromSchema(
            properties = linkedMapOf(
                "quote" to mapOf("type" to "string", CLASS_KEYWORD to "java.lang.Character", "default" to "'"),
                "slash" to mapOf("type" to "string", CLASS_KEYWORD to "java.lang.Character", "default" to "\\"),
                "cr" to mapOf("type" to "string", CLASS_KEYWORD to "java.lang.Character", "default" to "\r"),
                "tab" to mapOf("type" to "string", CLASS_KEYWORD to "java.lang.Character", "default" to "\t"),
                "bigIntFromBig" to mapOf("type" to "integer", "format" to "bigint", "default" to java.math.BigInteger.TEN),
                "bigDecFromDec" to mapOf("type" to "number", "format" to "decimal", "default" to java.math.BigDecimal("3.14")),
                "bigDecFromBig" to mapOf("type" to "number", "format" to "decimal", "default" to java.math.BigInteger.TWO),
                "bigDecFromLong" to mapOf("type" to "number", "format" to "decimal", "default" to 5L),
                "longFromBig" to mapOf("type" to "integer", "format" to "int64", "default" to java.math.BigInteger.ONE),
            ),
        )
        text.assert().contains(
            "val quote: kotlin.Char = '\\'',",
            "val slash: kotlin.Char = '\\\\',",
            "val cr: kotlin.Char = '\\r',",
            "val tab: kotlin.Char = '\\t',",
            "val bigIntFromBig: java.math.BigInteger = java.math.BigInteger(\"10\"),",
            "val bigDecFromDec: java.math.BigDecimal = java.math.BigDecimal(\"3.14\"),",
            "val bigDecFromBig: java.math.BigDecimal = java.math.BigDecimal(\"2\"),",
            "val bigDecFromLong: java.math.BigDecimal = java.math.BigDecimal(\"5\"),",
            "val longFromBig: kotlin.Long = 1L,",
        )
    }

    @Test
    fun `rejects out-of-range and mismatched defaults cleanly`() {
        val text = viewFromSchema(
            properties = linkedMapOf(
                "badString" to mapOf("type" to "string", "default" to 123),
                "badBool" to mapOf("type" to "boolean", "default" to "true"),
                "badChar" to mapOf("type" to "string", CLASS_KEYWORD to "java.lang.Character", "default" to "ab"),
                "overflowInt" to mapOf("type" to "integer", "format" to "int32", "default" to Long.MAX_VALUE),
                "overflowLong" to mapOf("type" to "integer", "format" to "int64", "default" to java.math.BigInteger.TEN.pow(30)),
                "overflowShort" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "java.lang.Short", "default" to 99999),
                "overflowByte" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "java.lang.Byte", "default" to 999),
                "overflowUByte" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "kotlin.UByte", "default" to -1),
                "overflowUShort" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "kotlin.UShort", "default" to -1),
                "overflowUInt" to mapOf("type" to "integer", "format" to "int64", CLASS_KEYWORD to "kotlin.UInt", "default" to -1),
                "overflowULong" to mapOf("type" to "integer", "format" to "bigint", CLASS_KEYWORD to "kotlin.ULong", "default" to -1),
                "nanFloat" to mapOf("type" to "number", "format" to "float", "default" to Double.NaN),
                "nanDouble" to mapOf("type" to "number", "default" to Double.NaN),
                "badBigInt" to mapOf("type" to "integer", "format" to "bigint", "default" to "x"),
                "badBigDec" to mapOf("type" to "number", "format" to "decimal", "default" to "x"),
                "nonEmptySet" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "uniqueItems" to true, "default" to listOf("x")),
                "nonStringEnum" to mapOf("type" to "string", "enum" to listOf("A"), CLASS_KEYWORD to ReviewStatus::class.java.name, "default" to 1),
            ),
        )
        text.assert().contains(
            "val badString: kotlin.String,",
            "val badBool: kotlin.Boolean,",
            "val badChar: kotlin.Char,",
            "val overflowInt: kotlin.Int,",
            "val overflowLong: kotlin.Long,",
            "val overflowShort: kotlin.Short,",
            "val overflowByte: kotlin.Byte,",
            "val overflowUByte: kotlin.UByte,",
            "val overflowUShort: kotlin.UShort,",
            "val overflowUInt: kotlin.UInt,",
            "val overflowULong: kotlin.ULong,",
            "val nanFloat: kotlin.Float,",
            "val nanDouble: kotlin.Double,",
            "val badBigInt: java.math.BigInteger,",
            "val badBigDec: java.math.BigDecimal,",
            "val nonEmptySet: kotlin.collections.Set<kotlin.String>,",
            "val nonStringEnum: ProfileStateView.ReviewStatus,",
        )
    }

    @Test
    fun `rejects non-numeric, infinite, non-collection, and non-identifier enum defaults`() {
        val text = viewFromSchema(
            properties = linkedMapOf(
                "nonNumShort" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "java.lang.Short", "default" to "x"),
                "nonNumByte" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "java.lang.Byte", "default" to "x"),
                "nonNumUByte" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "kotlin.UByte", "default" to "x"),
                "nonNumUShort" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "kotlin.UShort", "default" to "x"),
                "nonNumUInt" to mapOf("type" to "integer", "format" to "int64", CLASS_KEYWORD to "kotlin.UInt", "default" to "x"),
                "nonNumULong" to mapOf("type" to "integer", "format" to "bigint", CLASS_KEYWORD to "kotlin.ULong", "default" to "x"),
                "nonNumLong" to mapOf("type" to "integer", "format" to "int64", "default" to "x"),
                "overflowFloat" to mapOf("type" to "number", "format" to "float", "default" to Double.MAX_VALUE),
                "nonChar" to mapOf("type" to "string", CLASS_KEYWORD to "java.lang.Character", "default" to 1),
                "nonList" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "default" to "x"),
                "nonSet" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "uniqueItems" to true, "default" to "x"),
                "nonMap" to mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string"), "default" to "x"),
                "nonIdentEnum" to mapOf("type" to "string", "enum" to listOf("a-b"), CLASS_KEYWORD to ReviewStatus::class.java.name, "default" to "a-b"),
                "keywordEnum" to mapOf("type" to "string", "enum" to listOf("class"), CLASS_KEYWORD to ReviewStatus::class.java.name, "default" to "class"),
            ),
            onClassPath = { it == ReviewStatus::class.java.name || it.startsWith("java.") },
        )
        text.assert().contains(
            "val nonNumShort: kotlin.Short,",
            "val nonNumByte: kotlin.Byte,",
            "val nonNumUByte: kotlin.UByte,",
            "val nonNumUShort: kotlin.UShort,",
            "val nonNumUInt: kotlin.UInt,",
            "val nonNumULong: kotlin.ULong,",
            "val nonNumLong: kotlin.Long,",
            "val overflowFloat: kotlin.Float,",
            "val nonChar: kotlin.Char,",
            "val nonList: kotlin.collections.List<kotlin.String>,",
            "val nonSet: kotlin.collections.Set<kotlin.String>,",
            "val nonMap: kotlin.collections.Map<kotlin.String, kotlin.String>,",
            "val nonIdentEnum: me.ahoo.wow.manifest.tools.StateViewDefaultsTest.ReviewStatus,",
            "val keywordEnum: me.ahoo.wow.manifest.tools.StateViewDefaultsTest.ReviewStatus,",
        )
    }

    @Test
    fun `rejects both lower and upper bound overflows and non-finite big decimal defaults`() {
        val text = viewFromSchema(
            properties = linkedMapOf(
                "underInt" to mapOf("type" to "integer", "format" to "int32", "default" to Long.MIN_VALUE),
                "underLong" to mapOf("type" to "integer", "format" to "int64", "default" to java.math.BigInteger.TEN.pow(30).negate()),
                "underShort" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "java.lang.Short", "default" to -99999),
                "underByte" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "java.lang.Byte", "default" to -999),
                "overUByte" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "kotlin.UByte", "default" to 300),
                "overUShort" to mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to "kotlin.UShort", "default" to 70000),
                "overUInt" to mapOf("type" to "integer", "format" to "int64", CLASS_KEYWORD to "kotlin.UInt", "default" to 5_000_000_000L),
                "overULong" to mapOf("type" to "integer", "format" to "bigint", CLASS_KEYWORD to "kotlin.ULong", "default" to java.math.BigInteger.TEN.pow(30)),
                "nanBigDec" to mapOf("type" to "number", "format" to "decimal", "default" to Double.NaN),
            ),
        )
        text.assert().contains(
            "val underInt: kotlin.Int,",
            "val underLong: kotlin.Long,",
            "val underShort: kotlin.Short,",
            "val underByte: kotlin.Byte,",
            "val overUByte: kotlin.UByte,",
            "val overUShort: kotlin.UShort,",
            "val overUInt: kotlin.UInt,",
            "val overULong: kotlin.ULong,",
            "val nanBigDec: java.math.BigDecimal,",
        )
    }

    /** A domain value object copied into a generated view, carrying collection and nullable fields (#9487). */
    data class PurchaseOrderLine(
        val sku: String,
        val tags: Set<String>,
        val metadata: Map<String, String>,
        val remark: String?,
    )

    /** Upstream state that adds collection and nullable fields without explicit `@JsonProperty(defaultValue = …)` (#9487). */
    class InvoiceSourceState(val id: String) {
        var allocations: List<PurchaseOrderLine> = emptyList()
        var amount: BigDecimal = BigDecimal.ZERO
        var codes: Set<String> = emptySet()
        var labels: Map<String, String> = emptyMap()
        var memo: String? = null
        var nullableTags: List<String>? = null
    }

    private fun invoiceSourceView(): ContractSources.Source {
        val context = ContextManifest(
            "finance",
            aggregates = listOf(
                AggregateManifest(
                    name = "invoice-source",
                    state = StateManifest(Manifest.schemaRef(InvoiceSourceState::class.java.name)),
                    commands = listOf(CommandManifest("Create", schema = Manifest.schemaRef("finance.api.Create"))),
                    events = listOf(EventManifest("Created", schema = Manifest.schemaRef("finance.api.Created"))),
                ),
            ),
        )
        val fragment = Manifest(contexts = listOf(context)).copyWith(
            defs = mapOf(
                "finance.api.Create" to mapOf("type" to "object", CLASS_KEYWORD to "finance.api.Create"),
                "finance.api.Created" to mapOf("type" to "object", CLASS_KEYWORD to "finance.api.Created"),
            ),
        )
        val completed = SchemaIntrospector(javaClass.classLoader).complete(fragment)
        return StateViewSources(completed.defs, mapOf("finance" to "finance.contract")) {
            it.startsWith("java.")
        }.of(completed.contexts.single()).single()
    }

    @Test
    fun `emits empty collection defaults on views and nested copied value objects (#9487)`() {
        invoiceSourceView().text.assert().contains(
            "val allocations: kotlin.collections.List<InvoiceSourceStateView.PurchaseOrderLine> = kotlin.collections.emptyList(),",
            "val amount: java.math.BigDecimal,",
            "val codes: kotlin.collections.Set<kotlin.String> = kotlin.collections.emptySet(),",
            "val id: kotlin.String,",
            "val labels: kotlin.collections.Map<kotlin.String, kotlin.String> = kotlin.collections.emptyMap(),",
            "val memo: kotlin.String? = null,",
            "val nullableTags: kotlin.collections.List<kotlin.String>? = null,",
            "val metadata: kotlin.collections.Map<kotlin.String, kotlin.String> = kotlin.collections.emptyMap(),",
            "val remark: kotlin.String? = null,",
            "val sku: kotlin.String,",
            "val tags: kotlin.collections.Set<kotlin.String> = kotlin.collections.emptySet(),",
        )
    }

    @OptIn(ExperimentalCompilerApi::class)
    @Test
    fun `keeps legacy named-argument callers compiling and preserves Jackson required semantics (#9487)`() {
        val source = invoiceSourceView()
        val fixture = SourceFile.kotlin(
            "DownstreamFixture.kt",
            """
            package procurement.test

            import finance.api.InvoiceSourceStateView
            import java.math.BigDecimal

            object DownstreamFixture {
                fun buildLegacyView(): InvoiceSourceStateView = InvoiceSourceStateView(
                    id = "src-1",
                    amount = BigDecimal("12.50"),
                )

                fun buildLegacyLine(): InvoiceSourceStateView.PurchaseOrderLine =
                    InvoiceSourceStateView.PurchaseOrderLine(sku = "SKU-1")
            }
            """.trimIndent(),
        )
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin(source.path.substringAfterLast('/'), source.text), fixture)
            jvmTarget = "21"
        }.compile()
        compilation.exitCode.assert().withFailMessage { compilation.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)

        val loader = URLClassLoader(arrayOf(compilation.outputDirectory.toURI().toURL()), javaClass.classLoader)
        val fixtureClass = Class.forName("procurement.test.DownstreamFixture", true, loader)
        val instance = fixtureClass.getField("INSTANCE").get(null)
        val legacyView = fixtureClass.getMethod("buildLegacyView").invoke(instance)
        legacyView.toString().assert().isEqualTo(
            "InvoiceSourceStateView(allocations=[], amount=12.50, codes=[], id=src-1, labels={}, memo=null, nullableTags=null)",
        )
        fixtureClass.getMethod("buildLegacyLine").invoke(instance).toString().assert()
            .isEqualTo("PurchaseOrderLine(metadata={}, remark=null, sku=SKU-1, tags=[])")

        val viewClass = Class.forName(source.path.removeSuffix(".kt").replace('/', '.'), true, loader)
        val codec = WowJson.readerBuilder().enable(EnumFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE).build()
        val fullJson =
            """{"id":"src-1","amount":12.50,"allocations":[{"sku":"SKU-1","tags":["t1"],"metadata":{"k":"v"},"remark":"ok"}],"codes":["c1"],"labels":{"env":"prod"},"memo":"hi","nullableTags":["a"]}"""
        val full = codec.readValue(fullJson, viewClass)
        codec.readTree(codec.writeValueAsString(full)).assert().isEqualTo(codec.readTree(fullJson))
        codec.readValue("""{"id":"src-1","amount":12.50}""", viewClass).assert().isEqualTo(legacyView)
        assertThrows<JacksonException> { codec.readValue("""{"amount":12.50}""", viewClass) }
        assertThrows<JacksonException> {
            codec.readValue("""{"id":"src-1","amount":12.50,"allocations":null}""", viewClass)
        }
        StateViewDefaults.hasDefault(null).assert().isFalse()
        StateViewDefaults.hasDefault("not-a-map").assert().isFalse()
        StateViewDefaults.hasDefault(mapOf("default" to "x")).assert().isTrue()
    }

    @Test
    fun `resolves cyclic, missing, and nullable oneOf enum defaults`() {
        val cycleDefs = Schemas(
            mapOf(
                "shop.Loop" to mapOf("\$ref" to Manifest.schemaRef("shop.Loop")),
                "shop.Color" to mapOf("type" to "string", "enum" to listOf("RED", "BLUE")),
            ),
        )
        val enumType = StateViewSources.Type("shop.Color", nullable = true)
        StateViewDefaults.render(
            mapOf("\$ref" to Manifest.schemaRef("shop.Loop"), "default" to "RED"),
            enumType,
            cycleDefs,
            emptySet(),
        ) { "\"$it\"" }.assert().isNull()
        StateViewDefaults.render(
            mapOf("\$ref" to Manifest.schemaRef("shop.Missing"), "default" to "RED"),
            enumType,
            cycleDefs,
            emptySet(),
        ) { "\"$it\"" }.assert().isNull()
        StateViewDefaults.render(
            mapOf(
                "oneOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to Manifest.schemaRef("shop.Color"))),
                "default" to "BLUE",
            ),
            enumType,
            cycleDefs,
            emptySet(),
        ) { "\"$it\"" }.assert().isEqualTo("shop.Color.BLUE")
    }

    @OptIn(ExperimentalCompilerApi::class)
    @Test
    fun `renders negative, extreme and control-character defaults as Kotlin that compiles to the same values (#9840)`() {
        fun integral(type: String, default: Any) =
            mapOf("type" to "integer", "format" to "int32", CLASS_KEYWORD to type, "default" to default)
        val text = "a\nb\r\tc\u0001d\"\$\\"
        val properties = linkedMapOf(
            "id" to mapOf("type" to "string"),
            "shortNegative" to integral("java.lang.Short", -1),
            "shortMin" to integral("java.lang.Short", Short.MIN_VALUE.toInt()),
            "byteNegative" to integral("java.lang.Byte", -1),
            "byteMin" to integral("java.lang.Byte", Byte.MIN_VALUE.toInt()),
            "intMin" to mapOf("type" to "integer", "format" to "int32", "default" to Int.MIN_VALUE),
            "longMin" to mapOf("type" to "integer", "format" to "int64", "default" to Long.MIN_VALUE),
            "longNegative" to mapOf("type" to "integer", "format" to "int64", "default" to -5L),
            "floatNegative" to mapOf("type" to "number", "format" to "float", "default" to -1.5),
            "doubleNegative" to mapOf("type" to "number", "default" to -2.25),
            "text" to mapOf("type" to "string", "default" to text),
            "control" to mapOf("type" to "string", CLASS_KEYWORD to "java.lang.Character", "default" to "\u0001"),
        )
        val source = sourceFromSchema(properties)
        val view = source.path.removeSuffix(".kt").replace('/', '.')
        val fixture = SourceFile.kotlin(
            "DefaultsFixture.kt",
            """
            package defaults.test

            object DefaultsFixture {
                fun build(): Any = $view(id = "p-1")
            }
            """.trimIndent(),
        )
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin(source.path.substringAfterLast('/'), source.text), fixture)
            jvmTarget = "21"
        }.compile()
        compilation.exitCode.assert().withFailMessage { compilation.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)

        val loader = URLClassLoader(arrayOf(compilation.outputDirectory.toURI().toURL()), javaClass.classLoader)
        val fixtureClass = Class.forName("defaults.test.DefaultsFixture", true, loader)
        val built = fixtureClass.getMethod("build").invoke(fixtureClass.getField("INSTANCE").get(null))
        fun read(name: String): Any? =
            built.javaClass.getMethod("get" + name.replaceFirstChar(Char::uppercase)).invoke(built)
        mapOf(
            "shortNegative" to (-1).toShort(),
            "shortMin" to Short.MIN_VALUE,
            "byteNegative" to (-1).toByte(),
            "byteMin" to Byte.MIN_VALUE,
            "intMin" to Int.MIN_VALUE,
            "longMin" to Long.MIN_VALUE,
            "longNegative" to -5L,
            "floatNegative" to -1.5f,
            "doubleNegative" to -2.25,
            "text" to text,
            "control" to '\u0001',
        ).forEach { (name, expected) -> read(name).assert().describedAs(name).isEqualTo(expected) }
    }

    private fun sourceFromSchema(properties: Map<String, Any?>): ContractSources.Source {
        val stateKey = "shop.profile"
        val defs = mapOf(
            stateKey to mapOf(
                "type" to "object",
                "properties" to properties,
                "required" to properties.keys.toList(),
                CLASS_KEYWORD to ProfileState::class.java.name,
            ),
        )
        val context = ContextManifest(
            "shop",
            aggregates = listOf(
                AggregateManifest(name = "profile", state = StateManifest(Manifest.schemaRef(stateKey))),
            ),
        )
        return StateViewSources(defs, mapOf("shop" to "shop.contract"), { it.startsWith("java.") }).of(context).single()
    }
}
