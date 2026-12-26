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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The closed vocabulary of the shapes a contract type's JSON takes: what Wow's JSON mappers write of a state, an event,
 * a command or a service route's body, one [Shape] per kind of node.
 *
 * It names no JSON library's class: the Manifest is plain data. The rows that say which annotation, type or serializer
 * produces a shape live with the code that reads them, each row naming one of these shapes: the compiler's
 * (`JacksonAnnotationKinds`, `JacksonLeafTypes` in `wow-compiler`), which sees annotations and declarations, and the
 * Manifest generation's (`WrittenShapes` in `manifest-tools`), which sees the serializers the mappers build.
 * `ContractShapesInventoryTest` (in `manifest-tools`) holds the two sets of rows to this vocabulary and to each other.
 */
@InternalWowApi
object ContractShapes {
    /** A kind of node of what Wow's JSON writes. */
    @InternalWowApi
    enum class Shape {
        /** A bean, its properties written by getters or fields. */
        BEAN,

        /** A written name other than the declared one: `@JsonProperty`, a naming strategy, a JVM name. */
        RENAME,

        /** The set of properties written: `@JsonIgnore`, `@JsonIgnoreProperties`, `@JsonIncludeProperties`, ... */
        IGNORAL,

        /** Whether a value is written at all: `@JsonInclude`, whose `CUSTOM` filter leaves the property optional. */
        INCLUSION,

        /** A property written only, or read only (`access`). */
        ACCESS,

        /** A scalar Wow describes (`WireTypes.SCALARS` in `manifest-tools`). */
        SCALAR,

        /** An enumeration's values: constant names, `@JsonProperty`, a scalar `@JsonValue`, `@EnumNaming`. */
        ENUM,

        /** An array, a collection, a map whose keys can be described. */
        CONTAINER,

        /** A reference (`Optional`, `AtomicReference`), written as its referent or as null. */
        REFERENCE,

        /** A polymorphic value with a type id: its subtypes listed, or sealed. */
        UNION,

        /** A bean member written in its owner's place (`@JsonUnwrapped`). */
        UNWRAPPED,

        /** An object open to names of its own: an any-getter, `@JsonAppend`. */
        OPEN_OBJECT,

        /** Jackson 3's tree (`JsonNode`). */
        TREE,

        /** A value written by a member or a serializer of its own: `@JsonValue`, a value class, a converter. */
        VALUE,

        /** A value written as its id: `@JsonIdentityInfo`, `@JsonIdentityReference`. */
        OBJECT_IDENTITY,

        /** A property written in some views only (`@JsonView`). */
        VIEW,

        /** Properties a filter chooses (`@JsonFilter`). */
        FILTER,

        /** A pair of references, one side never written (`@JsonManagedReference`, `@JsonBackReference`). */
        MANAGED_REFERENCE,

        /** A bean written in another shape (`@JsonFormat(shape = ARRAY)` on a bean or a property). */
        SHAPE_FORMAT,

        /** Anything no row classes: refused until it is classed. */
        UNKNOWN,
    }
}
