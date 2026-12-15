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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.schema.QueryMask

/**
 * Where a dataset's protection comes from ([QueryDataset.lineage]).
 *
 * A dataset file states it as `"lineage"`, by its wire name: `source` (the default) or `none`.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 * Wow's own serves a lineage it does not know as [SOURCE], never as one that masks less.
 */
@ExperimentalWowApi
enum class QueryDatasetLineage {
    /**
     * From its source. Its backend says what its table holds ([QueryDatasetSources]), and the dataset masks each
     * column its source protects at least as strictly as the source does, whether it declares the column `sensitive`
     * or not. A dataset declares a column stricter than its source, never looser. When its backend cannot tell
     * what its table holds, the dataset is served [unavailable][QueryDataset.unavailable].
     */
    SOURCE,

    /**
     * None: its author asserts that its table holds no value a state marks sensitive, as an operator's own view or a
     * table of no Wow service may. It masks only what it declares `sensitive`.
     */
    NONE,

    /**
     * Its declaration's: whoever built it already derived its protection from its source, as the analytics catalog
     * does from `wow_catalog`, where loosening a protection takes an approver. A dataset file cannot state it, and
     * choosing it programmatically requires opting in to [WowSpi].
     */
    @WowSpi
    DECLARED,
}

/**
 * What a dataset backend knows of the tables its datasets read: implemented by its
 * [QueryBindings][me.ahoo.wow.query.backend.QueryBindings], the engine asks it for the source of each dataset whose
 * [lineage][QueryDataset.lineage] is [QueryDatasetLineage.SOURCE] or [QueryDatasetLineage.NONE], when the dataset is
 * served and each time one joins. Bindings that do not implement it know no source: each such dataset of
 * [QueryDatasetLineage.SOURCE] is served unavailable.
 */
@WowSpi
fun interface QueryDatasetSources {
    /** The source of the table [dataset] reads; null when this backend cannot tell what the table holds. */
    fun sourceOf(dataset: QueryDataset): QueryDatasetSource?

    companion object {
        /** Knows no table's source. */
        @JvmField
        val NONE: QueryDatasetSources = QueryDatasetSources { null }
    }
}

/**
 * The source of a dataset's table: what it is ([description], for a message), and each of its [columns] that holds a
 * value a state marks sensitive. A column it does not name holds none. When the backend knows more of the table, as of
 * a table its Sink writes, it says whose rows it holds ([aggregate], each row's id in [id], and whether that aggregate
 * declares access attributes, [declaresAccess]) and where each row's tenant is ([tenant]), which the engine holds the
 * dataset's scope to.
 */
@ExperimentalWowApi
class QueryDatasetSource @InternalWowApi constructor(
    /** What the table holds, such as `the state of shop.order, in shop__order__state_flat`. */
    val description: String,
    /** The protected columns, by name. */
    val columns: Map<String, Column> = emptyMap(),
    /** The aggregate each of the table's rows is of; null when the table holds no one aggregate's rows, or unknown. */
    val aggregate: AggregateType? = null,
    /** The column holding each row's [aggregate] id; null exactly when [aggregate] is. */
    val id: String? = null,
    /**
     * Whether [aggregate] declares access attributes, as the Manifest says: such an aggregate has an access policy
     * wherever it is hosted, and is read only through it, which a node that does not host it cannot resolve.
     */
    val declaresAccess: Boolean = false,
    /** The column holding each row's tenant; null when the table has none, or it is unknown. */
    val tenant: String? = null,
) {
    init {
        require((aggregate == null) == (id == null)) { "A table of one aggregate's rows names their id column." }
        require(aggregate != null || !declaresAccess) { "Only a table of one aggregate's rows declares its access." }
    }

    /**
     * A column that holds a value a state marks sensitive.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     * Wow's own refuses to read a column it does not know, as it refuses an [Opaque] one.
     */
    sealed interface Column

    /**
     * A column holding the one value at [path] of its source (`state.phone`), which the source masks at [level] by
     * [mask] (a custom strategy is resolved by the engine's strategies, as for a snapshot read).
     */
    class Masked @InternalWowApi constructor(
        val path: String,
        val level: SensitivityLevel,
        val mask: QueryMask = QueryMask.FULL,
        /**
         * Whether the value is one its schema marks write-only (#7711), which no read answers: masked whole when it is
         * a string, and a dataset that declares one of another type is refused, saying so.
         */
        internal val writeOnly: Boolean = false,
    ) : Column {
        override fun equals(other: Any?): Boolean =
            this === other || other is Masked && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String =
            "Masked(path=$path, level=$level, mask=$mask" + (if (writeOnly) ", writeOnly=true)" else ")")

        private fun valueFields(): List<Any?> = listOf(path, level, mask, writeOnly)

        companion object {
            /** A [Masked] of the given values. */
            @JvmStatic
            @JvmOverloads
            fun of(path: String, level: SensitivityLevel, mask: QueryMask = QueryMask.FULL): Masked =
                Masked(path, level, mask)
        }
    }

    /**
     * A column holding a whole document ([paths] are the protected values in it, such as `state.phone`): a dataset
     * field masks a column whole, never one path in it, so a dataset cannot read such a column.
     */
    class Opaque @InternalWowApi constructor(val paths: List<String>) : Column {
        init {
            require(paths.isNotEmpty()) { "An opaque column holds at least one protected path." }
        }

        override fun equals(other: Any?): Boolean = this === other || other is Opaque && paths == other.paths

        override fun hashCode(): Int = paths.hashCode()

        override fun toString(): String = "Opaque(paths=$paths)"

        companion object {
            /** An [Opaque] of the given paths. */
            @JvmStatic
            fun of(paths: List<String>): Opaque = Opaque(paths)
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is QueryDatasetSource && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "QueryDatasetSource(description=$description, columns=$columns, aggregate=$aggregate, id=$id, " +
            "declaresAccess=$declaresAccess, tenant=$tenant)"

    private fun valueFields(): List<Any?> = listOf(description, columns, aggregate, id, declaresAccess, tenant)

    companion object {
        /** A [QueryDatasetSource] of the given values. */
        @JvmStatic
        @JvmOverloads
        fun of(
            description: String,
            columns: Map<String, Column> = emptyMap(),
            aggregate: AggregateType? = null,
            id: String? = null,
            declaresAccess: Boolean = false,
            tenant: String? = null,
        ): QueryDatasetSource = QueryDatasetSource(description, columns, aggregate, id, declaresAccess, tenant)
    }
}
