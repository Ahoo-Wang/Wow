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

package me.ahoo.wow.spi.log

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi

/**
 * Assigns an aggregate to a partition. The hash is part of the storage format: it is fixed across JVMs, processes and
 * versions (64-bit FNV-1a over `context.aggregate/tenant/id`, finished with MurmurHash3's 64-bit mixer `fmix64`, never
 * `String.hashCode`), so every node and every release agrees, and changing it means repartitioning the log.
 *
 * **Slots**. An aggregate hashes first to one of [SLOTS] fixed slots, `slot = floorMod(mix(hash(key)), 4096)`,
 * which never changes; its partition is `slot mod P`. P must be a power of two that divides [SLOTS] (1, 2, 4, …,
 * 4096, [isValidPartitions]): a log, a command topic or a host configured with another count fails at start. Since P
 * divides 4096, `floorMod(mix(hash), 4096) mod P = floorMod(mix(hash), P)`. Slots leave room for a later release to
 * double P: by the next bit of its slot, an aggregate of partition p then stays in p or moves to p + P, never to
 * another. That is all they settle. The count of a log that holds entries is fixed: an online split is not designed yet
 * (#8888). After one, p would go on taking the appends of the slots that stay, and an aggregate that moved would have
 * streams in both partitions, which a unique key that leads with the partition (MongoDB's) does not cover.
 *
 * **Distribution.** FNV-1a's low bits depend only on the low bits of each byte, so finishing it with [mix]
 * (MurmurHash3's `fmix64`) spreads every bit of every byte across all 64 bits before the low 12 bits are taken for the
 * slot. Even small partition counts (`P = 2, 8, 32`) see every bit of every character, so keys that differ only in a
 * character's high bits (`a` and `A` differ in bit 5) spread over the partitions alongside sequential, UUID and
 * snowflake ids; [PartitionerTest] checks it.
 */
@WowSpi
object Partitioner {
    /** The fixed number of slots aggregates hash to; a valid partition count divides it. */
    const val SLOTS: Int = 4096

    private const val OFFSET_BASIS = -0x340d631b7bdddcdbL
    private const val PRIME = 0x100000001b3L
    private const val MIX_1 = -0xae502812aa7333L // 0xff51afd7ed558ccd
    private const val MIX_2 = -0x3b314601e57a13adL // 0xc4ceb9fe1a85ec53
    private const val MIX_SHIFT = 33

    /** The partition of [ref] among [partitions]: its [slotOf] modulo [partitions], a valid count ([requirePartitions]). */
    fun partitionOf(ref: AggregateRef, partitions: Int): Int = slotOf(ref) % requirePartitions(partitions)

    /** The slot of [ref], in `0 until` [SLOTS]: fixed whatever the partition count. */
    fun slotOf(ref: AggregateRef): Int = slotOf(ref.type.context, ref.type.name, ref.tenantId, ref.id)

    /**
     * The slot of the aggregate identified by ([context], [aggregate], [tenantId], [aggregateId]), in `0 until`
     * [SLOTS]: fixed whatever the partition count, hashed in place from `context.aggregate/tenant/id` without
     * allocating an [AggregateRef] or intermediate strings. Bit-identical to [slotOf] on the corresponding
     * [AggregateRef].
     */
    fun slotOf(context: String, aggregate: String, tenantId: String, aggregateId: String): Int =
        slotOf(context, aggregate, tenantId, '/', aggregateId)

    /**
     * The slot of the request [requestId] within [tenantId] in aggregate type [type], in `0 until` [SLOTS]: fixed
     * whatever the partition count, hashed from `context.aggregate/tenant?request` and finished with [mix]. A creation
     * that names no id aims at this slot ([me.ahoo.wow.spi.id.AggregateIdGenerator.nextIn]) where its type's generator
     * can aim across [SLOTS], so the aggregate's partition is its request's at every partition count, and every attempt
     * of the request meets the others there. They meet under one count: had the slot moved to another partition in
     * between, an attempt there would not meet what the old one holds, on a log whose request key is within a partition
     * ([EventLog.findByRequestId]).
     */
    fun slotOfRequest(type: AggregateType, tenantId: String, requestId: String): Int =
        slotOfRequest(type.context, type.name, tenantId, requestId)

    /**
     * The slot of the request [requestId] within [tenantId] in ([context], [aggregate]), in `0 until` [SLOTS]: fixed
     * whatever the partition count, hashed in place from `context.aggregate/tenant?request` without allocating an
     * [AggregateType] or intermediate strings. Bit-identical to [slotOfRequest] on the corresponding [AggregateType].
     */
    fun slotOfRequest(context: String, aggregate: String, tenantId: String, requestId: String): Int =
        slotOf(context, aggregate, tenantId, '?', requestId)

