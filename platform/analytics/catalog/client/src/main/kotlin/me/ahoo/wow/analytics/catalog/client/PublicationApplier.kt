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

/** Why the publication of [version] is not served as it is; 0 for a change that is of no version. */
internal data class Refusal(val version: Int, val reason: String)

/**
 * What the datasets are to have under a name, for [update], the newest word on it they took: [shown], or nothing when
 * that is null, and [why] it is not served as published, null when it is. [since] is why a publication after [update]
 * was refused: it is listed, and changes nothing else.
 */
internal data class Wanted(
    val update: PublicationUpdate,
    val shown: QueryDataset?,
    val why: Refusal?,
    val since: Refusal? = null,
)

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
 * It keeps what each dataset is to be, and compares that with the datasets themselves at every pass: whatever else
 * changed one it follows, the pass puts it right.
 *
 * A cancellation and a fatal error a listener meets before a change is made are no refusal: they end the pass, and the
 * change is neither made nor owed. A cancellation once it is made is a failure to commit it, like any other.
 * It is not thread-safe: one pass at a time. [refused] and [appliedCount] may be read from any thread.
 */
@InternalWowApi
class PublicationApplier internal constructor(private val datasets: QueryDatasets, private val files: FileDatasets) {
    /** An applier that leaves every dataset [datasets] has now, a dataset file's, in place of a publication's. */
    constructor(datasets: QueryDatasets) : this(datasets, FileDatasets(datasets, DatasetPrecedence.FILE_FIRST))

    /** What is the catalog's, and what it retired that the datasets have yet to follow. */
    private val wanted = LinkedHashMap<DatasetName, Wanted>()
    private val refusals = LinkedHashMap<DatasetName, Refusal>()

    /**
     * Why the newest publication of each dataset listed is not served as published; for one without such a reason, the
     * class of the failure of the listener that has yet to follow it, or its removal.
     */
    @Volatile
    var refused: Map<DatasetName, String> = emptyMap()
        private set

    /** How many publications are in force, served or withheld, each followed by every listener. */
    @Volatile
    var appliedCount: Int = 0
        private set

    /**
     * The publications in force, which a copy to start from holds ([saved]): none of a dataset that is to leave, and
     * one a listener has yet to follow only where the dataset files declare its name too, as a restart would serve
     * theirs in its place.
     */
    internal val publications: List<Publication>
        get() = wanted.filter { (name, next) -> followed(name, next) || files[name] != null }
            .values.mapNotNull { it.update.saved() }

    /** Whether a publication is owed, whose newest one a full answer has; a removal or a drop asks for none. */
    internal val awaitsPublication: Boolean
        get() = wanted.any { (name, next) ->
            next.update !is PublicationUpdate.Retired && next.shown != null && !followed(name, next)
        }

    /**
     * Follows [updates], the newest word on each dataset they name, and makes again whatever the datasets do not have
     * as it is to be of the others; how many of them changed what the node serves. When they are [complete], every
     * dataset there is, one they leave out leaves. [made] is told what came of each, of those made again and of those
     * that leave too.
     */
    fun pass(
        updates: Collection<PublicationUpdate>,
        complete: Boolean,
        made: (PublicationUpdate, PublicationOutcome) -> Unit = { _, _ -> },
    ): Int {
        var changes = 0
        val listed = HashSet<DatasetName>()
        // The datasets whose newest word is what they are to be, and was made in this pass.
        val taken = HashSet<DatasetName>()
        fun tell(update: PublicationUpdate, outcome: PublicationOutcome) {
            if (outcome in CHANGES) changes++
            made(update, outcome)
        }
        fun follow(update: PublicationUpdate) {
            val outcome = apply(update)
            if (outcome != PublicationOutcome.REFUSED) taken += update.name
            tell(update, outcome)
        }
        try {
            val (retired, published) = updates.partition { it is PublicationUpdate.Retired }
            published.forEach { update ->
                listed += update.name
                follow(update)
            }
            // Published too, a dataset is not withdrawn.
            retired.forEach { update -> if (listed.add(update.name)) follow(update) }
            if (complete) (wanted.keys - listed).forEach { name -> follow(PublicationUpdate.Retired(name)) }
            wanted.filterKeys { it !in taken }.toList().forEach { (name, next) ->
                if (needsSweep(name, next)) tell(next.update, make(name, next))
            }
            if (complete) {
                files.retainSkipped(listed)
                refusals.keys.retainAll(listed + wanted.keys + datasets.failedCommits.keys)
            }
        } finally {
            publishCounts()
        }
        return changes
    }

