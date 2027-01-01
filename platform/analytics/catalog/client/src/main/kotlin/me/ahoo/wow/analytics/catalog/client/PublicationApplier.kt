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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.redacted

/**
 * Keeps a node's datasets in step with a catalog's publications, for whoever reads them: a node that polls the feed
 * ([DatasetCatalogSubscriber]), or the catalog itself. The listeners of the datasets, such as the node's gateways, may
 * refuse a change before it is made or fail to commit it once it is:
 *
 * - **Publication refused.** What was served before stays, unless the publication is unavailable, or one this node cannot
 *   decode or read. Such a dataset is served unavailable, or not at all where a listener takes no unavailable one:
 *   never as an earlier version.
 * - **Dataset retired or gone.** It leaves, whatever a listener says, or is the dataset files' again where they declare
 *   it. Where a listener refuses that one, nothing is served until it takes it.
 * - **Change not followed.** A change a listener did not follow is owed: made again at every pass, whether the pass lists
 *   its dataset or not, until every listener follows it or the datasets accept another in its place. A publication they
 *   refuse takes its place no more than one never published.
 *
 * A cancellation and a fatal error are no refusal: they end the pass, and the change they met is neither made nor owed.
 * It is not thread-safe: one pass at a time. [refused] and [appliedCount] may be read from any thread.
 */
@InternalWowApi
class PublicationApplier internal constructor(private val datasets: QueryDatasets, private val files: FileDatasets) {
    /** An applier that leaves every dataset [datasets] has now, a dataset file's, in place of a publication's. */
    constructor(datasets: QueryDatasets) : this(datasets, FileDatasets(datasets.all, DatasetPrecedence.FILE_FIRST))

    private val states = PublicationStates()

    /**
     * Why the newest publication of each dataset listed is not served as published; for one without such a reason, the
     * class of the failure of the listener that has yet to follow it, or its removal.
     */
    val refused: Map<DatasetName, String> get() = states.refused

    /** How many publications are in force, served or withheld, each followed by every listener. */
    val appliedCount: Int get() = states.publicationCount

    /** The publications in force, which a copy to start from holds: none of a dataset that is to leave. */
    internal val publications: List<Publication> get() = states.publications

    /** Moves whenever [publications] do. */
    internal val revision: Long get() = states.revision

    /** Whether a publication is owed, whose newest one a full answer has; a removal or a drop asks for none. */
    internal val awaitsPublication: Boolean get() = states.owed.values.any { it is Owed.Update && !it.dropped }

    /** Whether [publication] is in force, served or withheld. */
    internal fun holds(publication: Publication): Boolean =
        states.standing[publication.datasetName]?.publication == publication

    /**
     * Follows [updates], the newest word on each dataset they name, and makes again every change still owed of the
     * others; how many of them changed what the node serves. When they are [complete], every dataset there is, one they
     * leave out leaves. [made] is told what came of each, of those made again and of those that leave too.
     */
    fun pass(
        updates: Collection<PublicationUpdate>,
        complete: Boolean,
        made: (PublicationUpdate, PublicationOutcome) -> Unit = { _, _ -> },
    ): Int {
        var changes = 0
        val listed = HashSet<DatasetName>()
        // The datasets whose newest word took the place of what was owed of them, or is owed itself.
        val superseded = HashSet<DatasetName>()
        fun follow(update: PublicationUpdate) {
            val outcome = apply(update)
            if (outcome != PublicationOutcome.REFUSED) superseded += update.name
            if (outcome in CHANGES) changes++
            made(update, outcome)
        }
        val (retired, published) = updates.partition { it is PublicationUpdate.Retired }
        published.forEach { update ->
            listed += update.name
            follow(update)
        }
        // Published too, a dataset is not withdrawn.
        retired.forEach { update -> if (listed.add(update.name)) follow(update) }
        if (complete) (states.names - listed).forEach { name -> follow(PublicationUpdate.Retired(name)) }
        states.owed.filterKeys { it !in superseded }.forEach { (name, owed) ->
            val (update, outcome) = makeAgain(name, owed)
            if (outcome in CHANGES) changes++
            made(update, outcome)
        }
        if (complete) {
            files.retainSkipped(listed)
            states.retainListed(listed + states.names + datasets.failedCommits.keys)
        }
        return changes
    }

