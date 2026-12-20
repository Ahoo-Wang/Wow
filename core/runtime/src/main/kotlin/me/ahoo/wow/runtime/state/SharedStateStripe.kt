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

package me.ahoo.wow.runtime.state

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.log.EventStreamRecord
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One stripe of [SharedStates] views, under its own lock: at most `capacity` of them, and its views evicted while the
 * views of every stripe hold more than [SharedStateOptions.maxBytes] of states.
 */
internal class SharedStateStripe(
    private val capacity: Int,
    private val options: SharedStateOptions,
    private val timeSource: TimeSource,
    private val monotonic: Boolean,
    private val ttlNanos: Long,
    private val heldBytes: AtomicLong,
    private val evictions: SharedStates.Evictions,
) {
    private val lock = ReentrantLock()
    private val slots = HashMap<AggregateRef, SharedStateSlot>()

    /** The pending view of each aggregate whose lane is appending (`expect`): not counted against the bounds. */
    private val expected = HashMap<AggregateRef, PendingState>()

    @Volatile
    private var expectedCount = 0

    /** The pending view of [stream]'s very append, among those expected of its aggregate. */
    private fun pendingOf(stream: EventStreamRecord): PendingState? {
        var pending = expected[stream.ref]
        while (pending != null && !pending.isOf(stream)) pending = pending.earlier
        return pending
    }

    /** Drops [ref]'s pending views up to [version]: committed. */
    private fun committedUpTo(ref: AggregateRef, version: Int) {
        var pending = expected[ref] ?: return
        if (pending.version <= version) {
            expected.remove(ref)
            expectedCount = expected.size
            return
        }
        while (true) {
            val earlier = pending.earlier ?: return
            if (earlier.version <= version) {
                pending.earlier = null
                return
            }
            pending = earlier
        }
    }

    /** Views at least one reader has not passed yet, in the order they were put: oldest first. */
    private val unpassed = SharedStateEntryQueue(isPassedQueue = false)

    /**
     * Views every reader has already passed (kept as the latest base for each aggregate's next version), in the
     * order they became passed: evicted before `unpassed` under capacity or byte pressure so active readers do not
     * lose unconsumed views to already-consumed ones.
     */
    private val passed = SharedStateEntryQueue(isPassedQueue = true)

    val size: Int get() = lock.withLock { unpassed.size + passed.size }

    fun put(ref: AggregateRef, view: SerializedState, readers: TypeReaders) {
        val nowNanos = if (monotonic) System.nanoTime() else 0L
        lock.withLock {
            putLocked(ref, view, readers, nowNanos)
        }
    }

    private fun putLocked(ref: AggregateRef, view: SerializedState, readers: TypeReaders, nowNanos: Long) {
        expire(nowNanos)
        val held = slots[ref]
        val minPassed = if (held != null) {
            if (held.contains(view.version)) {
                return
            }
            held.minPassed().also {
                if (it > view.version) {
                    return
                }
            }
        } else {
            0
        }
        val slot = held ?: SharedStateSlot(readers.count).also { slots[ref] = it }
        val entry = SharedStateEntry(ref, view, nowNanos, if (monotonic) null else timeSource.markNow())
        slot.put(entry)
        if (minPassed == view.version) {
            passed.addLast(entry)
        } else {
            unpassed.addLast(entry)
        }
        heldBytes.addAndGet(entry.bytes)
        // The view just put stays, even alone over the bytes: its readers are about to read it. A stripe evicts its
        // own views alone, under its lock, so the sum may exceed the bound by at most each stripe's last view
        // until those stripes' next puts. Already-passed views are evicted before unpassed ones.
        while (totalViews() > capacity || heldBytes.get() > options.maxBytes && totalViews() > 1) {
            evictEldest(if (totalViews() > capacity) evictions.overCapacity else evictions.overBytes, entry)
        }
    }

    fun get(ref: AggregateRef, version: Int): SerializedState? = lock.withLock {
        slots[ref]?.get(version)?.view
    }

    fun expect(ref: AggregateRef, pending: PendingState) = lock.withLock {
        // One expected again replaces it and those after it: they were decided on a state that did not commit.
        var earlier = expected[ref]
        while (earlier != null && earlier.version >= pending.version) earlier = earlier.earlier
        pending.earlier = earlier
        expected[ref] = pending
        expectedCount = expected.size
    }

    fun forget(ref: AggregateRef): PendingState? {
        if (expectedCount == 0) {
            return null
        }
        return lock.withLock {
            expected.remove(ref)?.also { expectedCount = expected.size }
        }
    }

    /**
     * Promotes the pending view of [stream] and drops its pending chain under a single hold of the lock; returns
     * false if no pending view matched [stream].
     */
    fun commitPending(stream: EventStreamRecord, readers: TypeReaders): Boolean {
        if (expectedCount == 0) {
            return false
        }
        val nowNanos = if (monotonic) System.nanoTime() else 0L
        return lock.withLock {
            val view = pendingOf(stream)?.view ?: return false
            putLocked(stream.ref, view, readers, nowNanos)
            committedUpTo(stream.ref, view.version)
            true
        }
    }

    /**
     * Puts [view] of [ref] and drops the aggregate's pending view under one hold of the lock: a reader
     * between the two would find neither, and read the store.
     */
    fun commit(ref: AggregateRef, view: SerializedState, readers: TypeReaders) {
        val nowNanos = if (monotonic) System.nanoTime() else 0L
        lock.withLock {
            putLocked(ref, view, readers, nowNanos)
            committedUpTo(ref, view.version)
        }
    }

    /**
     * The view at [stream]'s version, else the pending view of that very append, made a view when some [readers]
     * read its type: both looked up under one hold of the lock, so a [commit] in between cannot hide the view.
     */
    fun committed(stream: EventStreamRecord, readers: TypeReaders?): SerializedState? {
        val nowNanos = if (monotonic) System.nanoTime() else 0L
        return lock.withLock {
            val ref = stream.ref
            slots[ref]?.get(stream.version)?.view ?: pendingOf(stream)?.view?.also { view ->
                readers?.let { putLocked(ref, view, it, nowNanos) }
            }
        }
    }

    /**
     * Looks up [stream]'s view (promoting a pending view when needed) and marks [readerIndex] as passed at
     * [stream]'s version under one lock acquisition.
     */
    fun committedAndPass(stream: EventStreamRecord, readers: TypeReaders?, readerIndex: Int): SerializedState? {
        val nowNanos = if (monotonic) System.nanoTime() else 0L
        return lock.withLock {
            val ref = stream.ref
            val view = slots[ref]?.get(stream.version)?.view ?: pendingOf(stream)?.view?.also { pending ->
                readers?.let { putLocked(ref, pending, it, nowNanos) }
            } ?: return null
            if (readers != null && readerIndex >= 0) {
                passLocked(readerIndex, ref, stream.version)
            }
            view
        }
    }

    fun floor(ref: AggregateRef, version: Int): SerializedState? = lock.withLock {
        slots[ref]?.lower(version)?.view
    }

    fun pass(readerIndex: Int, ref: AggregateRef, version: Int) {
        lock.withLock {
            passLocked(readerIndex, ref, version)
        }
    }

    private fun passLocked(readerIndex: Int, ref: AggregateRef, version: Int) {
        val slot = slots[ref] ?: return
        slot.markPassed(readerIndex, version)
        val minPassed = slot.minPassed()
        if (minPassed == 0) {
            return
        }
        val evictedCount = slot.evictBefore(minPassed) { entry ->
            unlink(entry)
            heldBytes.addAndGet(-entry.bytes)
        }
        if (evictedCount > 0) {
            evictions.passedByAll.add(evictedCount.toLong())
        }
        slot.get(minPassed)?.let { entry ->
            if (entry.linked && !entry.inPassed) {
                unpassed.remove(entry)
                passed.addLast(entry)
            }
        }
        if (slot.isEmpty) {
            slots.remove(ref)
        }
    }

    private fun totalViews(): Int = unpassed.size + passed.size

    /** Called under the lock, from `putLocked` alone: evicts the views older than the maximum age, oldest first. */
    private fun expire(nowNanos: Long) {
        expireFrom(passed, nowNanos)
        expireFrom(unpassed, nowNanos)
    }

    private fun expireFrom(queue: SharedStateEntryQueue, nowNanos: Long) {
        var first = queue.head
        while (first != null && isExpired(first, nowNanos)) {
            evictFrom(queue, evictions.overAge)
            first = queue.head
        }
    }

    private fun isExpired(entry: SharedStateEntry, nowNanos: Long): Boolean = if (monotonic) {
        nowNanos - entry.recordedNanos > ttlNanos
    } else {
        checkNotNull(entry.recorded).elapsedNow() > options.ttl
    }

    /** Called under the lock: evicts an already-passed view first, never evicting [keep]. */
    private fun evictEldest(cause: LongAdder, keep: SharedStateEntry) {
        val source = if (passed.size > 0 && passed.head !== keep) passed else unpassed
        evictFrom(source, cause)
    }

    /** Called under the lock. */
    private fun evictFrom(queue: SharedStateEntryQueue, cause: LongAdder) {
        cause.increment()
        val entry = queue.pollFirst()
        heldBytes.addAndGet(-entry.bytes)
        val slot = slots[entry.ref] ?: return
        slot.remove(entry.version)
        if (slot.isEmpty) {
            slots.remove(entry.ref)
        }
    }

    private fun unlink(entry: SharedStateEntry) {
        if (!entry.linked) {
            return
        }
        if (entry.inPassed) {
            passed.remove(entry)
        } else {
            unpassed.remove(entry)
        }
    }
}