    private fun needsSweep(name: DatasetName, next: Wanted): Boolean =
        !followed(name, next) || next.update is PublicationUpdate.Retired ||
            (name in refusals && next.why == null && next.since == null)

    private fun publishCounts() {
        appliedCount = wanted.count { (name, next) ->
            next.update is PublicationUpdate.Published && followed(name, next)
        }
        refused = refusals.mapValues { (_, refusal) -> refusal.reason }
    }

    private fun apply(update: PublicationUpdate): PublicationOutcome = when (update) {
        is PublicationUpdate.Retired -> retire(update)
        is PublicationUpdate.Published -> standing(update) ?: show(update)
        is PublicationUpdate.Unreadable -> standing(update) ?: show(update)
    }

    /**
     * What comes of [update] where nothing is to be worked out of it, as the dataset files declare its name or it was
     * taken before; null where it is new.
     */
    private fun standing(update: PublicationUpdate): PublicationOutcome? {
        val name = update.name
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
        // What it is to be stays as it was worked out, and refused for that alone, whatever was refused since.
        return wanted[name]?.takeIf { it.update == update }?.let { make(name, it.copy(since = null)) }
    }

    private fun retire(update: PublicationUpdate.Retired): PublicationOutcome {
        val name = update.name
        files.unskip(name)
        if (name in wanted) return make(name, Wanted(update, shown = files[name], why = null))
        if (datasets.stateOf(name).second == null) list(name, null)
        return PublicationOutcome.UNCHANGED
    }

    private fun show(update: PublicationUpdate.Unreadable): PublicationOutcome {
        val name = update.name
        val dataset = unavailable(name, PublicationStorage(), update.unavailable)
        val why = Refusal(update.version, "its publication does not read: ${update.reason}")
        return make(name, Wanted(update, dataset, why), update.cause)
    }

    private fun show(update: PublicationUpdate.Published): PublicationOutcome {
        val publication = update.publication
        return when (val decoded = PublicationCodec.decode(publication)) {
            is DecodedPublication.Servable -> make(update.name, Wanted(update, decoded.dataset, why = null))
            is DecodedPublication.Withheld -> {
                Fatals.fatalIn(decoded.cause)?.let { throw it }
                val reason = publication.unavailable?.takeIf(String::isNotBlank)
                    ?: if (decoded.protection) UNREADABLE_PROTECTION else UNREADABLE_PUBLICATION
                val dataset = unavailable(update.name, publication.storage, reason)
                make(update.name, Wanted(update, dataset, Refusal(update.version, decoded.reason)), decoded.cause)
            }
        }
    }

    /** The dataset put under [name], or one of [storage] alone where none is, answering every query with [reason]. */
    private fun unavailable(name: DatasetName, storage: PublicationStorage, reason: String): QueryDataset =
        datasets.declaredOf(name)?.let { declared ->
            var derived: QueryDataset? = null
            refusalOf { derived = declared.withStorage(declared.storage.deepCopy()).withUnavailable(reason) }
            derived
        } ?: PublicationCodec.unavailable(name, storage, reason)

    /**
     * Whether the datasets have [name] as it is to be, and every listener followed. They are asked atomically under
     * the registry monitor, as others may change them concurrently, and for the dataset as it was put.
     */
    private fun followed(name: DatasetName, next: Wanted): Boolean {
        val (declared, failed) = datasets.stateOf(name)
        return declared == next.shown && failed == null
    }

