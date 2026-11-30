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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonMerge
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import com.fasterxml.jackson.annotation.OptBoolean
import me.ahoo.wow.api.annotation.InternalWowApi
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedClass
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.ValueSerializerModifier

/**
 * How a command's body built in process is written as JSON: with what its class reads (#7534, #7574), so that the body
 * a forward, a command topic or a stored schedule carries reads back as the object it was written from, and holds no
 * value its class does not read, which a node of a release that lacks it would refuse as a property its command does
 * not have. Wow writes a command's body from its object through [tree], [text] and [bytes]: the cluster codec's wire, a
 * schedule's stored command, the ledger's records and the Kotlin client's bodies. A message about a command (a decide
 * function's misuse, the test DSL's differences) writes it with Wow's JSON instead, which leaves its write-only values
 * out, and the test DSL compares commands as written here.
 *
 * - Every property the class reads is written, a write-only one (`@JsonProperty(access = WRITE_ONLY)`) included, which
 *   Wow's JSON leaves out of everything else it writes; a Kotlin `private val` so marked is written from its field.
 * - A property the class does not read is left out: a getter with no field, setter or constructor parameter behind it
 *   (a computed property, annotated or not, a lazy one, a computed `@AggregateId`, which the command's ref carries), a
 *   read-only one, one its `@JsonIgnoreProperties` lets be written and not read, an attribute a writer appends.
 * - A property its reader reads as something else than a value is written: a polymorphic value's type id, an existing
 *   property of it (`@JsonTypeInfo(include = EXISTING_PROPERTY)` on its class, computed or read-only), or one its holder
 *   writes beside it (`EXTERNAL_PROPERTY`); an identity a property generator names (`@JsonIdentityInfo`); and a getter
 *   the class merges what it reads into (`@JsonMerge`).
 * - Where the writer cannot tell what a class reads, it leaves nothing out of it but a read-only property: a class read
 *   by a builder, a deserializer of its own or a delegating creator (`@JsonDeserialize(builder|using)`,
 *   `@JsonCreator(mode = DELEGATING)`), and a value whose holder declares its type id as an existing property of it
 *   (`@JsonTypeInfo(include = EXISTING_PROPERTY)` on the property), whose class does not say which getter that is.
 * - A `null` is written as `null` and a default as its value, unless the class says otherwise (`@JsonInclude`): a
 *   nullable property whose default is not `null` reads a missing value as that default.
 * - A value written by a serializer of its own (`@JsonSerialize(using = …)`, `@JsonValue`) is written as it writes it,
 *   and the entries of a `@JsonAnyGetter` as it gives them, which its `@JsonAnySetter` reads, or, with none, which a
 *   node refuses.
 *
 * A property the class reads and has no getter for (a Java setter with no getter, a Kotlin `private val` constructor
 * parameter that is not write-only), or one it ignores, cannot be carried: set in code, its value stays where the
 * command was built.
 */
@InternalWowApi
object CommandBodyJson {
    /** The mapper that writes a command's body: Wow's configuration, writing what the body's class reads. */
    private val mapper: JsonMapper = WowJson.builder().addModule(WrittenAsRead).build()

    /**
     * The mapper that writes a value whole, where the writer cannot tell what its class reads: as Wow's JSON writes
     * it, its write-only properties in and its read-only ones out.
     */
    private val whole: JsonMapper = WowJson.builder().addModule(AccessAsRead).build()

    /** [body] as the JSON tree this writer writes. */
    fun tree(body: Any): JsonNode = mapper.valueToTree(body)

    /** [body] as the JSON text this writer writes. */
    fun text(body: Any): String = mapper.writeValueAsString(body)

    /** [body] as the JSON bytes this writer writes. */
    fun bytes(body: Any): ByteArray = mapper.writeValueAsBytes(body)

    /** Writes what a class reads: its access marks read from the reader's side, and its other properties left out. */
    private object WrittenAsRead : SimpleModule("wow-command-body") {
        override fun setupModule(context: SetupContext) {
            super.setupModule(context)
            context.insertAnnotationIntrospector(ReadersAccess)
            context.addSerializerModifier(ReadProperties)
        }
    }

    /** Reads the access marks from the reader's side, leaving out nothing else. */
    private object AccessAsRead : SimpleModule("wow-command-body-whole") {
        override fun setupModule(context: SetupContext) {
            super.setupModule(context)
            context.insertAnnotationIntrospector(ReadersAccess)
        }
    }

    /**
     * A property's access as its reader has it: a write-only property, which the class reads, is written, and a
     * read-only one, which it does not read, is not, unless the reader reads it as its class's type id or identity
     * ([readOtherwise]).
     */
    private object ReadersAccess : NopAnnotationIntrospector() {
        override fun findPropertyAccess(config: MapperConfig<*>, ann: Annotated): JsonProperty.Access? {
            val property = ann.getAnnotation(JsonProperty::class.java) ?: return null
            return when (property.access) {
                JsonProperty.Access.WRITE_ONLY -> JsonProperty.Access.READ_WRITE
                JsonProperty.Access.READ_ONLY ->
                    if (readOtherwise(config, ann, property)) null else JsonProperty.Access.WRITE_ONLY

                else -> null
            }
        }

