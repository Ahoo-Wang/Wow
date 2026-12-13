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

package me.ahoo.wow.mongo

import com.mongodb.MongoCommandException
import com.mongodb.MongoException
import com.mongodb.MongoTimeoutException
import com.mongodb.client.MongoCollection
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.time.Duration

/**
 * The unique keys the writes of a store's collections stand on, made sure of under `ddl: none` before a collection's
 * first write in this process that may insert into it (#7545): the unique ones of the indexes it is given, the
 * definitions the store creates under `ddl: auto` ([MongoFormat.index]), so that what is looked for is what is
 * created. One per store and kind of collection, keyed by the collection's name (the log's and the timers' are one per
 * aggregate type).
 *
 * Under `none` the store creates and checks nothing as it starts ([Ddl.NONE]), and MongoDB creates a collection that
 * does not exist on its first insert with the `_id` index alone: a write would then stand on no key, and two appends at
 * one version, a timer put twice or two acquisitions of one lease would all succeed. So that a missing structure fails
 * at its first write there too, as a missing table does on PostgreSQL, [beforeWrite] lists the collection's indexes
 * once and refuses, naming the collection, one that does not exist, and, naming the key, one without a unique key or
 * that holds it under another name or with another definition ([MongoFormat.holds], as `ddl: validate` refuses them).
 * Reads, updates without upsert, deletes and a node's start check nothing: none of them can create a collection.
 *
 * The check is one `listIndexes` a collection a process, within the bound of the collection it is given: the caller's
 * (a lease call's deadline), or the store's operation timeout. Once it passed, [beforeWrite] reads a map and sends
 * nothing; under `auto` and `validate`, which made sure of the same keys before any write, it reads one field.
 * Concurrent first writes of a collection wait on one check, on a [ReentrantLock] rather than a monitor, since the
 * check is a blocking driver call a virtual thread makes, for at most what the caller gives. A refusal is not
 * remembered: the next write lists the indexes again, so a schema made after it is taken without a restart. On a
 * sharded cluster the mongos answers `listIndexes`, and every unique index a sharded collection has begins with its
 * shard key, which the server refuses otherwise.
 *
 * **A collection that loses its keys under the running store** (#8171): dropped, and created again by MongoDB at the
 * next write with `_id` alone, or its key removed. What was made sure of once is not trusted for it: each write that
 * may insert names its unique key as its hint ([hint]), so the server refuses it when that index does not exist, and
 * the write cannot succeed without its key at no round trip more. Its refusal ([hinted], [refusal]) is thrown,
 * naming the key, and logged as an error once; the collection is then made sure of again at its next write, under every
 * `ddl`: `auto` makes its indexes, `validate` and `none` refuse until it has its keys. What it held before is gone, and
 * the store does not look for it.
 */
