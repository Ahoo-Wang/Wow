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
 * a command or a service route's body, one [Shape] per kind of node, each with the [Verdict] the contract gives it.
 *
 * It names no JSON library's class: the Manifest is plain data. The rows that say which annotation, type or serializer
 * produces a shape live with the code that reads them, each row naming one of these shapes: the compiler's
 * (`JacksonAnnotationKinds`, `JacksonLeafTypes` in `wow-compiler`), which sees annotations and declarations, and the
 * Manifest generation's (`WrittenShapes` in `manifest-tools`), which sees the serializers the mappers build.
 * `ContractShapesInventoryTest` (in `manifest-tools`) holds the two sets of rows to this vocabulary and to each other.
 *
 * A [Verdict] is recorded only: no site reads it yet.
 */
@InternalWowApi
object ContractShapes {
    /** What the contract does with a [Shape]: describes it, asks its schema of the module, or refuses it. */
    @InternalWowApi
    enum class Verdict {
        /** Described from what the mappers write. */
        SUPPORTED,

        /** The module declares its schema (`wow { schemaOverrides }`) and answers for it. */
        DECLARED,

        /** Refused at build time, naming the class, the path and the way out. */
        REFUSED,
    }

    /** A kind of node of what Wow's JSON writes, with the [verdict] the contract gives it. */
    @InternalWowApi
    enum class Shape(val verdict: Verdict) {
        /** A bean, its properties written by getters or fields. */
        BEAN(Verdict.SUPPORTED),

        /** A written name other than the declared one: `@JsonProperty`, a naming strategy, a JVM name. */
        RENAME(Verdict.SUPPORTED),

        /** The set of properties written: `@JsonIgnore`, `@JsonIgnoreProperties`, `@JsonIncludeProperties`, ... */
        IGNORAL(Verdict.SUPPORTED),

        /** Whether a value is written at all: `@JsonInclude`, whose `CUSTOM` filter leaves the property optional. */
        INCLUSION(Verdict.SUPPORTED),

        /** A property written only, or read only (`access`). */
        ACCESS(Verdict.SUPPORTED),

        /** A scalar Wow describes (`WireTypes.SCALARS` in `manifest-tools`). */
        SCALAR(Verdict.SUPPORTED),

        /** An enumeration's values: constant names, `@JsonProperty`, a scalar `@JsonValue`, `@EnumNaming`. */
        ENUM(Verdict.SUPPORTED),

        /** An array, a collection, a map whose keys can be described. */
        CONTAINER(Verdict.SUPPORTED),

        /** A reference (`Optional`, `AtomicReference`), written as its referent or as null. */
        REFERENCE(Verdict.SUPPORTED),

        /** A polymorphic value with a type id: its subtypes listed, or sealed. */
        UNION(Verdict.SUPPORTED),

        /** A bean member written in its owner's place (`@JsonUnwrapped`). */
        UNWRAPPED(Verdict.SUPPORTED),

        /** An object open to names of its own: an any-getter, `@JsonAppend`. */
        OPEN_OBJECT(Verdict.SUPPORTED),

        /** Jackson 3's tree (`JsonNode`). */
        TREE(Verdict.SUPPORTED),

        /** A value written by a member or a serializer of its own: `@JsonValue`, a value class, a converter. */
        VALUE(Verdict.DECLARED),

        /** A value written as its id: `@JsonIdentityInfo`, `@JsonIdentityReference`. */
        OBJECT_IDENTITY(Verdict.REFUSED),

        /** A property written in some views only (`@JsonView`). */
        VIEW(Verdict.REFUSED),

        /** Properties a filter chooses (`@JsonFilter`). */
        FILTER(Verdict.REFUSED),

        /** A pair of references, one side never written (`@JsonManagedReference`, `@JsonBackReference`). */
        MANAGED_REFERENCE(Verdict.REFUSED),

        /** A bean written in another shape (`@JsonFormat(shape = ARRAY)` on a bean or a property). */
        SHAPE_FORMAT(Verdict.REFUSED),

        /** Anything no row classes: refused until it is classed. */
        UNKNOWN(Verdict.REFUSED),
    }
}
