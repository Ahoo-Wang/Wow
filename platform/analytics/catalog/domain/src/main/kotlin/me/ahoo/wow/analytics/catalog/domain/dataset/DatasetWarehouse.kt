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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * Where a dataset's versions are created: the warehouse's DDL, which only a publication, a rollback, a pin to a
 * version whose view is gone and the end of a retirement run. The service binds the ClickHouse one.
 *
 * A [DatasetWarehouseException] is the warehouse's refusal of a view. A failure of any other type says nothing of the
 * view: the command that met it fails with it, and the dataset stays as it was, except that a version that protects
 * less than its sources ask today is served no more. That there is no warehouse ([NoDatasetWarehouseException]) is one
 * of those: a publication, a rollback or a pin is rejected for it, and a recompilation that asks the warehouse, or what
 * a retirement has left to drop, waits for one.
 */
interface DatasetWarehouse {
    /**
     * Runs [artifact]'s DDL, creating (or replacing) its view, and gives the view's columns, in order; a
     * [DatasetWarehouseException] says why it did not, or why no query, or no query node, could read the view it made.
     * Throws [me.ahoo.wow.spi.StorageUnavailableException] when the warehouse cannot give a verdict now (unreachable,
     * overloaded, timed out, or out of memory).
     */
    suspend fun create(artifact: DatasetArtifact): List<SourceColumn>

    /**
     * What the warehouse says of [select] now, without running it: the columns it gives, or why it refuses it (a column
     * it reads is gone, say). Throws [me.ahoo.wow.spi.StorageUnavailableException] when the warehouse cannot give a
     * verdict now.
     */
    suspend fun describe(select: String): Described

    /**
     * Why no query node could read a publication of [artifact], whose columns are known; empty when one can. A node
     * withholds what it cannot read, and answers every query of it with an error, so no version is published or pinned
     * with one, and a stored one is served no more. It asks the warehouse nothing.
     */
    fun unreadable(artifact: DatasetArtifact): List<String>

    /**
     * Drops the [views] of [database] that are there; throws [me.ahoo.wow.spi.StorageUnavailableException] when the
     * warehouse cannot be reached or gives no verdict now.
     */
    suspend fun drop(database: String, views: List<String>)

    companion object {
        /** No warehouse: nothing is published, described or dropped ([NoDatasetWarehouseException]). */
        @JvmField
        val NONE: DatasetWarehouse = object : DatasetWarehouse {
            override suspend fun create(artifact: DatasetArtifact): List<SourceColumn> =
                throw NoDatasetWarehouseException("The catalog has no warehouse to create ${artifact.view} in.")

            // No refusal: a recompilation would take one for a broken view, and stop serving a version that is sound.
            override suspend fun describe(select: String): Described =
                throw NoDatasetWarehouseException("The catalog has no warehouse to describe a query in.")

            // No verdict, not a refusal: that a node decodes a publication takes no warehouse to say, and a reason here
            // would stop every dataset published before the catalog was started without one.
            override fun unreadable(artifact: DatasetArtifact): List<String> = emptyList()

            // Not done: the views may be in the warehouse the catalog had before, and will have again.
            override suspend fun drop(database: String, views: List<String>): Unit =
                throw NoDatasetWarehouseException("The catalog has no warehouse to drop views in $database.")
        }
    }
}

/** What a [DatasetWarehouse] says of a query it was asked to describe: its [Columns], or that it is [Refused]. */
sealed interface Described {
    /** The [columns] the query gives, in order. */
    data class Columns(val columns: List<SourceColumn>) : Described

    /** The warehouse does not run the query, for the [reason] it gave. */
    data class Refused(val reason: String) : Described
}

/** Why the warehouse did not run a dataset's DDL, as the warehouse said. */
class DatasetWarehouseException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * The catalog has no warehouse ([DatasetWarehouse.NONE]), so nothing was created, described or dropped. It is no
 * [DatasetWarehouseException], since no warehouse refused a view: no view is taken for gone, and no pin moves, for it.
 */
class NoDatasetWarehouseException(message: String) : RuntimeException(message)

/**
 * How the catalog publishes datasets: the warehouse [database] their views are created in (`wow_datasets`), how
 * long a retired dataset's views are kept ([retention], 7 days, -2), and the approval switches
 * (③b; off by default): whether every publication takes an approver ([approvePublications]; one that
 * reads sensitive values other than into a column that masks them, joins a source without its access policy, or
 * lowers a protection, always does) and whether a dataset reads only the sources an
 * approver approved ([approveSources]).
 */
data class DatasetPolicy(
    val database: String = DatasetCompiler.DEFAULT_DATABASE,
    val retention: Duration = 7.days,
    val approvePublications: Boolean = false,
    val approveSources: Boolean = false,
) {
    init {
        require(database.isNotBlank()) { "The datasets' database is named." }
        require(retention.isPositive()) { "A retired dataset's views are kept a while." }
    }
}
