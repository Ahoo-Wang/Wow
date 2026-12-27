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

package me.ahoo.wow.runtime.access

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.snapshot.LruMap
import me.ahoo.wow.runtime.subscription.RunEntry
import me.ahoo.wow.runtime.subscription.RunHandled
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.observation.Observer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * How a context stamps the histories ([AccessStamping], [AccessWalking]): at most [stampBatch] streams in one stamp, so
 * one long history is written in statements of a bounded size, each by the version key; the last stamped attributes of
 * at most [capacity] aggregates, which spare the follower a read of the previous stream; and the walks, [walkBatch]
 * aggregates a page at most, at most [walkRate] a second and at most [walkShare] of the time, run every [interval]
 * under a lease of [leaseTtl], each node a member of its model for [memberTtl] after its last heartbeat, heartbeated
 * every third of it from when it is ready to join until it stops. The host configures them (`wow.access.*`).
 */
@InternalWowApi
@Poko
class AccessStampOptions @InternalWowApi constructor(
    val stampBatch: Int = DEFAULT_STAMP_BATCH,
    val capacity: Int = DEFAULT_CAPACITY,
    val walkBatch: Int = DEFAULT_WALK_BATCH,
    val walkRate: Int = DEFAULT_WALK_RATE,
    val walkShare: Double = DEFAULT_WALK_SHARE,
    val interval: Duration = DEFAULT_INTERVAL,
    val leaseTtl: Duration = DEFAULT_TTL,
    val memberTtl: Duration = DEFAULT_TTL,
) {
    init {
        require(stampBatch >= 1) { "A stamp writes at least one stream." }
        require(capacity >= 1) { "The stamping remembers at least one aggregate." }
        require(walkBatch >= 1) { "A walk stamps at least one aggregate a page." }
        require(walkRate >= 1) { "A walk stamps at least one aggregate a second." }
        require(walkShare > 0.0 && walkShare <= 1.0) { "A walk takes a share of the time above 0 and at most 1." }
        require(interval.isPositive()) { "The walks run at a positive interval." }
        require(leaseTtl > interval) { "The walk lease outlives the interval between runs." }
        require(memberTtl > interval) { "A schema membership outlives the interval between runs." }
    }

    @InternalWowApi
    companion object {
        const val DEFAULT_STAMP_BATCH: Int = 1_000
        const val DEFAULT_CAPACITY: Int = 100_000
        const val DEFAULT_WALK_BATCH: Int = 100
        const val DEFAULT_WALK_RATE: Int = 500
        const val DEFAULT_WALK_SHARE: Double = 0.25
        val DEFAULT_INTERVAL: Duration = 5.seconds
        val DEFAULT_TTL: Duration = 30.seconds
    }
}

/**
 * The built-in subscription [NAME] of one bounded context: keeps the access attributes of each aggregate's history its
 * current ones, fenced by the claim epoch cached in [epochs] and confirmed against [AccessWalking.readWalk] at most
 * once per delivered batch when an entry's epoch does not match this node's own claim.
 *
 * An entry the model of before committed, or one without attributes, is caught up on: its history is stamped with the
 * attributes of its current state, through the entry at the least and as far as each Sink that writes another store of
 * the history has checkpointed; a later stream is caught up on at its own entry. Where this node computes only a part of
 * that state ([PartialStateAccessException]), or while such a Sink has not checkpointed past the entry
 * ([TargetCatchUpPendingException]), it fails: it is tried again, then parked, and never taken for done.
 */
