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

import me.ahoo.wow.api.annotation.Summary

/** The dataset [name] of [context] was drafted from [definition], which reads the catalog's [sources]. */
@Summary("A dataset was drafted")
data class DatasetDrafted(
    val context: String,
    val name: String,
    val definition: DatasetDefinition,
    val sources: List<String>,
    val title: String? = null,
)

/** The dataset's definition is now [definition], which reads the catalog's [sources]. */
@Summary("A dataset was revised")
data class DatasetRevised(val definition: DatasetDefinition, val sources: List<String>, val title: String? = null)

/**
 * [definition] was published as the dataset's version [DatasetArtifact.version], its view created: [artifact];
 * [recompiled] when the catalog published it after a source changed.
 */
@Summary("A dataset's version was published")
data class DatasetPublished(
    val artifact: DatasetArtifact,
    val definition: DatasetDefinition,
    val recompiled: Boolean = false,
)

/** The dataset's queries read its version [version] again, in place of [from]. */
@Summary("A dataset was switched back to an earlier version")
data class DatasetRolledBack(val version: Int, val from: Int)

/** The dataset is retired: its queries stop; [version] was the one they read. */
@Summary("A dataset was retired")
data class DatasetRetired(val version: Int)

/**
 * The retired dataset's [views] were dropped from the warehouse. For a dataset published or switched back since, they
 * are those that such a drop had taken by then and the warehouse refused to make again.
 */
@Summary("A retired dataset's views were dropped")
data class DatasetViewsDropped(val views: List<String>)

/**
 * The dataset's published definition needs revision, for [problems]: it no longer compiles against the catalog, or it
 * compiles into other columns than its published version has, or it now takes an approver, or a source column it reads
 * has another type now. While the published version's view still gives the columns it was published with, its source
 * columns have the types they had, and it protects no less than its definition would today, it goes on [serving];
 * otherwise its queries are answered `wow.query.dataset-unavailable` until the dataset is published again or its
 * sources come back. That is said of the current version alone: one a channel or an application is pinned to goes on
 * while it may be served itself.
 */
@Summary("A dataset needs revision")
data class DatasetNeedsRevision(val problems: List<String>, val serving: Boolean = false)

/** The dataset's published version [version] compiles again: its queries read it again. */
@Summary("A dataset's version compiles again")
data class DatasetRevisionCleared(val version: Int)

/** Publishing [definition] under [title] takes an approver, for [reasons]: it is published once one approves. */
@Summary("A dataset's publication was requested")
data class DatasetPublicationRequested(
    val definition: DatasetDefinition,
    val reasons: List<DatasetApproval>,
    val title: String? = null,
)

/** The requested publication was refused, for [reason]. */
@Summary("A dataset's publication was refused")
data class DatasetPublicationRefused(val reason: String)

/**
 * The dataset's distribution policy was updated to [distribution] without recompiling its warehouse view: an editor
 * configured it, or the catalog moved the pins to a version less protected than its sources ask now, or that reads a
 * source column of another type now, or whose view is gone. Decided with the end of a retirement, it also says that the
 * views of the versions [distribution] pins were created again where they had been dropped, and [distribution] may be
 * what it was.
 */
@Summary("A dataset's distribution policy was configured")
data class DatasetDistributionConfigured(val distribution: DatasetDistribution)

/** Distribution [channel] was pointed to compiled [version] (previously [previousVersion], or null if unset). */
@Summary("A dataset's distribution channel was promoted")
data class DatasetChannelPromoted(
    val channel: String,
    val version: Int,
    val previousVersion: Int? = null,
)
