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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.wire.WireNames

/** A model or a value type is spelled as Wow spells its wire values: lower-kebab, a custom one alike. */
private val QUERY_SCHEMA_IDENTIFIER_PATTERN = Regex("[a-z][a-z0-9]*(-[a-z0-9]+)*")

/** Refuses a [key] whose [value] is spelled otherwise, naming the spelling it takes. */
private fun requireQuerySchemaIdentifier(key: String, value: String) {
    require(QUERY_SCHEMA_IDENTIFIER_PATTERN.matches(value)) {
        "A $key is lower-kebab like the built-ins: [$value] is not; write [${WireNames.of(value)}]."
    }
}

/**
 * A read model a query runs against: [SNAPSHOT], a [DATASET] ([QueryDataset][me.ahoo.wow.query.dataset.QueryDataset]), or a custom model. The `events` model of an
 * aggregate's log is not a record set a backend filters freely, so it is not one of these.
 */
class QueryModel @InternalWowApi constructor(
    val value: String,
) {
    init {
        requireQuerySchemaIdentifier("query model", value)
    }

    override fun toString(): String = value

    companion object {
        /** The snapshots of an aggregate type, one record per aggregate. */
        val SNAPSHOT = QueryModel("snapshot")

        /** A declared dataset: a table-like record set named within a bounded context, such as a BI wide table. */
        val DATASET = QueryModel("dataset")

        /**
         * The event streams of an aggregate type: one record per stream, the commit of one command at
         * one version, its events under `events`.
         */
        val EVENTS = QueryModel("events")

        /** The model named [value], a built-in or a custom one, spelled lower-kebab. */
        @JvmStatic
        fun of(value: String): QueryModel = QueryModel(value)
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is QueryModel && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    private fun valueFields(): List<Any?> = listOf(value)
}

/**
 * What storage lets a field do. Wow defines the set: a backend grants a subset per field, and every query rule is
 * written against these values. A storage adapter reports, for each logical path, the ones its native structures
 * execute ([QueryValueBindings]).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
enum class QueryCapability {
    PRESENCE,
    EXACT_MATCH,
    LITERAL_MATCH,
    RANGE,
    FULL_TEXT_TERMS,
    FULL_TEXT_PHRASE,
    SORT,
    CURSOR_SORT,
    ELEMENT_SCOPE,
    AGGREGATE_TERMS,
    AGGREGATE_NUMERIC,
    AGGREGATE_TEMPORAL,
}

@ExperimentalWowApi
class QueryValueType @InternalWowApi constructor(
    val value: String,
) {
    init {
        requireQuerySchemaIdentifier("query value type", value)
    }

    override fun toString(): String = value

    companion object {
        val STRING = QueryValueType("string")
        val INTEGER = QueryValueType("integer")
        val DECIMAL = QueryValueType("decimal")
        val BOOLEAN = QueryValueType("boolean")
        val OBJECT = QueryValueType("object")

        @JvmStatic
        fun from(value: String): QueryValueType = QueryValueType(value)
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is QueryValueType && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    private fun valueFields(): List<Any?> = listOf(value)
}

/**
 * Whether a value holds one value per record, or many (an array, or a value inside one).
 *
 * A record holds one value or many, and there is no third count. No case is added within 10.x, so a `when` over it may
 * name every case.
 */
@WowSpi
enum class QueryCardinality {
    SINGLE,
    MANY,
}
