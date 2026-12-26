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

package me.ahoo.wow.analytics.catalog.api.source

import me.ahoo.wow.api.annotation.AllowCreate
import me.ahoo.wow.api.annotation.CreateAggregate
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.annotation.Summary

/**
 * Drafts the analyst's source of [database]'s [table] ((b)): the catalog reads the table's columns
 * from the warehouse (`system.columns`); the source's id is [me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext.sourceIdOf]
 * of the warehouse's connection, [database] and [table]. A table that the Wow Sink describes by a trusted `wow_catalog`
 * row is not an analyst's to draft, nor is one any `wow_catalog` row says an access policy decides the rows of.
 */
@CreateAggregate
@Summary("Draft an analyst's source from a warehouse table")
data class DraftSource(val database: String, val table: String)

/**
 * Declares an analyst's source's scope and references: the [tenantColumn] every row's tenant is in, the optional
 * [ownerColumn] and [spaceColumn], and the columns that refer to an aggregate the catalog knows ([references]). A
 * table without a tenant column, such as currencies or regions, is instead a [tenantless] shared dimension (-2):
 * once an approver marks it reviewed, any tenant's dataset joins it without a tenant key, and that join is what the
 * tenants share. A dataset whose subject it is has no tenant column either, and is served as the default tenant's.
 * A reviewed source goes back to its draft.
 */
@Summary("Revise an analyst's source")
data class ReviseSource(
    val tenantColumn: String? = null,
    val ownerColumn: String? = null,
    val spaceColumn: String? = null,
    val references: List<SourceReference> = emptyList(),
    val tenantless: Boolean = false,
)

/**
 * Records, value by value, the reviewer's decision on [fields]: sensitive at a level, or not. An analyst's source is
 * reviewed by column; a Wow source's values may only be tightened above what its `wow_catalog` row says.
 * Changing an analyst's reviewed source takes it back to its draft.
 */
@Summary("Review the sensitivity of a source's values")
data class ReviewSourceSensitivity(val fields: List<FieldSensitivity>)

/**
 * Marks an analyst's source reviewed: its tenant column is declared and each of its string columns is reviewed.
 * Requires the source's version (`If-Match`).
 */
@Summary("Mark an analyst's source reviewed")
data object MarkSourceReviewed

/**
 * Brings a source up to date with the warehouse: its table's uuid and columns, and for a table the
 * Wow Sink describes, the `wow_catalog` row the trust rules adopt. The catalog sends it when it sees the table or its
 * `wow_catalog` rows change; it creates the Wow source of a table it does not know yet, and changes nothing for a
 * table that is neither known nor trusted. Only the catalog's watcher sends it: internal.
 */
@AllowCreate
@InternalCommand
@Summary("Bring a source up to date with the warehouse")
data class SyncSource(val database: String, val table: String)

/**
 * Accepts, as a privileged reviewer, the lower protection the Wow source's `wow_catalog` row now gives the values
 * pending review ([keys], each a [FieldSensitivity.keyOf], at least one): lowered or removed since the source adopted
 * it, or gone with the row. Requires the source's version (`If-Match`).
 */
@Summary("Approve a lower sensitivity of a Wow source")
data class ApproveSensitivityChange(val keys: List<String>)

/**
 * Approves, as an approver, a reviewed or adopted source for the datasets, when the catalog's switch says a new source
 * takes an approver (`wow.analytics.catalog.require-source-approval`, ③b): until then no dataset reads it. Of a Wow
 * source that no dataset reads for a row that said a policy governs its table, it ends that once no row says so; while
 * one does, it approves the source and no dataset reads it yet. Requires the source's version (`If-Match`).
 */
@Summary("Approve a source for the datasets")
data object ApproveSource