    private fun apply(update: PublicationUpdate): PublicationOutcome {
        val name = update.name
        if (update is PublicationUpdate.Retired) return retire(name)
        if (files.skips(name)) {
            if (files.skip(name)) {
                logger.warn {
                    "Dataset [$name] is declared in dataset files, which take precedence; skipping its publication."
                }
            }
            return PublicationOutcome.SKIPPED
        }
        files.conflict(name)?.let { conflict ->
            list(name, Refusal(update.version, conflict))
            return PublicationOutcome.REFUSED
        }
        val standing = states.standing[name]
        if (standing?.update == update && stands(name, standing)) {
            // Refused still for what it is withheld for, whatever was refused under its name since.
            list(name, standing.withheld)
            return PublicationOutcome.UNCHANGED
        }
        return show(update, newer = null)
    }

    /** Whether the datasets have [standing] of [name] as this applier left it: others may change them too. */
    private fun stands(name: DatasetName, standing: Standing): Boolean {
        if (name in datasets.failedCommits) return false
        val current = datasets[name]
        return when {
            standing.dropped -> current == null
            standing.unavailable != null -> current?.unavailable == standing.unavailable
            else -> current != null && current.unavailable == null
        }
    }

    private fun retire(name: DatasetName): PublicationOutcome {
        files.unskip(name)
        if (name in states.names) {
            return leave(name, fileShown = (states.owed[name] as? Owed.Leave)?.fileShown == true, newer = null)
        }
        if (name !in datasets.failedCommits) list(name, null)
        return PublicationOutcome.UNCHANGED
    }

    /** Makes [owed] of [name] again, and what it is of; what was refused since is listed still. */
    private fun makeAgain(name: DatasetName, owed: Owed): Pair<PublicationUpdate, PublicationOutcome> = when (owed) {
        is Owed.Leave -> PublicationUpdate.Retired(name) to leave(name, owed.fileShown, owed.newer)
        is Owed.Update -> {
            val withheld = owed.withheld
            val outcome = if (owed.dropped && withheld != null) {
                drop(owed.update, withheld, cause = null, newer = owed.newer)
            } else {
                show(owed.update, owed.newer)
            }
            owed.update to outcome
        }
    }

    /** Has the datasets show [update]: its dataset, or an unavailable one where this node cannot decode or read it. */
    private fun show(update: PublicationUpdate, newer: Refusal?): PublicationOutcome = when (update) {
        is PublicationUpdate.Retired -> leave(update.name, fileShown = false, newer = newer)
        is PublicationUpdate.Published -> showPublished(update, newer)
        is PublicationUpdate.Unreadable -> {
            val why = Refusal(update.version, "its publication does not read: ${update.reason}")
            val name = update.name
            if (name !in datasets.failedCommits && datasets[name]?.unavailable == update.unavailable) {
                // Shown as it is to be already, for another publication.
                states.stand(name, Standing(update, why, dropped = false, unavailable = update.unavailable))
                list(name, newer ?: why, update.cause)
                PublicationOutcome.UNCHANGED
            } else {
                put(update, unavailable(name, PublicationStorage(), update.unavailable), why, update.cause, newer)
            }
        }
    }

    private fun showPublished(update: PublicationUpdate.Published, newer: Refusal?): PublicationOutcome {
        val publication = update.publication
        return when (val decoded = PublicationCodec.decode(publication)) {
            is DecodedPublication.Servable -> put(update, decoded.dataset, why = null, cause = null, newer = newer)
            is DecodedPublication.Withheld -> {
                Fatals.fatalIn(decoded.cause)?.let { throw it }
                val reason = publication.unavailable?.takeIf(String::isNotBlank)
                    ?: if (decoded.protection) UNREADABLE_PROTECTION else UNREADABLE_PUBLICATION
                val dataset = unavailable(update.name, publication.storage, reason)
                put(update, dataset, Refusal(update.version, decoded.reason), decoded.cause, newer)
            }
        }
    }

    /** The dataset served under [name], or one of [storage] alone where none is, answering every query with [reason]. */
    private fun unavailable(name: DatasetName, storage: PublicationStorage, reason: String): QueryDataset =
        datasets[name]?.withUnavailable(reason) ?: PublicationCodec.unavailable(name, storage, reason)

    /** Puts [dataset], what [update] is served as, or withheld as for [why]. */
    private fun put(
        update: PublicationUpdate,
        dataset: QueryDataset,
        why: Refusal?,
        cause: Throwable?,
        newer: Refusal?,
    ): PublicationOutcome {
        val name = update.name
        val refusal = refusalOf { datasets.put(dataset) }
        if (refusal != null) {
            return if (dataset.unavailable == null) {
                keep(update, refusal, newer)
            } else {
                // What was served before may protect less than the publication asks for.
                drop(update, why ?: Refusal(update.version, reasonOf(refusal)), cause ?: refusal, newer)
            }
        }
        val failure = datasets.failedCommits[name]
        if (failure != null) {
            states.owe(name, Owed.Update(update, why, dropped = false, newer = newer))
            list(name, newer ?: why ?: Refusal(update.version, failure), cause)
            return PublicationOutcome.OWED
        }
        states.stand(name, Standing(update, why, dropped = false, unavailable = dataset.unavailable))
        list(name, newer ?: why, cause)
        return if (why == null) PublicationOutcome.SERVED else PublicationOutcome.WITHHELD
    }