@InternalWowApi
class AccessStamping(
    context: String,
    models: Collection<AggregateModel<*>>,
    private val kernel: Kernel,
    /** Where each type's history is stamped: its log; none, for a type whose log keeps no stamps. */
    private val stampsOf: (AggregateType) -> AccessStamps?,
    private val options: AccessStampOptions = AccessStampOptions(),
    /** The context's walks; none when the context runs without access walks. */
    val walking: AccessWalking? = null,
    private val observer: Observer = Observer.NONE,
    private val time: TimeSource = TimeSource.Monotonic,
    /** Shared claim epoch cache per aggregate type; defaults to [walking]'s cache when present. */
    private val epochs: ClaimEpochs<AggregateType> = walking?.epochs ?: ClaimEpochs(),
) {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }
    private val last = LruMap<AggregateRef, Stamped>(options.capacity)

    init {
        require(this.models.keys.all { it.context == context }) { "Every stamped aggregate type is of $context." }
    }

    /** The subscription to register: of every aggregate type of the context, from the beginning of the log. */
    val subscription: Subscription = Subscription.builtIn(
        NAME,
        SubscriptionFilter(context, this.models.keys.mapTo(LinkedHashSet()) { it.name }),
        FunctionKind.SYSTEM,
        handler = ::stampOne,
        afterRetry = { walking?.stampRetried(it) },
        maxRun = options.stampBatch,
        runHandler = ::stampRun,
    )

    private suspend fun stampOne(entry: SubscribedEntry) {
        stamp(entry, batchWalk = null)
    }

    @Suppress("TooGenericExceptionCaught") // RunHandler reports entry failures back to LaneRuns.
    private suspend fun stampRun(entries: List<RunEntry>): RunHandled {
        val batchWalk = HashMap<AggregateType, AccessWalk?>()
        for ((index, item) in entries.withIndex()) {
            try {
                withContext(item.context) { stamp(item.entry, batchWalk) }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                return RunHandled(done = index, failure = cancelled)
            } catch (failure: Exception) {
                return RunHandled(done = index, failure = failure)
            }
        }
        return RunHandled(done = entries.size, failure = null)
    }

    private suspend fun stamp(entry: SubscribedEntry, batchWalk: MutableMap<AggregateType, AccessWalk?>?) {
        val stream = entry.stream
        val ref = stream.ref
        val type = ref.type
        val model = models[type] ?: return
        val stamps = stampsOf(type) ?: return
        val walking = this.walking
        if (walking == null) {
            stampWithoutWalking(entry, stamps)
            return
        }
        val access = stream.access
        val entryEpoch = stream.accessEpoch
        val ownEpoch = epochs.get(type)
        if (access != null && ownEpoch > 0 && entryEpoch == ownEpoch) {
            stampOwn(ref, stream.version, access, ownEpoch, stamps)
            return
        }
        val walk = readWalkOnce(walking, type, batchWalk)
        val ownSchema = walking.schemaOf(type)
        when {
            walk == null -> stampUnclaimed(entry, model, stamps, walking)
            walk.schema == ownSchema -> stampUnderOwnWalk(entry, model, stamps, walking, walk)
            else -> stampUnderForeignWalk(entry, stamps, walking, walk)
        }
    }

    private suspend fun stampWithoutWalking(entry: SubscribedEntry, stamps: AccessStamps) {
        val stream = entry.stream
        val access = stream.access ?: return
        val ref = stream.ref
        val version = stream.version
        val entryEpoch = stream.accessEpoch
        if (version > 1) {
            val before = last[ref]?.takeIf { it.version == version - 1 && it.epoch == entryEpoch }?.access
                ?: kernel.streamAt(ref, version - 1)?.access
            if (before != access) {
                writeChange(stamps, ref, access, stream.accessVersion ?: version, entryEpoch, version)
            }
        }
        last[ref] = Stamped(version, access, entryEpoch)
    }

    private suspend fun stampOwn(
        ref: AggregateRef,
        version: Int,
        access: Map<String, Any?>,
        epoch: Int,
        stamps: AccessStamps,
    ) {
        if (version > 1) {
            val before = last[ref]?.takeIf { it.version == version - 1 && it.epoch == epoch }?.access
                ?: kernel.streamAt(ref, version - 1)?.access
            if (before != access) {
                writeChange(stamps, ref, access, version, epoch, version)
            }
        }
        val current = epochs.get(ref.type)
        if (current == 0 || current == epoch) {
            last[ref] = Stamped(version, access, epoch)
        } else {
            last.remove(ref)
        }
    }

    private suspend fun stampUnclaimed(
        entry: SubscribedEntry,
        model: AggregateModel<*>,
        stamps: AccessStamps,
        walking: AccessWalking,
    ) {
        val stream = entry.stream
        val ref = stream.ref
        val access = stream.access
        last.remove(ref)
        if (access == null) {
            if (!walking.covers(ref.type, entry.position)) {
                catchUp(entry, model, walking, epoch = 0)
            }
            return
        }
        if (stream.version > 1) {
            val before = kernel.streamAt(ref, stream.version - 1)?.access
            if (before != access) {
                writeChange(
                    stamps,
                    ref,
                    access,
                    stream.accessVersion ?: stream.version,
                    stream.accessEpoch,
                    stream.version,
                )
            }
        }
    }

    private suspend fun stampUnderOwnWalk(
        entry: SubscribedEntry,
        model: AggregateModel<*>,
        stamps: AccessStamps,
        walking: AccessWalking,
        walk: AccessWalk,
    ) {
        val stream = entry.stream
        val ref = stream.ref
        val access = stream.access
        // A retried entry of another epoch is followed as it was committed, and the history stamped once its aggregate's
        // entries are handled ([subscription]'s afterRetry); but where a Sink writes another store of the history, it
        // is what that store waits for, so it is caught up on as when it was parked.
        val followed = stream.accessEpoch == walk.epoch || (entry.retried && !walking.waitsForTargets(ref.type))
        if (access != null && followed) {
            stampOwn(ref, stream.version, access, stream.accessEpoch, stamps)
            return
        }
        if (coveredBy(walk, entry.position)) {
            last.remove(ref)
            return
        }
        // Through the version the last stamp reached: a stream past it, which a Sink had not passed, is stamped here.
        val caughtUp = last[ref]?.let { it.version >= stream.version && it.epoch == walk.epoch } == true
        if (!caughtUp) {
            val stamped = catchUp(entry, model, walking, walk.epoch)
            val current = epochs.get(ref.type)
            if (stamped != null && (current == 0 || current == walk.epoch)) {
                last[ref] = stamped
            } else {
                last.remove(ref)
            }
        }
    }

    /** Stamps the history of [entry]'s aggregate with the attributes of its current state; null when nothing is stamped. */
    private suspend fun catchUp(
        entry: SubscribedEntry,
        model: AggregateModel<*>,
        walking: AccessWalking,
        epoch: Int,
    ): Stamped? = if (entry.retried) {
        walking.stampCurrentRetried(model, entry.ref, epoch, entry.position)
    } else {
        walking.stampCurrent(model, entry.ref, Cause.CATCH_UP, epoch, entry.position)
    }

    private suspend fun stampUnderForeignWalk(
        entry: SubscribedEntry,
        stamps: AccessStamps,
        walking: AccessWalking,
        walk: AccessWalk,
    ) {
        val stream = entry.stream
        val ref = stream.ref
        if (walk.crossings == 0) {
            walking.markCrossed(ref.type, walk)
        }
        last.remove(ref)
        val access = stream.access ?: return
        if (stream.version > 1) {
            val before = kernel.streamAt(ref, stream.version - 1)?.access
            if (before != access) {
                writeChange(
                    stamps,
                    ref,
                    access,
                    stream.accessVersion ?: stream.version,
                    stream.accessEpoch,
                    stream.version,
                )
            }
        }
    }

    private suspend fun writeChange(
        stamps: AccessStamps,
        ref: AggregateRef,
        access: Map<String, Any?>,
        asOf: Int,
        epoch: Int,
        until: Int,
    ) {
        val started = time.markNow()
        val written = stamps.stampIn(AccessStamp(ref, access, asOf, epoch, 1, until), options.stampBatch)
        val millis = started.elapsedNow().inWholeMilliseconds
        observer.observed(ObservedEvent.AccessStamped(ref.type, Cause.CHANGE, written, millis))
        logger.debug { "Stamped the access attributes of $ref@$until over $written streams before it." }
    }

    private suspend fun readWalkOnce(
        walking: AccessWalking,
        type: AggregateType,
        batchWalk: MutableMap<AggregateType, AccessWalk?>?,
    ): AccessWalk? {
        if (batchWalk == null) return walking.readWalk(type)
        if (type in batchWalk) return batchWalk[type]
        return walking.readWalk(type).also { batchWalk[type] = it }
    }

    private fun coveredBy(walk: AccessWalk, position: LogPosition?): Boolean =
        position != null && position.sequence <= (walk.heads[position.partition] ?: 0L)

    override fun toString(): String = "AccessStamping($NAME)"

    @InternalWowApi
    companion object {
        /** The name of the subscription, `wow.access`. */
        const val NAME: String = "wow.access"

        private val logger = KotlinLogging.logger {}
    }
}