/** Fixed reader roster for one aggregate type, mapping each reader name to a dense primitive index. */
internal class TypeReaders(names: Set<String>) {
    val count: Int = names.size
    private val indexByName: Map<String, Int> = buildMap(names.size) {
        names.forEachIndexed { index, name -> put(name, index) }
    }

    fun indexOf(reader: String): Int = indexByName[reader] ?: -1
}

/** The [view] after `stream`, expected before `stream` is appended. */
internal class PendingState(private val stream: EventStreamRecord, val view: SerializedState) {
    val version: Int get() = stream.version

    /** The pending view of the aggregate's stream before this one, appended in the same batch. */
    var earlier: PendingState? = null

    /** Whether [committed] is this very append: the same command, request and commit time at the same version. */
    fun isOf(committed: EventStreamRecord): Boolean =
        committed.version == stream.version &&
            committed.commandId == stream.commandId &&
            committed.requestId == stream.requestId &&
            committed.commitTime == stream.commitTime
}

internal class SharedStateEntry(
    val ref: AggregateRef,
    val view: SerializedState,
    val recordedNanos: Long,
    val recorded: TimeMark?,
) {
    val version: Int get() = view.version

    /** What the view's state takes in memory: two bytes a character. */
    val bytes: Long = view.state.length * 2L

    var prev: SharedStateEntry? = null
    var next: SharedStateEntry? = null
    var inPassed: Boolean = false
    var linked: Boolean = false
}

