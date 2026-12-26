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

import com.fasterxml.jackson.annotation.JsonFormat
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.Serializers
import tools.jackson.databind.ser.jdk.ObjectArraySerializer
import tools.jackson.databind.ser.std.StdContainerSerializer
import tools.jackson.databind.type.ArrayType
import tools.jackson.databind.util.ClassUtil

/**
 * Replaces Jackson's [ObjectArraySerializer] for non-primitive, non-`String[]` object arrays to avoid two upstream
 * Jackson 3 defects (#11200):
 * 1. `ObjectArraySerializer._withValueTypeSerializer` calls the 4-argument constructor instead of the copy
 *    constructor, dropping `_property` (as well as `_unwrapSingle`, `_suppressableValue`, and `_suppressNulls`). When
 *    an array property carries a property-level `@JsonTypeInfo`, dynamic element lookup then contextualizes
 *    [ValueClasses.Writer] with a `null` [BeanProperty], omitting the type id.
 * 2. `ObjectArraySerializer.serializeTypedContents` looks up dynamic element serializers by raw `Class` instead of
 *    specializing generic `_elementType` (unlike `IndexedListSerializer` and `CollectionSerializer`), erasing type
 *    arguments on elements such as `Array<Box<Bare>>`.
 */
internal object ObjectArrayWriters : Serializers.Base() {
    override fun findArraySerializer(
        config: SerializationConfig,
        type: ArrayType,
        beanDescRef: BeanDescription.Supplier?,
        formatOverrides: JsonFormat.Value?,
        elementTypeSerializer: TypeSerializer?,
        elementValueSerializer: ValueSerializer<Any>?,
    ): ValueSerializer<*>? {
        if (type.contentType.isPrimitive) return null
        if (type.rawClass == Array<String>::class.java &&
            (elementValueSerializer == null || ClassUtil.isJacksonStdImpl(elementValueSerializer))
        ) {
            return null
        }
        val staticTyping = elementTypeSerializer == null && (
            config.isEnabled(MapperFeature.USE_STATIC_TYPING) ||
                (type.useStaticType() && !type.contentType.isJavaLangObject)
            )
        return Writer(type.contentType, staticTyping, elementTypeSerializer, elementValueSerializer)
    }

    internal class Writer : ObjectArraySerializer {
        constructor(
            elementType: JavaType,
            staticTyping: Boolean,
            vts: TypeSerializer?,
            elementSerializer: ValueSerializer<Any>?,
        ) : super(elementType, staticTyping, vts, elementSerializer)

        private constructor(src: ObjectArraySerializer, vts: TypeSerializer?) : super(src, vts)

        private constructor(
            src: ObjectArraySerializer,
            prop: BeanProperty?,
            vts: TypeSerializer?,
            valueSerializer: ValueSerializer<*>?,
            unwrapSingle: Boolean?,
            suppressableValue: Any?,
            suppressNulls: Boolean,
        ) : super(src, prop, vts, valueSerializer, unwrapSingle, suppressableValue, suppressNulls)

        override fun _withValueTypeSerializer(vts: TypeSerializer?): StdContainerSerializer<*> =
            Writer(this, vts)

        override fun _withResolved(
            prop: BeanProperty?,
            unwrapSingle: Boolean?,
            suppressableValue: Any?,
            suppressNulls: Boolean,
        ): ObjectArraySerializer = _withResolved(
            prop,
            _valueTypeSerializer,
            _elementSerializer,
            unwrapSingle,
            suppressableValue,
            suppressNulls,
        )

        override fun _withResolved(
            prop: BeanProperty?,
            vts: TypeSerializer?,
            ser: ValueSerializer<*>?,
            unwrapSingle: Boolean?,
            suppressableValue: Any?,
            suppressNulls: Boolean,
        ): ObjectArraySerializer =
            if (isSameContext(prop, vts, ser) && isSameInclusion(unwrapSingle, suppressableValue, suppressNulls)) {
                this
            } else {
                Writer(this, prop, vts, ser, unwrapSingle, suppressableValue, suppressNulls)
            }

        private fun isSameContext(prop: BeanProperty?, vts: TypeSerializer?, ser: ValueSerializer<*>?): Boolean =
            _property === prop && _valueTypeSerializer === vts && _elementSerializer === ser

        private fun isSameInclusion(unwrapSingle: Boolean?, suppressableValue: Any?, suppressNulls: Boolean): Boolean =
            _unwrapSingle == unwrapSingle && _suppressableValue == suppressableValue && _suppressNulls == suppressNulls

        override fun serializeTypedContents(
            value: Array<Any?>,
            g: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            if (!_elementType.hasGenericTypes() || _elementType.isArrayType) {
                super.serializeTypedContents(value, g, ctxt)
                return
            }
            val typeSer = _valueTypeSerializer
            val checkFiltering = _needToCheckFiltering(ctxt)
            var index = 0
            var elem: Any? = null
            try {
                while (index < value.size) {
                    elem = value[index]
                    if (elem == null) {
                        if (!checkFiltering || !_suppressNulls) {
                            ctxt.defaultSerializeNullValue(g)
                        }
                    } else {
                        val cc = elem.javaClass
                        val serializer = _dynamicValueSerializers.serializerFor(cc)
                            ?: _findAndAddDynamic(ctxt, ctxt.constructSpecializedType(_elementType, cc))
                        if (!checkFiltering || _shouldSerializeElement(ctxt, elem, serializer)) {
                            serializer.serializeWithType(elem, g, ctxt, typeSer)
                        }
                    }
                    index++
                }
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                wrapAndThrow(ctxt, e, elem, index)
            }
        }
    }
}