    /**
     * Has the datasets be what [next] says of [name], the one place that changes them. [cause] is that of why it is
     * withheld, for the log alone.
     */
    private fun make(name: DatasetName, next: Wanted, cause: Throwable? = null): PublicationOutcome {
        if (followed(name, next)) return settle(name, next, changed = false, cause = cause)
        val shown = next.shown ?: return settle(name, next, changed = datasets.remove(name), cause = cause)
        val isolated = shown.withStorage(shown.storage.deepCopy())
        val refusal = refusalOf { datasets.put(isolated) } ?: return settle(name, next, changed = true, cause = cause)
        val leaving = next.update is PublicationUpdate.Retired
        return when {
            !leaving && shown.unavailable != null -> {
                // What was served before may protect less than the publication asks for: nothing is, in its place.
                logger.warn { "Dataset [$name] cannot be served unavailable: it is not served." }
                val why = next.why ?: Refusal(next.update.version, reasonOf(refusal))
                make(name, next.copy(shown = null, why = why), cause ?: refusal)
            }
            // Shown already: a listener has yet to follow.
            datasets.stateOf(name).first == shown -> settle(name, next, changed = false, refusal = refusal)
            leaving -> {
                datasets.remove(name)
                settle(name, next, changed = false, refusal = refusal)
            }
            // Accepted before, and changed by another since: it is still what is to be served.
            wanted[name]?.update == next.update -> settle(name, next, changed = false, refusal = refusal)
            else -> refuse(name, next, refusal)
        }
    }

    /**
     * Keeps [next] as what [name] is to be, or forgets the name once its dataset left and every listener followed. It
     * is owed while a listener does not follow: it refused it with [refusal], or failed to commit it.
     */
    private fun settle(
        name: DatasetName,
        next: Wanted,
        changed: Boolean,
        refusal: Throwable? = null,
        cause: Throwable? = refusal,
    ): PublicationOutcome {
        val (declared, failed) = datasets.stateOf(name)
        val failure = refusal?.let(::reasonOf) ?: failed
        val matched = declared == next.shown
        val leaving = next.update is PublicationUpdate.Retired
        if (leaving && failure == null && matched) wanted.remove(name) else wanted[name] = next
        list(name, next.since ?: next.why ?: failure?.let { Refusal(next.update.version, it) }, cause)
        return when {
            failure != null || !matched -> PublicationOutcome.OWED
            !changed -> PublicationOutcome.UNCHANGED
            leaving -> PublicationOutcome.LEFT
            next.why == null -> PublicationOutcome.SERVED
            else -> PublicationOutcome.WITHHELD
        }
    }

    /** Leaves what [name] is to be as it was before [next], whose dataset a listener refused with [refusal]. */
    private fun refuse(name: DatasetName, next: Wanted, refusal: Throwable): PublicationOutcome {
        val since = Refusal(next.update.version, reasonOf(refusal))
        wanted[name]?.let { before -> wanted[name] = before.copy(since = since) }
        list(name, since, refusal)
        return PublicationOutcome.REFUSED
    }

    /** Lists [name] for [refusal], or no more when it is null; one it was not listed for before is logged. */
    private fun list(name: DatasetName, refusal: Refusal?, cause: Throwable? = null) {
        val before = if (refusal == null) refusals.remove(name) else refusals.put(name, refusal)
        if (refusal == null || refusal == before) return
        val change = if (refusal.version > 0) "its version ${refusal.version}" else "its last change"
        logger.warn(cause?.redacted()) { "Dataset [$name] of the catalog: $change is refused: ${refusal.reason}" }
    }

    /**
     * What a listener refuses [change] of the datasets with, whatever it throws, or null when none does: one dataset
     * does not stop the others. A cancellation and a fatal error are no refusal, and pass: the fatal error first, where
     * a cancellation holds one.
     */
    @Suppress("TooGenericExceptionCaught") // A listener may refuse with anything.
    private inline fun refusalOf(change: () -> Unit): Throwable? = try {
        change()
        null
    } catch (cancelled: CancellationException) {
        Fatals.fatalIn(cancelled)?.let { throw it }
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
