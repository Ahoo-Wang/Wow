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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.manifest.tools.probe.WrittenSchemaParity
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.UnsignedValueClasses
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class S4CustomIterable(private val items: List<String>) : Iterable<String> by items

class S4RawIterable : Iterable<Any?> {
    override fun iterator(): Iterator<Any?> = emptyList<Any?>().iterator()
}

class S4IterableHolder(val typed: S4CustomIterable, val raw: S4RawIterable)

class S4NestedViewHolder(val inner: S4ViewedPayload)

abstract class S4OpenAbstract {
    abstract val label: String
}

class S4HoldsOpenAbstract(val item: S4OpenAbstract)

class S4RecursiveWriteOnly(
    val id: String,
    @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) var pin: String = "",
    val next: S4RecursiveWriteOnly? = null,
)

class S4UnwrappedWriteOnlyHost(val id: String, @field:JsonUnwrapped val inner: S4UnwrappedPin)

class S4PlainInner(val note: String)

class S4SensitiveUnwrappedHost(
    val id: String,
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    @field:JsonUnwrapped
    val inner: S4PlainInner,
)

@Sensitive(SensitivityLevel.CONFIDENTIAL)
@Target(AnnotationTarget.CLASS)
annotation class S4Pii

@S4Pii
class S4MetaSensitiveToken(val raw: String)

class S4HoldsMetaSensitive(val token: S4MetaSensitiveToken)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
@JsonSubTypes(JsonSubTypes.Type(S4SecUnionA::class, name = "a"), JsonSubTypes.Type(S4SecUnionB::class, name = "b"))
sealed interface S4SecUnion

class S4SecUnionA(val ok: String) : S4SecUnion

class S4SecUnionB(@Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String) : S4SecUnion

class S4HoldsSecUnion(val payload: S4SecUnion)

@JvmInline
value class S4UnsignedCount(val value: UInt)

class S4UnsignedHolder(val count: S4UnsignedCount)

sealed interface S4UntypedUnion

class S4UntypedA(val x: String) : S4UntypedUnion

class S4UntypedB(val y: Int) : S4UntypedUnion

class S4HoldsUntypedUnion(val value: S4UntypedUnion)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
@JsonSubTypes(JsonSubTypes.Type(S4WrapObjA::class, name = "a"), JsonSubTypes.Type(S4WrapObjB::class, name = "b"))
sealed interface S4WrapObjUnion

class S4WrapObjA(val x: String) : S4WrapObjUnion

class S4WrapObjB(val y: Int) : S4WrapObjUnion

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
@JsonSubTypes(JsonSubTypes.Type(S4WrapArrA::class, name = "a"), JsonSubTypes.Type(S4WrapArrB::class, name = "b"))
sealed interface S4WrapArrUnion

class S4WrapArrA(val x: String) : S4WrapArrUnion

class S4WrapArrB(val y: Int) : S4WrapArrUnion

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
@JsonSubTypes(JsonSubTypes.Type(S4PropSubA::class, name = "a"), JsonSubTypes.Type(S4PropSubB::class, name = "b"))
sealed interface S4PropUnion

class S4PropSubA(val x: String) : S4PropUnion

class S4PropSubB(val y: Int) : S4PropUnion

class S4SingleBranchHolder(val wrapObj: S4WrapObjUnion, val wrapArr: S4WrapArrUnion, val propUnion: S4PropUnion)

class WrittenSchemaParityTest {
    private val models = WrittenModels()

    private fun problemsOf(
        root: Class<*>,
        schema: Map<String, Any?>,
        extraDefs: Map<String, Any?> = emptyMap(),
        declared: Set<String> = emptySet(),
    ): List<String> = WrittenSchemaParity.problems(
        roots = mapOf(root.name to root),
        defs = extraDefs + (root.name to schema),
        declared = declared,
        models = models,
    )

    @Test
    fun `WrittenModel walks custom parameterized and raw Iterable containers as arrays`() {
        val model = WrittenModel.of(S4IterableHolder::class.java)
        val obj = model.objectOf(model.root)!!
        val typed = obj.property("typed")!!.node as WrittenNode.Array
        typed.element.type.rawClass.assert().isEqualTo(String::class.java)
        val raw = obj.property("raw")!!.node as WrittenNode.Array
        raw.element.type.rawClass.assert().isEqualTo(Any::class.java)
    }