internal class MongoUniqueKeys(
    private val indexes: List<MongoIndexDefinition>,
    private val ddl: Ddl,
    /** What the store's collections hold, as the refusal of one found without its keys names it. */
    private val held: String = "documents",
    /**
     * The key whose index a write's hint proves the others stand beside, where a store's writes name one of several
     * (the log's streams name its version key): made last and listed last, so that a write that finds it finds them.
     */
    last: String? = null,
) {
    /** The store's indexes in the order they are made again: [last] after every other. */
    private val ordered: List<MongoIndexDefinition> = indexes.sortedBy { it.name == last }

    private val keys: List<MongoIndexDefinition> = ordered.filter { it.unique }

    /** The collections whose keys were made sure of, by name. */
    private val checked: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The collections a write found without the key its hint names, by name: made sure of again at their next write. */
    private val lost: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    /** The name of the store's one unique key: the index its writes name as their hint. */
    val hint: String get() = keys.single().name

    /**
     * Makes sure of the keys of [collection] before a write that may insert into it: once, under `ddl: none` alone,
     * listing within [collection]'s own bound, and again, under every `ddl`, once a write found it without its keys
     * ([refusal]). A write that waits on another's check waits at most [wait] (a lease call's time left), and fails as
     * a timeout past it; null waits for the check, itself bounded.
     */
    fun beforeWrite(collection: MongoCollection<Document>, wait: Duration? = null) {
        val name = collection.namespace.collectionName
        if (name !in lost && (ddl.checks || name in checked)) return
        val lock = locks.computeIfAbsent(name) { ReentrantLock() }
        val locked = if (wait == null) {
            lock.lock()
            true
        } else {
            lock.tryLock(wait.inWholeMilliseconds.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        }
        if (!locked) {
            throw MongoTimeoutException("The check of the unique keys of $name did not end within the call's $wait.")
        }
        try {
            if (name in lost) {
                remake(collection)
                checked += name
                lost -= name
            } else if (name !in checked) {
                verify(collection)
                checked += name
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * Runs [write], a write of [collection] whose hint names its unique key [key]: what it answers, or, when the server
     * refused it because that index does not exist ([MongoFailures.isHintRefused]), [refusal]'s exception thrown.
     */
    fun <T> hinted(collection: MongoCollection<*>, key: String = hint, write: () -> T): T = try {
        write()
    } catch (failure: MongoException) {
        if (!MongoFailures.isHintRefused(failure)) throw failure
        throw refusal(collection.namespace.collectionName, key, failure)
    }

    /**
     * The refusal of a write of the collection [name] that the server refused ([failure]) because its hinted unique
     * key [key] does not exist: what it refused wrote nothing, and the collection is made sure of again at its next
     * write ([beforeWrite]). The first refusal since it was last made sure of is logged as an error.
     */
    fun refusal(name: String, key: String, failure: MongoException): IllegalStateException {
        val message = "The collection $name has no unique key $key, which this store's writes stand on, though this " +
            "node made sure of it: it was dropped, or the key removed, under the running node, and the $held it " +
            "held before are gone. The write was refused, and what it refused wrote nothing; the next write makes " +
            "sure of the collection again (ddl auto makes its keys; validate and none refuse until it has them). " +
            "Stop every node and restore the collection if its $held matter (Operate › MongoDB)."
        if (lost.add(name)) {
            checked -= name
            logger.error(failure) { message }
        }
        return IllegalStateException(message, failure)
    }

    /**
     * Makes sure again of [collection], which a write found without its keys: under `ddl: auto` the store's indexes of
     * it are made as at its first use, under `validate` and `none` it is refused unless it has its keys ([verify]).
     */
    private fun remake(collection: MongoCollection<Document>) {
        if (ddl.creates) {
            ordered.forEach { MongoFormat.index(collection, it, ddl) }
        } else {
            verify(collection)
        }
    }

    /**
     * Refuses [collection] when it does not exist or does not hold each of [keys] as the store creates it: one
     * `listIndexes`. A collection that exists lists its `_id` index at least, so an empty listing is one that does not
     * exist. An account that may not list them is refused, naming the grant.
     */
    private fun verify(collection: MongoCollection<Document>) {
        val name = collection.namespace.collectionName
        val indexes = try {
            collection.listIndexes().into(ArrayList())
        } catch (refused: MongoCommandException) {
            if (refused.code != MongoFailures.UNAUTHORIZED) throw refused
            throw IllegalStateException(
                "This store's account may not list the indexes of the collection $name " +
                    "(${MongoFailures.summaryOf(refused)}): under ddl ${ddl.name.lowercase()} the store lists a " +
                    "collection's indexes " +
                    "before its first write, to refuse one without the unique keys its writes stand on. Grant the " +
                    "store's account listIndexes on $name.",
                refused,
            )
        }
        check(indexes.isNotEmpty()) {
            "The collection $name does not exist, and the store creates nothing under ddl ${ddl.name.lowercase()}: " +
                "its next write would create it without the unique keys its writes stand on " +
                "(${keys.joinToString { it.name }}). Create it first with them: " +
                "${keys.joinToString("; ") { it.specification }}."
        }
        keys.forEach { key ->
            check(MongoFormat.holds(collection, indexes, key, remedy = "create it as ${key.specification}")) {
                "${MongoFormat.described(collection, key)} is missing, and the store creates nothing under ddl " +
                    "${ddl.name.lowercase()}: its writes stand on that unique key. Create it first, as " +
                    "${key.specification}."
            }
        }
    }
}

private val logger = KotlinLogging.logger(MongoUniqueKeys::class.java.name)
