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

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.DatasetName

/** Why the publication of [version] is not served as it is; 0 for a change that is of no version. */
internal data class Refusal(val version: Int, val reason: String)

/**
 * The [update] in force of a dataset, which every listener follows, why it is [withheld] (null when served), whether
 * it was [dropped] from the registry (listener refused unavailable), and what [unavailable] reason is installed when
 * not dropped.
 */
internal data class Standing(
    val update: PublicationUpdate,
    val withheld: Refusal?,
    val dropped: Boolean = false,
    val unavailable: String? = null,
) {
    val publication: Publication? get() = (update as? PublicationUpdate.Published)?.publication

    /**
     * What an LKG snapshot saves for this standing dataset: its publication when readable, or a minimal unavailable
     * placeholder when unreadable so cold-start outage under `catalog-first` never falls back to a local file dataset.
     */
    val snapshotPublication: Publication?
        get() = when (update) {
            is PublicationUpdate.Published -> update.publication
            is PublicationUpdate.Unreadable -> unreadableSnapshotPublication(update)
            is PublicationUpdate.Retired -> null
        }
}

/**
 * A change of a dataset that a listener has yet to follow. Only one the datasets accepted takes its place: a publication
 * refused since is [newer], what is listed of the dataset meanwhile and once the change is followed.
 */
internal sealed interface Owed {
    val newer: Refusal?

    /** This change, still owed after the publication that [refusal] is of. */
    fun refusedSince(refusal: Refusal): Owed

    /**
     * The [update] to show, or once it is [dropped] to serve nothing in place of, as a listener takes no unavailable
     * dataset; [withheld] says why it is not served as published, null when it is.
     */
    data class Update(
        val update: PublicationUpdate,
        val withheld: Refusal?,
        val dropped: Boolean,
        override val newer: Refusal?,
    ) : Owed {
        override fun refusedSince(refusal: Refusal): Owed = copy(newer = refusal)
    }

    /** The dataset is to leave, or to be the dataset files' again, which is [fileShown] where the datasets have it. */
    data class Leave(val fileShown: Boolean, override val newer: Refusal?) : Owed {
        override fun refusedSince(refusal: Refusal): Owed = copy(newer = refusal)
    }
}

/**
 * Where each dataset a [PublicationApplier] follows is: its update is [standing], or a change of it is [owed], never
 * both. Its passes alone change it; [refused] and [publicationCount] are read from other threads too.
 */
@InternalWowApi
internal class PublicationStates {
    private val standingByName = LinkedHashMap<DatasetName, Standing>()
    private val owedByName = LinkedHashMap<DatasetName, Owed>()
    private val refusalByName = LinkedHashMap<DatasetName, Refusal>()

    val standing: Map<DatasetName, Standing> get() = standingByName
    val owed: Map<DatasetName, Owed> get() = owedByName

    /** The names that are [standing] or [owed]. */
    val names: Set<DatasetName> get() = standingByName.keys + owedByName.keys

    /**
     * The publications in force to save in an LKG snapshot: readable publications (served or withheld) plus unavailable
     * placeholders for standing unreadable publications, and none of a dataset that is to leave.
     */
    val publications: List<Publication> get() = standingByName.values.mapNotNull { it.snapshotPublication }

    /** Moves whenever [publications] do. */
    var revision: Long = 0L
        private set

    @Volatile
    var publicationCount: Int = 0
        private set

    /** Why each dataset is listed whose newest publication is not served, or whose removal is not followed. */
    @Volatile
    var refused: Map<DatasetName, String> = emptyMap()
        private set

    /** Every listener follows [standing] of [name]. */
    fun stand(name: DatasetName, standing: Standing) {
        owedByName.remove(name)
        replace(name, standing)
    }

    /** A listener has yet to follow [change] of [name], in place of what stood or was owed before it. */
    fun owe(name: DatasetName, change: Owed) {
        owedByName[name] = change
        replace(name, null)
    }

    /** Every listener follows that [name] is the catalog's no more. */
    fun forget(name: DatasetName) {
        owedByName.remove(name)
        replace(name, null)
    }

    private fun replace(name: DatasetName, standing: Standing?) {
        val before = if (standing == null) standingByName.remove(name) else standingByName.put(name, standing)
        if (before?.snapshotPublication != standing?.snapshotPublication) revision++
        if (before?.publication != standing?.publication) {
            publicationCount = standingByName.values.count { it.publication != null }
        }
    }

    /** Lists [name] for [refusal], or no more when it is null; whether that is another refusal than it was listed for. */
    fun list(name: DatasetName, refusal: Refusal?): Boolean {
        val before = if (refusal == null) refusalByName.remove(name) else refusalByName.put(name, refusal)
        if (before == refusal) return false
        publishRefused()
        return refusal != null
    }

    /** Lists none but [names]. */
    fun retainListed(names: Set<DatasetName>) {
        if (refusalByName.keys.retainAll(names)) publishRefused()
    }

    private fun publishRefused() {
        refused = refusalByName.mapValues { (_, refusal) -> refusal.reason }
    }
}

private fun unreadableSnapshotPublication(update: PublicationUpdate.Unreadable): Publication = Publication(
    name = "${update.name.context}.${update.name.name}",
    context = update.name.context,
    dataset = update.name.name,
    schema = PublicationSchema(
        mapOf(
            "tenant_id" to PublicationField(),
            "owner_id" to PublicationField(),
            "space_id" to PublicationField(),
        ),
    ),
    scope = PublicationScope(tenant = "tenant_id", owner = "owner_id", space = "space_id"),
    unavailable = update.unavailable,
)
