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

import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonMerge
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import com.fasterxml.jackson.annotation.OptBoolean
import me.ahoo.wow.api.annotation.InternalWowApi
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.PropertyNamingStrategy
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
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.ValueSerializerModifier
import tools.jackson.databind.ser.VirtualBeanPropertyWriter
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.util.ClassUtil
import tools.jackson.databind.util.Converter
import tools.jackson.databind.util.IgnorePropertiesUtil

/**
 * How a command's body built in process is written as JSON: with what its class reads (#7534, #7574), so that the body
 * a forward or a command topic carries reads back as the object it was written from, and holds no value its class
 * does not read, which a node of a release that lacks it would refuse as a property its command does not have. Wow
 * writes a command's body from its object through [tree], [text] and [bytes]: the cluster codec's wire, the ledger's
 * records and the Kotlin client's bodies. A schedule's stored command holds what its class reads, each value as Wow's
 * JSON writes it, and never a write-only value ([stored]); the test DSL's differences write a command with Wow's JSON,
 * which leaves its write-only values out, while a decide function's misuse names differing paths only. The test DSL
 * compares commands as written here.
 *
 * - Every property the class reads is written, a write-only one (`@JsonProperty(access = WRITE_ONLY)`) included, which
 *   Wow's JSON leaves out of everything else it writes; a Kotlin `private val` so marked is written from its field. A
 *   schedule refuses a command that holds one that is not null, which [pruned] reports: its stored command never
 *   holds one.
 * - A property the class does not read is left out: a getter with no field, setter or constructor parameter behind it
 *   (a computed property, annotated or not, a lazy one, a computed `@AggregateId`, which the command's ref carries), a
 *   read-only one, one its `@JsonIgnoreProperties` lets be written and not read, an attribute a writer appends.
 * - A property its reader reads as something else than a value is written: a polymorphic value's type id, an existing
 *   property of it (`@JsonTypeInfo(include = EXISTING_PROPERTY)` on its class, computed or read-only), or one its holder
 *   writes beside it (`EXTERNAL_PROPERTY`); an identity a property generator names (`@JsonIdentityInfo`); and a getter
 *   the class merges what it reads into (`@JsonMerge`).
 * - Where the writer cannot tell what a class reads, it leaves nothing out of it but a read-only property: a class read
 *   by a builder, a deserializer or a converter of its own (`@JsonDeserialize(builder|using|converter)`) or a creator
 *   Jackson resolves as delegating, with a mode or without; a value its property's own deserializer or converter reads,
 *   or, of a container, its values (`@JsonDeserialize(using|converter|contentUsing|contentConverter)` on the
 *   property). A value whose holder declares its type id as an existing property of it
 *   (`@JsonTypeInfo(include = EXISTING_PROPERTY)` on the property), whose class does not say which getter that is, is
 *   written whole with its read-only properties too, the type id among them: in this one shape a computed or
 *   read-only property travels, so a node of the release before whose class lacks it refuses it, as `main` wrote
 *   every shape.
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
    private val mapper: JsonMapper = StateJson.guardDomainWriting(
        WowJson.builder().addModule(WrittenAsRead).build(),
    )

    /**
     * The mapper that writes a value whole, where the writer cannot tell what its class reads: as Wow's JSON writes
     * it, its write-only properties in and its read-only ones out.
     */
    private val whole: JsonMapper = StateJson.guardDomainWriting(
        WowJson.builder().addModule(AccessAsRead).build(),
    )

    /**
     * The mapper that writes whole a value whose holder declares its type id as an existing property of it: as Wow's
     * JSON writes it, its write-only properties in and its read-only ones too, since the writer cannot tell which of
     * its getters holds the type id. In this one shape a computed or read-only property travels, so a node of the
     * release before whose class lacks it refuses it, as `main` wrote every shape.
     */
    private val wholeWithTypeId: JsonMapper = StateJson.guardDomainWriting(
        WowJson.builder().addModule(WriteOnlyWritten).build(),
    )

    /** [body] as the JSON tree this writer writes. */
    fun tree(body: Any): JsonNode = mapper.valueToTree(body)

    /**
     * The names of the properties [writer] writes of a body of [type], from the class with no instance of it, as the
     * writer's own serializer has them: this writer's by default, a write-only property included, or Wow's JSON's
     * (`WowJson.mapper`), a computed one included. Null when the serializer cannot say them from the class: one that is
     * no bean serializer (a class-level serializer of its own, `@JsonValue`, a value class, a value written whole), or a
     * bean that writes entries of its own beside its properties (`@JsonAnyGetter`). The Manifest's generation checks a
     * command's `@AggregateId` and `@OccurredAt` against both writers (#7672).
     */
    fun properties(type: Class<*>, writer: JsonMapper = mapper): Set<String>? {
        val context = writer._serializationContext()
        val serializer = context.findValueSerializer(type) as? BeanSerializerBase ?: return null
        val javaType = writer.constructType(type)
        val config = writer.serializationConfig()
        val annotated = config.classIntrospectorInstance().forOperation(config).introspectClassAnnotations(javaType)
        if (context.introspectBeanDescription(javaType, annotated).findAnyGetter() != null) return null
        return serializer.properties().asSequence().map { it.name }.toSet()
    }

    /**
     * The values this writer leaves each property of a body of [type] out for (`@JsonInclude`), by the name it writes
     * the property under: the property's own mark over its class's, as the writer's serializer has merged them. Empty
     * for a class no bean serializer writes. The Manifest's generation asks it of a write-only property, which no other
     * writer writes, to say whether a body may leave the property out (#8862).
     */
    fun inclusions(type: JavaType): Map<String, JsonInclude.Value> {
        var resolved = false
        try {
            val serializer = mapper._serializationContext().findValueSerializer(type) as? BeanSerializerBase
            val result = if (serializer == null) {
                emptyMap()
            } else {
                val config = mapper.serializationConfig()
                serializer.properties().asSequence().filterIsInstance<BeanPropertyWriter>()
                    .associate { it.name to it.findPropertyInclusion(config, it.type.rawClass) }
            }
            resolved = true
            return result
        } finally {
            if (!resolved) mapper.clearCaches()
        }
    }

    /** [body] as the JSON text this writer writes. */
    fun text(body: Any): String = mapper.writeValueAsString(body)

    /** [body] as the JSON text this writer writes for declared [type] (preserving generic bindings and polymorphic wrappers). */
    fun text(body: Any, type: JavaType): String {
        var completed = false
        try {
            val result = mapper.writerFor(type).writeValueAsString(body)
            completed = true
            return result
        } finally {
            if (!completed) mapper.clearCaches()
        }
    }

    /** [body] as the JSON bytes this writer writes. */
    fun bytes(body: Any): ByteArray = mapper.writeValueAsBytes(body)

    /**
     * [body] as a schedule stores it ([pruned]): [shown], the tree of the text Wow's JSON writes of [body], pruned to
     * the paths of this writer's text of it, read back as [shown] was, so their numbers are of one kind.
     */
    fun stored(body: Any, shown: JsonNode): Pruned = pruned(WowJson.mapper.readTree(text(body)), shown)

    /**
     * [shown], a body as Wow's JSON writes it, pruned to the paths of [written], the same body as this writer writes
     * it: what the body's class reads, each value as Wow's JSON wrote it ([Pruned.tree]). It never takes a value from
     * [written]: a path only [written] holds is the constant `null` in the tree, so a write-only value is never in it,
     * and a write-only value that held `null` reads back as `null`, not as its default. Paths are compared below the
     * same paths, so a write-only value is found wherever it is held, below a value of a shape no schema states
     * included.
     */
    fun pruned(written: JsonNode, shown: JsonNode): Pruned {
        val writeOnly = ArrayList<String>()
        val unpaired = ArrayList<String>()
        val tree = prune("", written, shown, writeOnly, unpaired)
        return Pruned(tree, writeOnly, unpaired)
    }

    /**
     * A body Wow's JSON wrote, pruned to what its class reads ([pruned]): the [tree], each of whose values is the value
     * Wow's JSON wrote at its path or the constant `null`, and the paths where the two writings disagree, each a path
     * from the body (a property by its name after a `.`, an item by its position, `lines[0].pin`).
     *
     * [writeOnly] are the values this writer writes, not null, and Wow's JSON leaves out: a write-only value that is
     * null holds no secret. [unpaired] are those the two writings do not pair: an object against an array or a scalar,
     * arrays of other sizes, a scalar that differs (a class written as an array, of which Wow's JSON leaves a
     * write-only item out, among them); the tree holds Wow's JSON's value there, nothing pruned by guess. A computed
     * property, which Wow's JSON writes and this writer does not, is neither: it is pruned.
     */
    @InternalWowApi
    class Pruned(val tree: JsonNode, val writeOnly: List<String>, val unpaired: List<String>) {
        /** Whether the two writings agree on every path this writer writes. */
        val agrees: Boolean get() = writeOnly.isEmpty() && unpaired.isEmpty()
    }

    /** [shown] below [path], pruned to the paths of [written]; into [writeOnly] and [unpaired], where they disagree. */
    private fun prune(
        path: String,
        written: JsonNode,
        shown: JsonNode,
        writeOnly: MutableList<String>,
        unpaired: MutableList<String>,
    ): JsonNode = when {
        written.isObject && shown.isObject -> JsonNodeFactory.instance.objectNode().also { tree ->
            written.properties().forEach { (name, value) ->
                val at = if (path.isEmpty()) name else "$path.$name"
                val other = shown.get(name)
                if (other != null) {
                    tree.set(name, prune(at, value, other, writeOnly, unpaired))
                } else {
                    if (!value.isNull) writeOnly += at
                    tree.putNull(name)
                }
            }
        }
        written.isArray && shown.isArray && written.size() == shown.size() ->
            JsonNodeFactory.instance.arrayNode().also { tree ->
                written.forEachIndexed { index, item ->
                    tree.add(prune("$path[$index]", item, shown.get(index), writeOnly, unpaired))
                }
            }
        else -> {
            if (written != shown) unpaired += path
            shown
        }
    }

    /** Writes what a class reads: its access marks read from the reader's side, and its other properties left out. */
    private object WrittenAsRead : SimpleModule("wow-command-body") {
        override fun setupModule(context: SetupContext) {
            super.setupModule(context)
            context.insertAnnotationIntrospector(ReadersAccess)
            context.addSerializerModifier(ReadProperties)
        }
    }

    /** Writes a write-only property, as its reader reads it, and every other property as Wow's JSON writes it. */
    private object WriteOnlyWritten : SimpleModule("wow-command-body-type-id") {
        override fun setupModule(context: SetupContext) {
            super.setupModule(context)
            context.insertAnnotationIntrospector(WriteOnlyAsRead)
        }
    }

    /** A write-only property's access as its reader has it, which reads and so writes it; any other access as marked. */
    private object WriteOnlyAsRead : NopAnnotationIntrospector() {
        override fun findPropertyAccess(config: MapperConfig<*>, ann: Annotated): JsonProperty.Access? =
            JsonProperty.Access.READ_WRITE
                .takeIf { ann.getAnnotation(JsonProperty::class.java)?.access == JsonProperty.Access.WRITE_ONLY }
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
            // The introspectors name a field and a constructor's parameter; a getter is named as Jackson names one.
            val implicit = config.annotationIntrospector.findImplicitPropertyName(config, member)
                ?: (member as? AnnotatedMethod)?.let { getterName(config, type, it) }
            val name = property.value.ifEmpty { null } ?: implicit?.let { renamed(config, type, member, it) }
            return name in readOtherwise(type)
        }

        /**
         * [name], the implicit name of [member], as the naming strategy of [type] (`@JsonNaming`) renames it: Wow's
         * JSON names no strategy of its own, and an explicit name is never renamed.
         */
        private fun renamed(
            config: MapperConfig<*>,
            type: AnnotatedClass,
            member: AnnotatedMember,
            name: String
        ): String {
            val declared = config.annotationIntrospector.findNamingStrategy(config, type) as? Class<*> ?: return name
            val strategy = ClassUtil.createInstance(
                declared,
                config.canOverrideAccessModifiers()
            ) as PropertyNamingStrategy
            return when (member) {
                is AnnotatedMethod -> strategy.nameForGetterMethod(config, member, name)
                is AnnotatedField -> strategy.nameForField(config, member, name)
                else -> strategy.nameForConstructorParameter(config, member as AnnotatedParameter, name)
            }
        }

        /** The property [getter] of [type] reads, as Jackson names a getter (`getX`, `isX`). */
        private fun getterName(config: MapperConfig<*>, type: AnnotatedClass, getter: AnnotatedMethod): String? =
            config.accessorNaming.forPOJO(config, type).let { naming ->
                naming.findNameForRegularGetter(getter, getter.name) ?: naming.findNameForIsGetter(getter, getter.name)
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
            val read = readByWow(description.type)
            val otherwise = readOtherwise(description.classInfo) + beanProperties.mapNotNull { it.externalTypeId() }
            return beanProperties.filterTo(ArrayList()) { writer ->
                writer !is VirtualBeanPropertyWriter && (writer.name in otherwise || writer.name in read)
            }.onEach { writer ->
                when {
                    writer.hasSerializer() -> Unit
                    writer.holdsExistingTypeId() -> writer.assignSerializer(WrittenWithTypeId)
                    writer.readByItsOwn() -> writer.assignSerializer(WrittenWhole)
                }
            }
        }

        /**
         * The wire names of the properties Wow's JSON reads into [type], from `WowJson.mapper`'s own deserialization
         * description (without [ReadersAccess] flipping access marks), with `@JsonIgnoreProperties` and
         * `@JsonIncludeProperties` applied as Jackson applies them when reading (#7852).
         */
        private fun readByWow(type: JavaType): Set<String> {
            val config = WowJson.mapper.deserializationConfig()
            val introspector = config.classIntrospectorInstance()
            val readType = config.constructType(type.rawClass)
            val description = introspector.introspectForDeserialization(
                readType,
                introspector.introspectClassAnnotations(readType),
            )
            val ignored = config.getDefaultPropertyIgnorals(description.beanClass, description.classInfo)
                .findIgnoredForDeserialization()
            val included = config.getDefaultPropertyInclusions(description.beanClass, description.classInfo).included
            return description.findProperties()
                .filter { property ->
                    property.isRead() && !IgnorePropertiesUtil.shouldIgnore(property.name, ignored, included)
                }
                .mapTo(HashSet()) { it.name }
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
         * tell what it reads: by a builder, a deserializer or a converter of its own, or a delegating creator.
         */
        private fun readWhole(description: BeanDescription): Boolean {
            val deserialize = description.classInfo.getAnnotation(JsonDeserialize::class.java)
            return deserialize != null && (
                deserialize.builder.java != Void::class.java ||
                    deserialize.using.java != ValueDeserializer.None::class.java ||
                    deserialize.converter.java != Converter.None::class.java
                ) ||
                delegated(description.type)
        }

        /**
         * Whether Wow's JSON reads [type] through a delegating creator and no properties-based one: as Jackson resolves
         * its creators, an explicit mode or not, rather than deciding it again.
         */
        private fun delegated(type: JavaType): Boolean {
            val config = WowJson.mapper.deserializationConfig()
            val introspector = config.classIntrospectorInstance()
            val read = config.constructType(type.rawClass)
            val creators = introspector.introspectForDeserialization(
                read,
                introspector.introspectClassAnnotations(read)
            )
                .potentialCreators
            return creators.hasDelegating() && !creators.hasPropertiesBased()
        }

        /**
         * Whether this property's value, or a container's values, is read by a reader of its own: a deserializer or a
         * converter, of the value or of its contents. A map's keys are written by their key serializers, which this
         * writer leaves alone, so a key deserializer of its own changes nothing it writes.
         */
        private fun BeanPropertyWriter.readByItsOwn(): Boolean = getAnnotation(JsonDeserialize::class.java)?.let {
            it.using.java != ValueDeserializer.None::class.java || it.converter.java != Converter.None::class.java ||
                it.contentUsing.java != ValueDeserializer.None::class.java ||
                it.contentConverter.java != Converter.None::class.java
        } == true

        /** The type id this property's value carries beside it, which its holder writes (`EXTERNAL_PROPERTY`). */
        private fun BeanPropertyWriter.externalTypeId(): String? = getAnnotation(JsonTypeInfo::class.java)
            ?.takeIf { it.include == JsonTypeInfo.As.EXTERNAL_PROPERTY }?.idProperty()

        /** Whether this property declares its value's type id as an existing property of the value. */
        private fun BeanPropertyWriter.holdsExistingTypeId(): Boolean =
            getAnnotation(JsonTypeInfo::class.java)?.include == JsonTypeInfo.As.EXISTING_PROPERTY
    }

    /**
     * Writes a value whole ([whole]) where the writer cannot tell what reads it: a value, or a container's values, its
     * property's own deserializer or converter reads.
     */
    private object WrittenWhole : ValueSerializer<Any>() {
        override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            whole.writeValue(gen, value)
        }

        // A type id is written with the value, as Wow's JSON writes it: nothing to add around it.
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
     * Writes whole ([wholeWithTypeId]) a value whose holder declares its type id as an existing property of it, which
     * the value's class does not say which getter holds: its read-only properties in, the type id among them.
     */
    private object WrittenWithTypeId : ValueSerializer<Any>() {
        override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
            wholeWithTypeId.writeValue(gen, value)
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