    /** Leaves what is served, or owed, under the name of [update], whose dataset a listener refused. */
    private fun keep(update: PublicationUpdate, refusal: Throwable, newer: Refusal?): PublicationOutcome {
        val name = update.name
        val why = Refusal(update.version, reasonOf(refusal))
        val owed = states.owed[name]
        if (owed is Owed.Update && owed.update == update) {
            // What is owed itself: the datasets have it, and a listener has yet to follow.
            states.owe(name, owed.copy(newer = newer))
            list(name, newer ?: why, refusal)
            return PublicationOutcome.OWED
        }
        if (owed != null) states.owe(name, owed.refusedSince(why))
        list(name, why, refusal)
        return PublicationOutcome.REFUSED
    }

    /** Serves nothing in place of [update], withheld for [why], as a listener refuses its dataset unavailable too. */
    private fun drop(update: PublicationUpdate, why: Refusal, cause: Throwable?, newer: Refusal?): PublicationOutcome {
        val name = update.name
        val removed = datasets.remove(name)
        list(name, newer ?: why, cause)
        if (name in datasets.failedCommits) {
            states.owe(name, Owed.Update(update, why, dropped = true, newer = newer))
            return PublicationOutcome.OWED
        }
        states.stand(name, Standing(update, why, dropped = true, unavailable = null))
        if (!removed) return PublicationOutcome.REFUSED
        logger.warn { "Dataset [$name] cannot be served unavailable: it is not served." }
        return PublicationOutcome.WITHHELD
    }

    /**
     * Takes the catalog's dataset of [name] away, for the dataset files' one where they declare it; [fileShown] says
     * that the datasets have that one already. Where a listener refuses it, nothing is served in its place.
     */
    private fun leave(name: DatasetName, fileShown: Boolean, newer: Refusal?): PublicationOutcome {
        val file = files[name]
        val refusal = file?.let { refusalOf { datasets.put(it) } }
        val restored = file != null && refusal == null
        val shown = restored || (file != null && fileShown)
        val removed = !shown && datasets.remove(name)
        val failure = datasets.failedCommits[name]
        if (refusal == null && failure == null) {
            states.forget(name)
            list(name, newer)
            return if (restored || removed) PublicationOutcome.LEFT else PublicationOutcome.UNCHANGED
        }
        states.owe(name, Owed.Leave(fileShown = shown, newer = newer))
        list(name, newer ?: Refusal(0, refusal?.let(::reasonOf) ?: failure.orEmpty()), refusal)
        return PublicationOutcome.OWED
    }

    private fun list(name: DatasetName, refusal: Refusal?, cause: Throwable? = null) {
        if (!states.list(name, refusal) || refusal == null) return
        val change = if (refusal.version > 0) "its version ${refusal.version}" else "its last change"
        logger.warn(cause?.redacted()) { "Dataset [$name] of the catalog: $change is refused: ${refusal.reason}" }
    }

    /**
     * What a listener refuses [change] of the datasets with, whatever it throws, or null when none does: one dataset
     * does not stop the others. A cancellation and a fatal error are no refusal, and pass.
     */
    @Suppress("TooGenericExceptionCaught") // A listener may refuse with anything.
    private inline fun refusalOf(change: () -> Unit): Throwable? = try {
        change()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (refusal: Throwable) {
        Fatals.fatalIn(refusal)?.let { throw it }
        refusal
    }

    private fun reasonOf(refusal: Throwable): String =
        refusal.message?.takeIf(String::isNotBlank) ?: refusal.javaClass.name

    private val PublicationUpdate.version: Int
        get() = (this as? PublicationUpdate.Published)?.publication?.catalogVersion ?: 0

    @InternalWowApi
    companion object {
        /** Why a dataset whose publication this node cannot read the protection of is unavailable. */
        const val UNREADABLE_PROTECTION: String = "this node cannot read its protection"

        /** Why a dataset whose publication this node cannot read is unavailable (#10158). */
        const val UNREADABLE_PUBLICATION: String = "this node cannot read its publication"

        /** The outcomes that change what the node serves. */
        private val CHANGES =
            setOf(PublicationOutcome.SERVED, PublicationOutcome.WITHHELD, PublicationOutcome.LEFT)
        private val logger = KotlinLogging.logger {}
    }
}
