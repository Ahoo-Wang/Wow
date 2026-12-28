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

package me.ahoo.wow.runtime.matrix

import me.ahoo.wow.test.matrix.MatrixKey

/**
 * A row of the event half (#7611): the change between version N and N+1 of the producer's contract, to the event
 * N commits as `shop.cart.ItemAdded` at revision 1. [alias] is the former name N+1's `@Alias` writes, for a rename.
 */
enum class EventRow(override val key: String, val alias: String? = null) : MatrixKey {
    /** Renamed `ItemPut`, with `@Alias("ItemAdded")`. */
    RENAME_SIMPLE("rename-simple", "ItemAdded"),

    /** Renamed `ItemPut`, with `@Alias("shop.cart.ItemAdded")`. */
    RENAME_FULL("rename-full", EventVersions.ITEM_ADDED),

    /** Raised to revision 2, with an `@Upgrade` from revision 1. */
    REVISION("revision"),

    /** Renamed `ItemPut` and raised to revision 2. */
    RENAME_AND_REVISION("rename-and-revision", "ItemAdded"),

    /** An optional value added, at the same revision. */
    OPTIONAL_PROPERTY("optional-property"),

    /**
     * A `@Sensitive` value added, at revision 2: a publisher of N never publishes it, N+1's masks it. The masks are
     * the runtime's test masks; the query side's own are #7613's matrix.
     */
    SENSITIVE_ADDED("sensitive-added"),

    /** Retired: N+1 lists it in `retiredEvents` and commits it no more. */
    RETIRED("retired"),
    ;

    /** Whether N+1 renames the event, which a consumer on N does not know by its new name. */
    val renames: Boolean get() = alias != null
}

/** One commit of a cell's stream: written by a node of [writer]'s code, published by a node of [publisher]'s. */
data class Commit(val writer: Version, val publisher: Version) {
    override fun toString(): String = "${writer.key}→${publisher.key}"
}

/**
 * A column of the event half: who runs which version. [consumer] is the contract the consumer holds; [streams] are
 * the aggregates the producer commits, each its commits in order (a sentinel follows them, written and published as the
 * last one), each on an aggregate of its own, so a parked one holds none of the others.
 */
enum class EventColumn(override val key: String, val consumer: Version, val streams: List<List<Commit>>) : MatrixKey {
    /** Every side on N: the matrix's own check that a cell delivers. */
    SAME_N("same-n", Version.N, listOf(listOf(Commit(Version.N, Version.N)))),

    /** Every side on N+1. */
    SAME_N1("same-n1", Version.N1, listOf(listOf(Commit(Version.N1, Version.N1)))),

    /** The producer upgraded, the consumer still on contract N. */
    PRODUCER_FIRST("producer-first", Version.N, listOf(listOf(Commit(Version.N1, Version.N1)))),

    /** The consumer took contract N+1 first, the producer still on N. */
    CONSUMER_FIRST("consumer-first", Version.N1, listOf(listOf(Commit(Version.N, Version.N)))),

    /** The producer's nodes mid-upgrade, each pair of writer and publisher, a consumer on N. */
    ROLLING_CONSUMER_N("rolling-consumer-n", Version.N, ROLLING),

    /** The producer's nodes mid-upgrade, a consumer on N+1. */
    ROLLING_CONSUMER_N1("rolling-consumer-n1", Version.N1, ROLLING),

    /** A consumer on N+1 reading the topic from its start: the history N published, then what N+1 did. */
    FROM_BEGINNING(
        "from-beginning",
        Version.N1,
        listOf(listOf(Commit(Version.N, Version.N), Commit(Version.N1, Version.N1))),
    ),
}

/** The four pairs of writer and publisher while the producer's nodes run both versions, each its own stream. */
private val ROLLING: List<List<Commit>> =
    Version.entries.flatMap { writer -> Version.entries.map { publisher -> listOf(Commit(writer, publisher)) } }

/** What a cell's consumer made of the committed events. */
sealed interface EventAnswer {
    /**
     * Every committed event the consumer's contract declares reached its typed handler, each once, in order, each the
     * class and the values that contract is promised for its commit.
     */
    data object Delivered : EventAnswer

    /**
     * Every committed event reached the consumer as promised, except [skipped] values (explicitly retired events, or
     * new defaulted event fields an older consumer on N does not declare): permitted ONLY for those cases (Art. 10).
     */
    data class ValueSkipped(val skipped: List<String>) : EventAnswer

    /**
     * The consumer parked an aggregate, saying why, and, once it held contract N+1 and the operator retried the
     * entry, [retried]: delivered, or parked again, when its event class carries no upgrade that reads it.
     */
    data class FailedVisibly(val retried: Retried) : EventAnswer

    /**
     * Committed events the typed handler never received while nothing failed, each by the commit that carried it
     * and what was published of it (`n→n1: shop.cart.ItemPut@1`; `n1→n, published by n1: …` when its publisher could
     * not read it): the failure the matrix exists to find.
     */
    data class Lost(val commits: List<String>) : EventAnswer

    /**
     * Committed events the typed handler received otherwise than its contract is promised, as a wrong class or wrong
     * values, each by its commit, what was received and what was promised (an upgrade that did not run reads so).
     */
    data class Altered(val commits: List<String>) : EventAnswer
}

/** What a retry of a parked entry did, once the consumer held contract N+1. */
enum class Retried { DELIVERED, PARKED_AGAIN }