        /** Whether [ann], marked [property], holds the type id or the identity of the class that declares it. */
        private fun readOtherwise(config: MapperConfig<*>, ann: Annotated, property: JsonProperty): Boolean {
            val member = ann as? AnnotatedMember ?: return false
            val type = config.classIntrospectorInstance()
                .introspectClassAnnotations(config.constructType(member.declaringClass))
            val name = property.value.ifEmpty { null }
                ?: config.annotationIntrospector?.findImplicitPropertyName(config, member)
                ?: implicitName(config, type, member)
            return name in readOtherwise(type)
        }

        /** The name of [member] of [type] as Jackson names an accessor that names none. */
        private fun implicitName(config: MapperConfig<*>, type: AnnotatedClass, member: AnnotatedMember): String? =
            when (member) {
                is AnnotatedField -> member.name
                is AnnotatedMethod -> config.accessorNaming.forPOJO(config, type).let { naming ->
                    naming.findNameForRegularGetter(member, member.name) ?: naming.findNameForIsGetter(member, member.name)
                }

                else -> null
            }
    }

    /** Leaves out a property the class does not read. */
    private object ReadProperties : ValueSerializerModifier() {
        override fun changeProperties(
            config: SerializationConfig,
            beanDesc: BeanDescription.Supplier,
            beanProperties: List<BeanPropertyWriter>,
        ): List<BeanPropertyWriter> {
            val description = beanDesc.get()
            if (readWhole(description)) {
                return beanProperties
            }
            val read = description.findProperties().filter { it.isRead() }.mapTo(HashSet()) { it.name }
            val ignored = config.getDefaultPropertyIgnorals(description.beanClass, description.classInfo)
                ?.findIgnoredForDeserialization().orEmpty()
            val otherwise = readOtherwise(description.classInfo) + beanProperties.mapNotNull { it.externalTypeId() }
            return beanProperties.filterTo(ArrayList()) { writer ->
                writer.name in otherwise || (writer.name in read && writer.name !in ignored)
            }.onEach { writer ->
                if (writer.holdsExistingTypeId() && !writer.hasSerializer()) writer.assignSerializer(WrittenWhole)
            }
        }

        /**
         * Whether the class reads the property: into a field, through a setter, as a constructor's parameter, or by
         * merging into what its getter gives.
         */
        private fun BeanPropertyDefinition.isRead(): Boolean =
            hasField() || hasSetter() || hasConstructorParameter() ||
                getter?.getAnnotation(JsonMerge::class.java)?.let { it.value != OptBoolean.FALSE } == true

        /**
         * Whether a reader of [description]'s class reads it otherwise than property by property, so the writer cannot
         * tell what it reads: by a builder, a deserializer of its own or a delegating creator.
         */
        private fun readWhole(description: BeanDescription): Boolean {
            val deserialize = description.classInfo.getAnnotation(JsonDeserialize::class.java)
            val creators = description.constructorsWithMode.map { it.metadata } +
                description.factoryMethodsWithMode.map { it.metadata }
            return deserialize != null && (
                deserialize.builder.java != Void::class.java ||
                    deserialize.using.java != ValueDeserializer.None::class.java
                ) ||
                JsonCreator.Mode.DELEGATING in creators
        }

        /** The type id this property's value carries beside it, which its holder writes (`EXTERNAL_PROPERTY`). */
        private fun BeanPropertyWriter.externalTypeId(): String? = getAnnotation(JsonTypeInfo::class.java)
            ?.takeIf { it.include == JsonTypeInfo.As.EXTERNAL_PROPERTY }?.idProperty()

        /** Whether this property declares its value's type id as an existing property of the value. */
        private fun BeanPropertyWriter.holdsExistingTypeId(): Boolean =
            getAnnotation(JsonTypeInfo::class.java)?.include == JsonTypeInfo.As.EXISTING_PROPERTY
    }

    /**
     * Writes a value whole ([whole]), a value whose holder declares its type id as an existing property of it: the
     * value's class does not say which of its getters holds it, and the value writes it itself.
     */
    private object WrittenWhole : ValueSerializer<Any>() {
        override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            whole.writeValue(gen, value)
        }

        // The type id is an existing property of the value, written with it: nothing to add around it.
        override fun serializeWithType(
            value: Any,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: TypeSerializer
        ) {
            serialize(value, gen, ctxt)
        }
    }

    /**
     * The properties of [type] its reader reads as something else than a value, as Jackson resolves its class's
     * annotations, its supertypes' among them: its type id, when it is an existing property, and its identity, when a
     * property generator names it.
     */
    private fun readOtherwise(type: AnnotatedClass): Set<String> = setOfNotNull(
        type.getAnnotation(JsonTypeInfo::class.java)?.takeIf { it.include == JsonTypeInfo.As.EXISTING_PROPERTY }
            ?.idProperty(),
        type.getAnnotation(JsonIdentityInfo::class.java)
            ?.takeIf { it.generator == ObjectIdGenerators.PropertyGenerator::class }?.property,
    )

    /** The property this type id is written under: the one it names, else its kind's default. */
    private fun JsonTypeInfo.idProperty(): String = property.ifEmpty { use.defaultPropertyName }
}