    @Test
    fun `WrittenModelRefusals respects class and property overrides and separates early from supported Unknowns`() {
        // Property-level override skips @JsonView on that property; class-level override skips nested class.
        WrittenModelRefusals.requireEarly(
            all = listOf(S4ViewedPayload::class.java),
            declared = setOf("${S4ViewedPayload::class.java.name}#a"),
            models = models,
        )
        WrittenModelRefusals.requireEarly(
            all = listOf(S4NestedViewHolder::class.java),
            declared = setOf(S4ViewedPayload::class.java.name),
            models = models,
        )
        // Non-crash Unknown (abstract type with no subtype) passes requireEarly and is refused by requireSupported.
        WrittenModelRefusals.requireEarly(
            all = listOf(S4HoldsOpenAbstract::class.java),
            declared = emptySet(),
            models = models,
        )
        UnsignedValueClasses.refuse(listOf(S4State::class.java), models)
        // Runtime corruption guards (#7724 unsigned value classes) are never bypassed by schemaOverrides.
        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                schemaOverrides = mapOf(S4UnsignedHolder::class.java.name to """{"type":"object"}"""),
                models = models,
            ).complete(
                me.ahoo.wow.manifest.Manifest(
                    contexts = listOf(
                        me.ahoo.wow.manifest.ContextManifest(
                            "shop",
                            aggregates = listOf(
                                me.ahoo.wow.manifest.AggregateManifest(
                                    "stock",
                                    state = me.ahoo.wow.manifest.StateManifest(
                                        me.ahoo.wow.manifest.Manifest.schemaRef(S4UnsignedHolder::class.java.name),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            )
        }.message.orEmpty().assert().contains("unsigned")
        assertThrows<IllegalStateException> {
            WrittenModelRefusals.requireEarly(
                all = listOf(WoStaticClassMaybe::class.java),
                declared = emptySet(),
                models = models,
            )
        }.message.orEmpty().assert().contains("serialization order")
        assertThrows<IllegalStateException> {
            WrittenModelRefusals.requireSupported(
                all = listOf(S4HoldsOpenAbstract::class.java),
                statesAndEvents = emptyList(),
                commands = emptyList(),
                declared = emptySet(),
                models = models,
            )
        }.message.orEmpty().assert().contains("unsupported serializer/shape")
    }

    @Test
    fun `WrittenSchemaParity accepts open schemas, declared appended and external type ids, and property overrides`() {
        // Open schema permits @JsonAppend, external TYPE_ID, and undeclared non-sensitive properties;
        // closed schema declaring @JsonAppend and external TYPE_ID in properties also passes.
        problemsOf(
            S4AppendedBean::class.java,
            mapOf("additionalProperties" to mapOf("type" to "string")),
        ).assert().isEmpty()
        problemsOf(
            S4AppendedBean::class.java,
            mapOf("properties" to mapOf("id" to mapOf("type" to "string"), "tenant" to mapOf("type" to "string"))),
        ).assert().isEmpty()
        problemsOf(
            S4HoldsExternal::class.java,
            mapOf(
                "properties" to mapOf(
                    "kind" to mapOf("type" to "string"),
                    "payload" to mapOf("properties" to mapOf("v" to emptyMap<String, Any?>())),
                ),
            ),
        ).assert().isEmpty()

        // @Sensitive through unwrapped holder, overridden @Sensitive missing from schema, and overridden non-sensitive prop.
        problemsOf(
            S4SensitiveUnwrappedHost::class.java,
            mapOf("properties" to mapOf("id" to mapOf("type" to "string"), "note" to mapOf("type" to "string"))),
        ).single().assert().contains("@Sensitive property 'note'")
        problemsOf(
            S4SensitiveState::class.java,
            mapOf("properties" to mapOf("id" to mapOf("type" to "string"))),
            declared = setOf("${S4SensitiveState::class.java.name}#secret"),
        ).single().assert().contains("missing from schema")
        val badIdSchema = mapOf("type" to "object", "properties" to mapOf("x" to mapOf("type" to "string")))
        problemsOf(
            S4State::class.java,
            mapOf("properties" to mapOf("id" to badIdSchema)),
            declared = setOf("${S4State::class.java.name}#id"),
        ).assert().isEmpty()
    }

    @Test
    fun `WrittenSchemaParity accepts sensitive markers through refs, nullable anyOf, and allOf`() {
        // Meta-annotated @Sensitive class written without x-wow-sensitive is refused (#7812).
        problemsOf(
            S4MetaSensitiveToken::class.java,
            mapOf("properties" to mapOf("raw" to mapOf("type" to "string"))),
        ).single().assert().contains("@Sensitive type is written without x-wow-sensitive")
        problemsOf(
            S4HoldsMetaSensitive::class.java,
            mapOf(
                "properties" to mapOf(
                    "token" to mapOf("properties" to mapOf("raw" to mapOf("type" to "string"))),
                ),
            ),
        ).any { it.contains("@Sensitive type is written without x-wow-sensitive") }.assert().isTrue()

        // @Sensitive satisfied via $ref, direct nullable anyOf, and allOf.
        problemsOf(
            S4SensitiveState::class.java,
            mapOf(
                "type" to listOf("object", "null"),
                "properties" to mapOf(
                    "id" to mapOf("type" to listOf("string", "null")),
                    "secret" to mapOf("\$ref" to "#/\$defs/SecDef", "description" to "secret"),
                ),
            ),
            extraDefs = mapOf("SecDef" to mapOf("type" to "string", "x-wow-sensitive" to "CONFIDENTIAL")),
        ).assert().isEmpty()
        problemsOf(
            S4SensitiveState::class.java,
            mapOf(
                "properties" to mapOf(
                    "id" to emptyMap<String, Any?>(),
                    "secret" to mapOf(
                        "anyOf" to listOf(
                            mapOf("type" to "null"),
                            mapOf("type" to "string", "x-wow-sensitive" to "CONFIDENTIAL"),
                        ),
                    ),
                ),
            ),
        ).assert().isEmpty()
        problemsOf(
            S4SensitiveState::class.java,
            mapOf(
                "properties" to mapOf(
                    "id" to emptyMap<String, Any?>(),
                    "secret" to mapOf(
                        "anyOf" to listOf(
                            mapOf("type" to "null"),
                            mapOf("allOf" to listOf(mapOf("type" to "string", "x-wow-sensitive" to "CONFIDENTIAL"))),
                        ),
                    ),
                ),
            ),
        ).assert().isEmpty()
    }

    @Test
    fun `WrittenSchemaParity checks extra writeOnly, bad discriminator, missing refs, prefixItems, and untyped unions`() {
        // Recursive write-only, unwrapped write-only, and extra property falsely marked writeOnly.
        problemsOf(
            S4RecursiveWriteOnly::class.java,
            mapOf(
                "properties" to mapOf(
                    "id" to mapOf("type" to "string"),
                    "pin" to mapOf("type" to "string", "writeOnly" to true),
                    "ghost" to mapOf("type" to "string", "writeOnly" to true),
                    "next" to mapOf("\$ref" to "#/\$defs/${S4RecursiveWriteOnly::class.java.name}"),
                ),
            ),
        ).single().assert().contains("schema declares 'ghost'")
        problemsOf(
            S4UnwrappedWriteOnlyHost::class.java,
            mapOf(
                "properties" to mapOf(
                    "id" to mapOf("type" to "string"),
                    "label" to mapOf("type" to "string"),
                    "pin" to mapOf("type" to "string"),
                ),
            ),
        ).any { it.contains("lacks writeOnly: true") }.assert().isTrue()

        // Empty schema, prefixItems array, empty/type-only map, external/missing/cyclic $ref.
        problemsOf(S4State::class.java, emptyMap()).single().assert().contains("any value ({})")
        problemsOf(
            S4ContainersAndTree::class.java,
            mapOf(
                "properties" to mapOf(
                    "items" to mapOf("prefixItems" to listOf(mapOf("type" to "string"))),
                    "labels" to mapOf("type" to "object"),
                    "raw" to emptyMap<String, Any?>(),
                    "count" to emptyMap<String, Any?>(),
                ),
            ),
        ).assert().isEmpty()
        problemsOf(
            S4ContainersAndTree::class.java,
            mapOf(
                "properties" to mapOf(
                    "items" to emptyMap<String, Any?>(),
                    "labels" to emptyMap<String, Any?>(),
                    "raw" to emptyMap<String, Any?>(),
                    "count" to emptyMap<String, Any?>(),
                ),
            ),
        ).assert().isEmpty()
        problemsOf(S4State::class.java, mapOf("\$ref" to "https://example.com/ext.json")).single()
            .assert().contains("written as a JSON object")
        problemsOf(S4State::class.java, mapOf("\$ref" to "#/\$defs/MissingDef")).single()
            .assert().contains("written as a JSON object")
        problemsOf(
            S4State::class.java,
            mapOf("\$ref" to "#/\$defs/LoopA"),
            extraDefs = mapOf("LoopA" to mapOf("\$ref" to "#/\$defs/LoopA")),
        ).single().assert().contains("written as a JSON object")
    }

    @Test
    fun `WrittenSchemaParity guards recursive allOf refs and refuses missing union alternatives or subtypes`() {
        // Recursive $ref -> allOf -> $ref terminates without StackOverflowError.
        problemsOf(
            S4State::class.java,
            mapOf("\$ref" to "#/\$defs/AllOfLoop"),
            extraDefs = mapOf(
                "AllOfLoop" to mapOf(
                    "allOf" to listOf(
                        mapOf("\$ref" to "#/\$defs/AllOfLoop"),
                        mapOf("properties" to mapOf("id" to mapOf("type" to "string"))),
                    ),
                ),
            ),
        ).assert().isEmpty()

        // Multi-branch union without anyOf/oneOf and missing subtype (including @Sensitive branch) are refused.
        problemsOf(
            S4HoldsSecUnion::class.java,
            mapOf("properties" to mapOf("payload" to mapOf("type" to "object"))),
        ).single().assert().contains("polymorphic union has 2 subtypes", "no anyOf/oneOf alternatives")
        problemsOf(
            S4HoldsSecUnion::class.java,
            mapOf(
                "properties" to mapOf(
                    "payload" to mapOf(
                        "anyOf" to listOf(
                            mapOf(
                                "x-wow-class" to S4SecUnionA::class.java.name,
                                "properties" to mapOf("kind" to mapOf("const" to "a"), "ok" to mapOf("type" to "string")),
                            ),
                        ),
                    ),
                ),
            ),
        ).single().assert().contains(S4SecUnionB::class.java.name, "missing from schema alternatives")

        // Unmatched WRAPPER_OBJECT / WRAPPER_ARRAY / untyped sealed union alternatives are also refused.
        val unmatchedProblems = problemsOf(
            S4SingleBranchHolder::class.java,
            mapOf(
                "properties" to mapOf(
                    "wrapObj" to mapOf("anyOf" to listOf(mapOf("type" to "string"))),
                    "wrapArr" to mapOf("anyOf" to listOf(mapOf("type" to "string"))),
                    "propUnion" to mapOf("anyOf" to listOf(mapOf("type" to "string"))),
                ),
            ),
        )
        unmatchedProblems.size.assert().isEqualTo(6)
        val untypedAnyOf = mapOf("anyOf" to listOf(mapOf("type" to "object"), mapOf("type" to "object")))
        problemsOf(
            S4HoldsUntypedUnion::class.java,
            mapOf("properties" to mapOf("value" to untypedAnyOf)),
        ).size.assert().isEqualTo(2)
    }

    @Test
    fun `WrittenSchemaParity matches union wrappers, discriminators, and multi-null anyOf`() {
        // WRAPPER_OBJECT, WRAPPER_ARRAY (const, single-enum, multi-enum, unmatched), PROPERTY (const + bad enum disc).
        val unionProblems = problemsOf(
            S4SingleBranchHolder::class.java,
            mapOf(
                "properties" to mapOf(
                    "wrapObj" to mapOf(
                        "oneOf" to listOf(
                            mapOf("properties" to mapOf("a" to mapOf("properties" to mapOf("x" to mapOf("type" to "string"))))),
                            mapOf("properties" to mapOf("other" to mapOf("type" to "string"))),
                        ),
                    ),
                    "wrapArr" to mapOf(
                        "anyOf" to listOf(
                            mapOf("prefixItems" to listOf(mapOf("enum" to listOf("a", "z")), mapOf("properties" to mapOf("x" to mapOf("type" to "string"))))),
                            mapOf("prefixItems" to listOf(mapOf("enum" to listOf("a")), mapOf("properties" to mapOf("x" to mapOf("type" to "string"))))),
                            mapOf("prefixItems" to listOf(mapOf("const" to "b"), mapOf("properties" to mapOf("y" to mapOf("type" to "integer"))))),
                            mapOf("type" to "null", "description" to "annotated null"),
                        ),
                    ),
                    "propUnion" to mapOf(
                        "anyOf" to listOf(
                            mapOf("type" to "null"),
                            mapOf(
                                "properties" to mapOf(
                                    "kind" to mapOf("const" to "a"),
                                    "x" to mapOf("type" to "string"),
                                ),
                            ),
                            mapOf(
                                "x-wow-class" to S4PropSubB::class.java.name,
                                "properties" to mapOf(
                                    "kind" to mapOf("enum" to listOf("b", "c")),
                                    "y" to mapOf("type" to "integer"),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        unionProblems.any { it.contains("schema declares 'kind'") }.assert().isTrue()
        unionProblems.any { it.contains("missing from schema alternatives") }.assert().isTrue()
    }
}
