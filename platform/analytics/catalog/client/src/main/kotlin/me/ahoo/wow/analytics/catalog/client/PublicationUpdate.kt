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

/** The newest word of a catalog on the dataset of [name], for a [PublicationApplier] to follow. */
@InternalWowApi
sealed interface PublicationUpdate {
    val name: DatasetName

    /** The dataset is published as [publication], which may say that it is unavailable. */
    @InternalWowApi
    data class Published(val publication: Publication) : PublicationUpdate {
        override val name: DatasetName get() = publication.datasetName
    }

    /**
     * The dataset is published, and this node could not read the publication, for [reason]: its queries are answered
     * with [unavailable]. Two are equal whatever their [cause], which is for the log alone.
     */
    @InternalWowApi
    class Unreadable(
        override val name: DatasetName,
        val reason: String,
        val unavailable: String = PublicationApplier.UNREADABLE_PUBLICATION,
        val cause: Throwable? = null,
    ) : PublicationUpdate {
        private fun state(): List<Any?> = listOf(name, reason, unavailable)

        override fun equals(other: Any?): Boolean = this === other || (other is Unreadable && state() == other.state())

        override fun hashCode(): Int = state().hashCode()

        override fun toString(): String = "Unreadable(name=$name, reason=$reason, unavailable=$unavailable)"
    }

    /** The dataset is published no more. */
    @InternalWowApi
    data class Retired(override val name: DatasetName) : PublicationUpdate
}

/**
 * What a copy to start from holds of this update, which [savedUpdate] reads back; null for a dataset that is published
 * no more. One that does not read is saved by its name alone, unavailable: a node that does not know it for that cannot
 * decode it, as its scope names no tenant, and serves the dataset unavailable too.
 */
private fun unreadableMarker(name: DatasetName): Publication = Publication(
    name = "$name",
    context = name.context,
    dataset = name.name,
    unavailable = PublicationApplier.UNREADABLE_PUBLICATION,
)

internal fun PublicationUpdate.saved(): Publication? = when (this) {
    is PublicationUpdate.Published -> publication
    is PublicationUpdate.Unreadable -> unreadableMarker(name)
    is PublicationUpdate.Retired -> null
}

/** The update this publication of a copy was [saved] of. Only the synthetic marker reads back as unreadable. */
internal fun Publication.savedUpdate(): PublicationUpdate =
    if (this == unreadableMarker(datasetName)) {
        PublicationUpdate.Unreadable(datasetName, "it did not read when this copy was saved")
    } else {
        PublicationUpdate.Published(this)
    }

/** What a [PublicationApplier] made of a [PublicationUpdate]. */
@InternalWowApi
enum class PublicationOutcome {
    /** The publication's dataset is served, unavailable where the publication says so. */
    SERVED,

    /** The dataset is served unavailable, or no more, where the publication can be served no other way. */
    WITHHELD,

    /** The dataset left, or is the dataset files' again. */
    LEFT,

    /** All of it is followed already. */
    UNCHANGED,

    /** The dataset files' dataset is served in place of the publication's. */
    SKIPPED,

    /** The publication is not served, and what was served, or owed, before it stands. */
    REFUSED,

    /** A listener of the datasets has yet to follow it: it is made again at the next pass. */
    OWED,
}
