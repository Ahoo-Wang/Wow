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

import me.ahoo.wow.api.annotation.CreateAggregate
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.annotation.Summary

/**
 * Drafts the dataset [name] of [context] from its [definition] (-2): the dataset's id is
 * [me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext.datasetIdOf] of [context] and [name], the name its
 * queries read it by. The definition is checked against the catalog as it is now: its sources are there and usable,
 * its references name their columns, its joins key on the tenant, its expressions use only the functions allowed.
 */
@CreateAggregate
@Summary("Draft a dataset over the catalog's sources")
data class DraftDataset(
    val context: String,
    val name: String,
    val definition: DatasetDefinition,
    val title: String? = null,
)

/** Replaces the dataset's [definition] and [title], checked against the catalog as a draft's is. */
@Summary("Revise a dataset's definition")
data class ReviseDataset(val definition: DatasetDefinition, val title: String? = null)

/**
 * Publishes the dataset's definition as its next version (-2): compiled against the catalog as it
 * is now into the version's own view, `ds_<context>_<name>_<digest>_v<N>` (the digest, 32 hex digits, that of the exact
 * id and of the view's query, so ids that read the same once lower-cased, made safe and cut to 64 characters have views
 * of their own, and so have two publications of one version at once), which the publication creates in the warehouse (the
 * only way the catalog changes the warehouse, audited by the event); queries then read that version. A definition that
 * compiles to what is published already changes nothing. Of two publications at once the one that is not committed leaves
 * its view there.
 */
@Summary("Publish the dataset's definition as its next version")
data object PublishDataset

/** Switches the dataset's queries back to its published [version], whose view is created again if it is gone. */
@Summary("Switch a dataset back to an earlier version")
data class RollbackDataset(val version: Int)

/**
 * Retires the dataset: its queries stop; its views stay in the warehouse for the retention (7 days by default), then
 * the catalog drops them. Publishing it again before then brings it back.
 */
@Summary("Retire a dataset")
data object RetireDataset

/**
 * Drops the views of a dataset retired for the retention. Where a publication or a rollback ended the retirement before
 * the drop is stored, it makes the views it may have taken again instead. What the warehouse gives no verdict on is
 * tried again 5 minutes later. The catalog schedules it when it retires a dataset and for those retries, and only these
 * schedules send it: internal.
 */
@InternalCommand
@Summary("Drop a retired dataset's views")
data object DropDatasetViews

/**
 * Compiles the dataset's published definition again against the catalog as it is now, because a source it reads
 * changed (-2): what compiles the same changes nothing while its view is there; what compiles otherwise (a source's
 * values now more protected, say) is published as the next version; what no longer compiles, or reads a source column
 * that has another type now, marks the dataset `NEEDS_REVISION`. When the warehouse gives no verdict now, recompilation
 * schedules a 5-minute retry (stopping serving first if exposed). A channel or an application pinned to a version whose
 * sources protect it more now, or hold in other types, or whose view is known to be gone, is moved to the version the
 * dataset serves. The catalog sends it when a source changes, once after a dataset is published so a concurrent source
 * change is not missed, on its own retry schedule, and once the warehouse refused to make a view again
 * ([DropDatasetViews]); nothing else does: internal.
 */
@InternalCommand
@Summary("Compile a published dataset again after a source changed")
data object RecompileDataset

/**
 * Approves, as an approver, the publication of the dataset's definition that was requested: it is compiled and
 * published under the requested title against the sources as they are at approval time, unless it takes an approver by
 * now for a reason the request did not give; then it is refused, and requested again by publishing (or switching back).
 * Requires the dataset's version (`If-Match`).
 */
@Summary("Approve the requested publication of a dataset")
data object ApproveDatasetPublication

/** Refuses the requested publication of a dataset, for [reason]. Requires the dataset's version (`If-Match`). */
@Summary("Refuse the requested publication of a dataset")
data class RefuseDatasetPublication(val reason: String)

/**
 * Configures how a dataset is distributed across subscribing applications and channels without recompiling its
 * warehouse view. Every version referenced by [distribution]'s channels or app overrides must be an already-compiled
 * version of the dataset; one a channel or an application is newly pinned to, other than the current one, must be as a
 * publication of its definition would be today, its values and its rows no less protected.
 */
@Summary("Configure a dataset's distribution policy")
data class ConfigureDatasetDistribution(val distribution: DatasetDistribution)

/**
 * Points distribution [channel] (such as `stable` or `canary`) to compiled dataset [version] without recompiling its
 * warehouse view, enabling zero-conflict canary rollout and instant rollback. Another version than the current one
 * must be as a publication of its definition would be today, its values and its rows no less protected. While no channel
 * is pinned, promoting one other than `stable` pins `stable` to the current version first, so that the applications on
 * `stable` go on reading what they read.
 */
@Summary("Promote a compiled dataset version to a distribution channel")
data class PromoteDatasetChannel(val channel: String, val version: Int)
