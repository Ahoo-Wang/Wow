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

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import tools.jackson.core.JsonParser
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.PropertyName
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.deser.ValueDeserializerModifier
import tools.jackson.databind.deser.bean.BeanDeserializer
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.bean.BeanPropertyMap
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedClass
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.util.NameTransformer

/**
 * Refuses a request that gives a name its class lists in `@JsonIgnoreProperties` and has no property of, as one the
 * class does not have: a class lists it for the stored events that hold it (#10338), and no caller is told by leaving
 * it out. The class keeps its list, so that nothing else takes the value: a `@JsonAnySetter`, or a property under a
 * `@JsonAlias`. A listed name that is a property of the class, read or computed, or of a `@JsonUnwrapped` member, or
 * that holds its type id, stays as Jackson reads it, and so does one that a property of a superclass has as its
 * `@JsonAlias`.
 */
internal object GivenUpNames : SimpleModule("wow-given-up-names") {
    /** Describes a class with every property it has: some of Jackson's minors leave out one it lists as ignored. */
    private val whole = WowJson.builder().annotationIntrospector(IgnoringNone).build().deserializationConfig()

    override fun setupModule(context: SetupContext) {
        super.setupModule(context)
        context.insertAnnotationIntrospector(Aliases)
        context.addDeserializerModifier(Modifier)
    }

    private object IgnoringNone : JacksonAnnotationIntrospector() {
        override fun findPropertyIgnoralByName(
            config: MapperConfig<*>,
            annotated: Annotated,
        ): JsonIgnoreProperties.Value = JsonIgnoreProperties.Value.empty()
    }

    /** Leaves out an alias its class gives up, which Jackson 3.1 reads into a constructor's property all the same. */
    private object Aliases : NopAnnotationIntrospector() {
        override fun findPropertyAliases(config: MapperConfig<*>, annotated: Annotated): List<PropertyName>? {
            val aliases = annotated.getAnnotation(JsonAlias::class.java)?.value ?: return null
            val type = (annotated as? AnnotatedMember)?.declaringClass?.let(config::constructType) ?: return null
            val described = config.classIntrospectorInstance().introspectClassAnnotations(type)
            val listed = config.annotationIntrospector.findPropertyIgnoralByName(config, described).ignored
            return aliases.filter { it !in listed }.map(PropertyName::construct)
        }
    }

    private object Modifier : ValueDeserializerModifier() {
        override fun modifyDeserializer(
            config: DeserializationConfig,
            beanDesc: BeanDescription.Supplier,
            deserializer: ValueDeserializer<*>,
        ): ValueDeserializer<*> {
            val type = beanDesc.classInfo
            val introspector = config.annotationIntrospector
            val listed = introspector.findPropertyIgnoralByName(config, type).ignored
            // Jackson's own reader alone: one of the domain's, or a builder's, decides its names itself.
            if (listed.isEmpty() || deserializer.javaClass != BeanDeserializer::class.java) return deserializer
            val typeId = introspector.findPolymorphicTypeInfo(config, type)?.propertyName
            return Refusing(deserializer as BeanDeserializer, listed - propertiesOf(type) - setOfNotNull(typeId))
        }

        private fun propertiesOf(type: AnnotatedClass): Set<String> {
            val introspector = whole.classIntrospectorInstance()
            val described = whole.constructType(type.rawType)
            return introspector
                .introspectForDeserialization(described, introspector.introspectClassAnnotations(described))
                .findProperties().mapTo(HashSet()) { it.name }
        }
    }

    /** Jackson's reader of a class, to which each of [names] it would leave out is unknown. */
    private class Refusing(delegate: BeanDeserializer, private val names: Set<String>) : BeanDeserializer(delegate) {
        override fun handleIgnoredProperty(
            p: JsonParser,
            ctxt: DeserializationContext,
            beanOrClass: Any?,
            propName: String,
        ) {
            if (propName in names && !hasProperty(propName)) ctxt.handleUnknownProperty(p, this, beanOrClass, propName)
            super.handleIgnoredProperty(p, ctxt, beanOrClass, propName)
        }

        // Where the property that holds the class says the type id of its value.
        override fun createContextual(ctxt: DeserializationContext, property: BeanProperty?): ValueDeserializer<*> {
            val reader = super.createContextual(ctxt, property)
            val typeId = property?.member
                ?.let { ctxt.annotationIntrospector.findPolymorphicTypeInfo(ctxt.config, it) }?.propertyName
            return if (reader is Refusing && typeId in names) Refusing(reader, names - setOfNotNull(typeId)) else reader
        }

        // Where the property that holds the class lists names of its own, or has them read in any case.
        override fun withByNameInclusion(ignorable: Set<String>?, includable: Set<String>?): BeanDeserializer =
            Refusing(super.withByNameInclusion(ignorable, includable), names)

        override fun withBeanProperties(props: BeanPropertyMap): BeanDeserializerBase =
            Refusing(super.withBeanProperties(props) as BeanDeserializer, names)

        // Unwrapped, it is given no name but its own; Jackson unwraps no reader of another class than its own.
        override fun unwrappingDeserializer(
            ctxt: DeserializationContext,
            transformer: NameTransformer,
        ): ValueDeserializer<Any> = withIgnoreAllUnknown(true).unwrappingDeserializer(ctxt, transformer)
    }
}