/** Intrusive FIFO queue of [SharedStateEntry] nodes with O(1) append, unlink, and eldest poll without map or key allocations. */
internal class SharedStateEntryQueue(private val isPassedQueue: Boolean) {
    var head: SharedStateEntry? = null
        private set
    private var tail: SharedStateEntry? = null
    var size: Int = 0
        private set

    fun addLast(entry: SharedStateEntry) {
        val prevTail = tail
        entry.prev = prevTail
        entry.next = null
        entry.inPassed = isPassedQueue
        entry.linked = true
        if (prevTail == null) {
            head = entry
        } else {
            prevTail.next = entry
        }
        tail = entry
        size++
    }

    fun remove(entry: SharedStateEntry) {
        val prev = entry.prev
        val next = entry.next
        if (prev == null) {
            head = next
        } else {
            prev.next = next
        }
        if (next == null) {
            tail = prev
        } else {
            next.prev = prev
        }
        entry.prev = null
        entry.next = null
        entry.linked = false
        size--
    }

    fun pollFirst(): SharedStateEntry {
        val first = checkNotNull(head)
        remove(first)
        return first
    }
}

/**
 * The views of one aggregate by version, and the version each reader passed while it had some.
 * Holds a single view inline without allocating a [TreeMap]; promotes to a [TreeMap] only when multiple versions
 * of the same aggregate coexist in the cache.
 */
internal class SharedStateSlot(readerCount: Int) {
    private var single: SharedStateEntry? = null
    private var many: TreeMap<Int, SharedStateEntry>? = null
    private val passed = IntArray(readerCount)

    val isEmpty: Boolean get() = single == null && many?.isEmpty() != false

    fun contains(version: Int): Boolean =
        single?.version == version || many?.containsKey(version) == true

    fun get(version: Int): SharedStateEntry? {
        single?.let { return if (it.version == version) it else null }
        return many?.get(version)
    }

    fun put(entry: SharedStateEntry) {
        val map = many
        if (map != null) {
            map[entry.version] = entry
            return
        }
        val current = single
        if (current == null || current.version == entry.version) {
            single = entry
            return
        }
        val promoted = TreeMap<Int, SharedStateEntry>()
        promoted[current.version] = current
        promoted[entry.version] = entry
        single = null
        many = promoted
    }

    fun remove(version: Int) {
        val current = single
        if (current != null) {
            if (current.version == version) {
                single = null
            }
            return
        }
        many?.remove(version)
    }

    fun lower(version: Int): SharedStateEntry? {
        single?.let { return if (it.version < version) it else null }
        return many?.lowerEntry(version)?.value
    }

    fun markPassed(readerIndex: Int, version: Int) {
        if (version > passed[readerIndex]) {
            passed[readerIndex] = version
        }
    }

    fun minPassed(): Int {
        if (passed.isEmpty()) {
            return 0
        }
        var min = passed[0]
        if (min == 0) {
            return 0
        }
        for (i in 1 until passed.size) {
            val value = passed[i]
            if (value == 0) {
                return 0
            }
            if (value < min) {
                min = value
            }
        }
        return min
    }

    inline fun evictBefore(minPassed: Int, onEvict: (SharedStateEntry) -> Unit): Int {
        val current = single
        if (current != null) {
            if (current.version < minPassed) {
                single = null
                onEvict(current)
                return 1
            }
            return 0
        }
        val map = many ?: return 0
        val evicted = map.headMap(minPassed, false)
        if (evicted.isEmpty()) {
            return 0
        }
        val count = evicted.size
        for (entry in evicted.values) {
            onEvict(entry)
        }
        evicted.clear()
        return count
    }
}