    private fun slotOf(
        context: String,
        aggregate: String,
        tenantId: String,
        separator: Char,
        tail: String,
    ): Int {
        var hash = hash(OFFSET_BASIS, context)
        hash = hash(hash, '.'.code)
        hash = hash(hash, aggregate)
        hash = hash(hash, '/'.code)
        hash = hash(hash, tenantId)
        hash = hash(hash, separator.code)
        return Math.floorMod(mix(hash(hash, tail)), SLOTS)
    }

    /**
     * The partition of the request [requestId] within [tenantId] in aggregate type [type], among [partitions]: its
     * [slotOfRequest] modulo [partitions], a valid count ([requirePartitions]). Nothing stores it, but it is fixed
     * across nodes and versions as the aggregates' partition is: during a rolling upgrade the nodes of two versions
     * must give one request one partition. Request ids are finished with [mix] as aggregate keys are, so they spread
     * uniformly over the partitions at every count.
     */
    fun partitionOfRequest(type: AggregateType, tenantId: String, requestId: String, partitions: Int): Int =
        slotOfRequest(type, tenantId, requestId) % requirePartitions(partitions)

    /** The hash an empty text starts from: [hash] continues from it ([hash] of a seed). */
    internal const val EMPTY: Long = OFFSET_BASIS

    /** Whether [partitions] is a valid partition count: a power of two that divides [SLOTS]. */
    fun isValidPartitions(partitions: Int): Boolean =
        partitions in 1..SLOTS && partitions and (partitions - 1) == 0

    /**
     * Returns [partitions] when it is a valid partition count ([isValidPartitions]); fails with an
     * [IllegalArgumentException] that says why otherwise, and that the count chosen instead stays. Every log, command
     * topic and host configuration checks its partition count with it at start.
     */
    fun requirePartitions(partitions: Int): Int {
        require(isValidPartitions(partitions)) {
            "A log has $partitions partitions, but a partition count must be a power of two that divides $SLOTS " +
                "(1, 2, 4, …, $SLOTS): a partition is a hash slot modulo the count, so each holds as many slots. " +
                "Choose one such as 64, the default: it is fixed once the log holds entries."
        }
        return partitions
    }

    /**
     * The text the partition is hashed from; part of the format, and deliberately independent of
     * [AggregateRef.toString], which escapes its separators: this key keeps them raw, so an aggregate whose tenant
     * or id holds a `/` or a `%` stays in the partition its stored streams are in. That two refs may share a key only
     * puts them in one partition.
     */
    fun key(ref: AggregateRef): String = "${ref.type.context}.${ref.type.name}/${ref.tenantId}/${ref.id}"

    /** 64-bit FNV-1a over the UTF-8 bytes of [text]. */
    fun hash(text: String): Long {
        var hash = OFFSET_BASIS
        for (byte in text.encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xff)
            hash *= PRIME
        }
        return hash
    }

    /** MurmurHash3's 64-bit mixer (`fmix64`), finishing [hash] so every input bit reaches every output bit. */
    fun mix(hash: Long): Long {
        var h = hash
        h = h xor (h ushr MIX_SHIFT)
        h *= MIX_1
        h = h xor (h ushr MIX_SHIFT)
        h *= MIX_2
        h = h xor (h ushr MIX_SHIFT)
        return h
    }

    /**
     * [hash] continued from [seed] over the UTF-8 bytes of [text], encoded in place, with nothing allocated:
     * `hash(EMPTY, a)` is [hash] of `a`, and continued over a separator byte and `b`, it is [hash] of `a/b`. A lone
     * surrogate is encoded as `encodeToByteArray` encodes it, `?`, so a text that ends in a high surrogate, continued
     * directly by one that starts with a low surrogate, is not the hash of the two joined: a key's parts are separated.
     */
    internal fun hash(seed: Long, text: String): Long {
        var hash = seed
        var index = 0
        while (index < text.length) {
            val char = text[index++]
            val code = char.code
            when {
                code < 0x80 -> hash = hash(hash, code)
                code < 0x800 -> {
                    hash = hash(hash, 0xC0 or (code shr 6))
                    hash = hash(hash, 0x80 or (code and 0x3F))
                }
                char.isHighSurrogate() && index < text.length && text[index].isLowSurrogate() -> {
                    val point = Character.toCodePoint(char, text[index++])
                    hash = hash(hash, 0xF0 or (point shr 18))
                    hash = hash(hash, 0x80 or ((point shr 12) and 0x3F))
                    hash = hash(hash, 0x80 or ((point shr 6) and 0x3F))
                    hash = hash(hash, 0x80 or (point and 0x3F))
                }
                char.isSurrogate() -> hash = hash(hash, '?'.code)
                else -> {
                    hash = hash(hash, 0xE0 or (code shr 12))
                    hash = hash(hash, 0x80 or ((code shr 6) and 0x3F))
                    hash = hash(hash, 0x80 or (code and 0x3F))
                }
            }
        }
        return hash
    }

    /** [hash] continued from [seed] over one byte, [byte] (`0 until 256`). */
    internal fun hash(seed: Long, byte: Int): Long = (seed xor byte.toLong()) * PRIME
}
