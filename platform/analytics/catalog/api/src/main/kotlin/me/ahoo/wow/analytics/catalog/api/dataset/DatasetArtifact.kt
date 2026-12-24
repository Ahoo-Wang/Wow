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

package me.ahoo.wow.analytics.catalog.api.dataset

import me.ahoo.wow.analytics.catalog.api.source.SourceColumn

/**
 * One compiled version of a dataset (-2): the ClickHouse [view] of [database] that serves it, the
 * [ddl] that creates it (audited with the publication), and what a query node needs to serve it
 * without asking the catalog: its [scope], its [fields] with their protection and lineage, its [identity] and
 * [eventTime] columns. [sources] are the catalog's sources it reads; [approvals] say why publishing it takes an
 * approver, empty when it does not. [columns] are the view's columns as the warehouse created them, their warehouse
 * types: what a query node declares each field as; empty until the publication creates the view. [select] is the
 * query the view is, which the catalog asks the warehouse to describe before it publishes a recompilation.
 * [sourceColumns] are the columns it reads of its sources, each named `<source id>/<column>`, with the type it had when
 * the version was compiled: once one has another type, the version is served no more. A version without them, which was
 * published before they were recorded (null), is served to no one until the dataset is published again.
 */
data class DatasetArtifact(
    val context: String,
    val name: String,
    val version: Int,
    val database: String,
    val view: String,
    val ddl: String,
    val scope: DatasetScope,
    val fields: List<DatasetField>,
    val sources: List<String>,
    val title: String? = null,
    val identity: String? = null,
    val eventTime: String? = null,
    val approvals: List<String> = emptyList(),
    val columns: List<SourceColumn> = emptyList(),
    val select: String = "",
    val accessSources: List<PublishedDatasetAccessSource> = emptyList(),
    val description: String? = null,
    val metrics: List<DatasetMetric> = emptyList(),
    val sourceColumns: List<SourceColumn>? = null,
)

/**
 * The columns of a dataset's view that hold its rows' scope: [tenant], [owner] and [space], from its subject; none
 * for a [tenantless] dataset, whose subject is a shared dimension: it is served as the default tenant's.
 */
data class DatasetScope(
    val tenant: String? = null,
    val owner: String? = null,
    val space: String? = null,
    val tenantless: Boolean = false,
)

/**
 * A column of a dataset's view: its [name] and [title], the [sensitivity] its lineage gives it (null when it is not
 * sensitive), the values it reads ([inputs], each `<source id>/<column>[.<path>]`), whether it is [computed], and the
 * aggregate its value is the id of ([reference]), as the source it is read from says: a row's action
 * on that aggregate goes to the service that owns it. A column of the dataset's [scope][DatasetArtifact.scope] is one
 * only when its source marks it sensitive.
 */
data class DatasetField(
    val name: String,
    val title: String? = null,
    val sensitivity: DatasetSensitivity? = null,
    val inputs: List<String> = emptyList(),
    val computed: Boolean = false,
    val reference: DatasetReference? = null,
    val description: String? = null,
    val group: String? = null,
    val semantic: DatasetColumnSemantic? = null,
    val enumValues: List<DatasetEnumValue> = emptyList(),
    val exactNumber: Boolean? = null,
)

/** The aggregate a dataset's value is the id of: [aggregate] of the bounded context [context], with optional [tenantField]. */
data class DatasetReference(
    val context: String,
    val aggregate: String,
    val tenantField: String? = null,
)
