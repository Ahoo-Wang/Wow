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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spi.Fatals

/** A publication as the feed gave it, kept to be applied again. */
internal sealed interface PendingPublication {
    data class Readable(val publication: Publication) : PendingPublication

    data class Unread(val publication: UnreadPublication) : PendingPublication
}

/**
 * A dataset to serve nothing under, as a listener takes no unavailable one: [why] it is withheld, and the [publication]
 * withheld, null when that did not read.
 */
internal data class PendingDrop(val why: Exception, val publication: Publication?)

/**
 * The changes a listener of the node's datasets kept [DatasetCatalogSubscriber] from, each made again at every sync, with
 * a full feed or without, until every listener follows it or the catalog says otherwise of its dataset. A dataset awaits
 * one change at most, the last: what was to be done before is not done after it.
 */
internal class CatalogPendingRetries {
    private val awaitedPublications = LinkedHashMap<DatasetName, PendingPublication>()
    private val awaitedDrops = LinkedHashMap<DatasetName, PendingDrop>()

    /**
     * The publications a listener failed to commit, to be put or withheld again. They keep the full feed due, which
     * has the newest publication of each.
     */
    val publications: Map<DatasetName, PendingPublication> get() = awaitedPublications

    /** The datasets to withhold that a listener let be neither unavailable nor gone: what was served may be still. */
    val drops: Map<DatasetName, PendingDrop> get() = awaitedDrops

    /** The names to stop serving, or to give back to their file. */
    val withdrawing: MutableSet<DatasetName> = LinkedHashSet()

    /** The names that await any change. */
    val names: Set<DatasetName> get() = publications.keys + drops.keys + withdrawing

    fun publish(name: DatasetName, publication: PendingPublication) {
        settle(name)
        awaitedPublications[name] = publication
    }

    fun drop(name: DatasetName, drop: PendingDrop) {
        settle(name)
        awaitedDrops[name] = drop
    }

    /** Withdraws [name] from now on; whether it was not already. */
    fun withdraw(name: DatasetName): Boolean {
        awaitedPublications.remove(name)
        awaitedDrops.remove(name)
        return withdrawing.add(name)
    }

    /** [name] awaits no change. */
    fun settle(name: DatasetName) {
        awaitedPublications.remove(name)
        awaitedDrops.remove(name)
        withdrawing.remove(name)
    }

    /** Whether the dataset of [name] is to leave, so that no copy of what is served holds it. */
    fun leaves(name: DatasetName): Boolean = name in withdrawing || name in drops

    /**
     * Makes the [publications] and the [drops] again, but for those of [except]; how many changed what the node serves.
     * A publication that turns into a drop by it awaits that until the next sync.
     */
    fun retry(
        except: Set<DatasetName>,
        publishAgain: (PendingPublication) -> Boolean,
        dropAgain: (DatasetName, PendingDrop) -> Boolean,
    ): Int {
        // Both as they are now: each retry changes them.
        val awaitedNow = publications.filterKeys { it !in except }
        val dropsNow = drops.filterKeys { it !in except }
        return awaitedNow.values.count(publishAgain) + dropsNow.count { (name, drop) -> dropAgain(name, drop) }
    }
}

/** The dataset served under [name], or one of [storage] alone where none is, answering every query with [reason]. */
internal fun QueryDatasets.unavailable(name: DatasetName, storage: PublicationStorage, reason: String): QueryDataset =
    get(name)?.withUnavailable(reason) ?: PublicationCodec.unavailable(name, storage, reason)

/**
 * What [change] of the node's datasets answers, or what [refused] makes of a listener's refusal of it, whatever it
 * throws: one dataset does not stop the others. A cancellation and a fatal error are no refusal, and pass.
 */
@Suppress("TooGenericExceptionCaught") // A listener may refuse with any exception.
internal inline fun <T> changing(change: () -> T, refused: (Exception) -> T): T = try {
    change()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Fatals.fatalIn(failure)?.let { throw it }
    refused(failure)
}
