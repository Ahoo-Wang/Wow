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

import tools.jackson.databind.BeanDescription
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.ValueSerializerModifier
import tools.jackson.databind.ser.jdk.ObjectArraySerializer
import tools.jackson.databind.ser.std.StdContainerSerializer
import tools.jackson.databind.type.ArrayType

/**
 * Wraps Jackson's stock [ObjectArraySerializer] via [ValueSerializerModifier] to avoid two upstream Jackson 3 defects
 * (#11200) while preserving Jackson's own `_staticTyping`, `String[]`, and primitive-array decisions across versions:
 * 1. `ObjectArraySerializer._withValueTypeSerializer` calls the 4-argument constructor instead of the copy
 *    constructor, dropping `_property`, `_unwrapSingle`, `_suppressableValue`, and `_suppressNulls`. When an array
 *    property carries a property-level `@JsonTypeInfo`, dynamic element lookup then contextualizes
 *    [ValueClasses.Writer] with a `null` [BeanProperty], omitting the type id; ordinary polymorphic arrays also lose
 *    property-level `@JsonFormat`, `@JsonIgnoreProperties`, and `@JsonInclude(content = ...)`.
 * 2. `ObjectArraySerializer.serializeTypedContents` looks up dynamic element serializers by raw `Class` instead of
 *    specializing generic `_elementType` (unlike `IndexedListSerializer` and `CollectionSerializer`), erasing type
 *    arguments on elements such as `Array<Box<Bare>>` and nested `Array<Array<Box<Typed>>>`.
 */
internal object ObjectArrayWriters : ValueSerializerModifier() {
    override fun modifyArraySerializer(
        config: SerializationConfig,
        valueType: ArrayType,
        beanDescRef: BeanDescription.Supplier,
        serializer: ValueSerializer<*>,
    ): ValueSerializer<*> =
        if (serializer.javaClass == ObjectArraySerializer::class.java) {
            Writer(serializer as ObjectArraySerializer)
        } else {
            serializer
        }

    internal class Writer : ObjectArraySerializer {
        /**
         * `ObjectArraySerializer(src, vts)` copies `_elementType`, `_staticTyping`, and `_elementSerializer` but
         * overwrites `_valueTypeSerializer`. Re-lookup the class-level element [TypeSerializer] on contextualization
         * for the uncontextualized wrapper created in [modifyArraySerializer].
         */
        private val resolveElementTypeSerializer: Boolean

        constructor(src: ObjectArraySerializer) : super(src, null) {
            resolveElementTypeSerializer = true
        }

        private constructor(src: ObjectArraySerializer, vts: TypeSerializer?) : super(src, vts) {
            resolveElementTypeSerializer = false
        }

        private constructor(
            src: ObjectArraySerializer,
            prop: BeanProperty?,
            vts: TypeSerializer?,
            valueSerializer: ValueSerializer<*>?,
            unwrapSingle: Boolean?,
            suppressableValue: Any?,
            suppressNulls: Boolean,
        ) : super(src, prop, vts, valueSerializer, unwrapSingle, suppressableValue, suppressNulls) {
            resolveElementTypeSerializer = false
        }

        override fun createContextual(
            ctxt: SerializationContext,
            property: BeanProperty?,
        ): ValueSerializer<*> {
            if (resolveElementTypeSerializer && _valueTypeSerializer == null) {
                val vts = ctxt.findTypeSerializer(_elementType)
                if (vts != null) {
                    return Writer(this, vts).createContextual(ctxt, property)
                }
            }
            return super.createContextual(ctxt, property)
        }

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

        override fun _findAndAddDynamic(
            ctxt: SerializationContext,
            type: Class<*>,
        ): ValueSerializer<Any> =
            if (_elementType.hasGenericTypes()) {
                _findAndAddDynamic(ctxt, ctxt.constructSpecializedType(_elementType, type))
            } else {
                super._findAndAddDynamic(ctxt, type)
            }
    }
}
