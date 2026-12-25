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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.CommandBodyProperties
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

data class BodyStock(val quantity: Int)

/** A command a serializer of its own writes: no writer can say its properties from the class. */
@tools.jackson.databind.annotation.JsonSerialize(using = OwnBodySerializer::class)
data class OwnBody(val productId: String)

class OwnBodySerializer : tools.jackson.databind.ValueSerializer<OwnBody>() {
    override fun serialize(
        value: OwnBody,
        gen: tools.jackson.core.JsonGenerator,
        ctxt: tools.jackson.databind.SerializationContext,
    ) {
        gen.writeStartObject()
        gen.writeStringProperty("productId", value.productId)
        gen.writeEndObject()
    }
}

/** A command that writes entries of its own beside its properties. */
data class EntriesBody(val quantity: Int) {
    @get:com.fasterxml.jackson.annotation.JsonAnyGetter
    val entries: Map<String, String> get() = mapOf("productId" to "p-1")

    @Suppress("UnusedParameter")
    @com.fasterxml.jackson.annotation.JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** A command written as one of its values. */
data class ValueBody(@get:com.fasterxml.jackson.annotation.JsonValue val productId: String)

/** A command read through a delegating creator, which the body a node writes writes whole: still asked. */
class DelegatedBody
@com.fasterxml.jackson.annotation.JsonCreator(mode = com.fasterxml.jackson.annotation.JsonCreator.Mode.DELEGATING)
constructor(val productId: String)

/** An id Wow's JSON leaves out and the body a node writes holds (#7657): every node reads it from the body. */
data class WriteOnlyId(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val productId: String, val quantity: Int)

/** A time the body a node writes holds, which a forward carries and the command reads back on the other node. */
data class WriteOnlyTime(val source: String, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val placedAt: Long)

data class SetterIgnored(@set:JsonIgnore var productId: String, val quantity: Int)

@Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JsonIgnore
annotation class HiddenMark

data class Bundled(@get:HiddenMark val productId: String, val quantity: Int)

@JsonIgnoreProperties("productId")
data class Listed(val productId: String, val quantity: Int)

/** Written, as its getter is allowed, and never read back, as a computed id is: the ref carries it. */
@JsonIgnoreProperties(value = ["productId"], allowGetters = true)
data class IdWrittenOnly(val productId: String?, val quantity: Int)

/** A computed id: Wow's JSON writes it and reads none of it, and the command computes it. */
data class IdComputed(val warehouse: String, val code: String) {
    val productId: String get() = "$warehouse-$code"
}

/** Read, as its setter is allowed, and never written. */
@JsonIgnoreProperties(value = ["productId"], allowSetters = true)
data class IdReadOnly(val productId: String, val quantity: Int)

data class OccurredHidden(val source: String, @set:JsonIgnore var placedAt: Long)

/** A stored time Wow's JSON writes and the class does not read (#7705): a forward's body leaves it out. */
@JsonIgnoreProperties(value = ["placedAt"], allowGetters = true)
data class OccurredWrittenOnly(val source: String, val placedAt: Long?)

/** A computed time: Wow's JSON writes it, and the command computes it on every node. */
data class OccurredComputed(val source: String) {
    val placedAt: Long get() = 1_764_000_000_000
}

open class ParamMarked(@JsonIgnore open val productId: String)

/** The superclass's mark is on its own constructor's parameter: Jackson reads this class through its own. */
class Redeclared(override val productId: String, val quantity: Int) : ParamMarked(productId)

abstract class GetterMarked {
    @get:JsonIgnore
    abstract val productId: String
}

/** The nearer mark sets the inherited one back. */
class SetBack(@get:JsonIgnore(false) override val productId: String, val quantity: Int) : GetterMarked()

data class IdRenamed(@JsonProperty("stock") val productId: String, val quantity: Int)

/**
 * A command's `@AggregateId` and `@OccurredAt` properties are properties Wow's JSON writes (#7672): the Manifest
 * generation, which has the classes loaded, asks Wow's JSON itself which it writes, so a mark the compiler cannot weigh
 * as Jackson does (a setter's, a bundle's, a Java bean accessor's, an interface's, a superclass constructor's, one set
 * back) is decided as Jackson decides it. One it writes and reads none of, a computed id, is one: the ref carries it.
 */
class CommandBodyPropertiesTest {
    private fun fragment(type: Class<*>, idProperty: String? = null, occurredAtProperty: String? = null) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "stock",
                        state = StateManifest(schemaRef(BodyStock::class.java.name)),
                        commands = listOf(
                            CommandManifest(
                                "Reserve",
                                schema = schemaRef(type.name),
                                idProperty = idProperty,
                                occurredAtProperty = occurredAtProperty,
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader).complete(fragment)

    private fun refusal(fragment: Manifest): String =
        assertThrows<IllegalStateException> { complete(fragment) }.message.orEmpty()

    @Test
    fun `an id property neither a node's body nor Wow's JSON writes should fail the generation, named`() {
        listOf(
            SetterIgnored::class.java to "productId",
            Bundled::class.java to "productId",
            Listed::class.java to "productId",
            JavaIgnoredGetter::class.java to "stockId",
            JavaMarkedRecord::class.java to "stockId",
        ).forEach { (type, property) ->
            refusal(fragment(type, idProperty = property)).assert().describedAs(type.name).contains(
                "shop.stock command Reserve (${type.name}): its @AggregateId property $property is written neither by a " +
                    "node's body nor by Wow's JSON",
                "Commands whose bodies hold no property Wow reads their aggregate's id or their time from",
            )
        }
    }

    @Test
    fun `an id property its class reads and neither writer writes should fail too`() {
        // Its getter is ignored for writing (`allowSetters`): the body a node writes holds none of it either.
        refusal(fragment(IdReadOnly::class.java, idProperty = "productId")).assert().contains(
            "(${IdReadOnly::class.java.name}): its @AggregateId property productId is written neither by a node's body " +
                "nor by Wow's JSON",
        )
    }

    @Test
    fun `a command a writer cannot say the properties of from its class should pass, unknown`() {
        val asObject = """{"type":"object","properties":{"productId":{"type":"string"}}}"""
        listOf(OwnBody::class.java, EntriesBody::class.java, ValueBody::class.java).forEach { type ->
            val overrides = mapOf(type.name to asObject).takeIf { type != EntriesBody::class.java }.orEmpty()
            SchemaIntrospector(javaClass.classLoader, overrides).complete(fragment(type, idProperty = "productId"))
                .defs.assert().describedAs(type.name).isNotEmpty()
        }
        // A delegating creator's class passes CommandBodyProperties (and is refused by #7959 at completion); a missing property is still refused first.
        CommandBodyProperties.problems(
            fragment(DelegatedBody::class.java, idProperty = "productId"),
            mapOf(DelegatedBody::class.java.name to DelegatedBody::class.java),
        ).assert().isEmpty()
        refusal(fragment(DelegatedBody::class.java, idProperty = "missing")).assert()
            .contains("its @AggregateId property missing is written neither by a node's body nor by Wow's JSON")
    }

    @Test
    fun `an occurred-at property Wow's JSON does not carry should fail the generation, named`() {
        refusal(fragment(OccurredHidden::class.java, occurredAtProperty = "placedAt")).assert().contains(
            "shop.stock command Reserve (${OccurredHidden::class.java.name}): its @OccurredAt property placedAt is " +
                "written neither by a node's body nor by Wow's JSON",
        )
    }

    @Test
    fun `a stored occurred-at property only Wow's JSON writes should fail the generation, a forward leaving it out`() {
        refusal(fragment(OccurredWrittenOnly::class.java, occurredAtProperty = "placedAt")).assert().contains(
            "shop.stock command Reserve (${OccurredWrittenOnly::class.java.name}): its @OccurredAt property " +
                "placedAt is stored, and only Wow's JSON writes it: the body a node writes leaves it out, so a " +
                "command forwarded to its owner records the owner's clock",
        )
        // A computed time is computed again on every node; an id Wow's JSON alone writes is carried by the ref.
        complete(fragment(OccurredComputed::class.java, occurredAtProperty = "placedAt")).defs.assert().isNotEmpty()
        val idWrittenOverride = mapOf(
            IdWrittenOnly::class.java.name to
                """{"type":"object","properties":{"productId":{"type":["string","null"]},""" +
                """"quantity":{"type":"integer","format":"int32"}}}""",
        )
        SchemaIntrospector(javaClass.classLoader, idWrittenOverride)
            .complete(fragment(IdWrittenOnly::class.java, idProperty = "productId")).defs.assert().isNotEmpty()
    }

    @Test
    fun `a property one of the two writers writes should be generated, whatever marks the compiler sees`() {
        listOf(
            fragment(Redeclared::class.java, idProperty = "productId"),
            fragment(SetBack::class.java, idProperty = "productId"),
            // Named as Jackson writes it, which is what the Manifest gives.
            fragment(IdRenamed::class.java, idProperty = "stock"),
            // Written and never read back, as a computed id is.
            fragment(IdComputed::class.java, idProperty = "productId"),
            // Written by the body a node writes alone, which every node reads it from (#7657).
            fragment(WriteOnlyId::class.java, idProperty = "productId"),
            fragment(WriteOnlyTime::class.java, occurredAtProperty = "placedAt"),
        ).forEach { fragment ->
            complete(fragment).defs.assert().isNotEmpty()
        }
        val idWrittenOverride = mapOf(
            IdWrittenOnly::class.java.name to
                """{"type":"object","properties":{"productId":{"type":["string","null"]},""" +
                """"quantity":{"type":"integer","format":"int32"}}}""",
        )
        SchemaIntrospector(javaClass.classLoader, idWrittenOverride)
            .complete(fragment(IdWrittenOnly::class.java, idProperty = "productId")).defs.assert().isNotEmpty()
    }
}
