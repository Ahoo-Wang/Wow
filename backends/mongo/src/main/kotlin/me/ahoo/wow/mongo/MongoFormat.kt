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
import com.mongodb.MongoWriteException
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Ddl
import org.bson.Document

/**
 * The format versions of stored structures: one document per structure (a log or a snapshot
 * collection) in [COLLECTION], keyed by the structure's name and recorded by the collection, not by each document.
 * `createSchema` claims its structure's version before creating it: the first claim records it, a structure recorded
 * under another version is refused, and so is a collection that exists without a record (Wow did not record its
 * layout), so this version of Wow never reads or writes a layout it does not know. Nothing is converted from one
 * version to another.
 *
 * **Adjacent-minor schema rules**:
 * - **Indexes are additive-only**: within the same `wow_format`, a newer minor may add an index only under a new name
 *   and must never alter the key specification, `unique`/`sparse` options, collation or `partialFilterExpression` of
 *   an existing named index that older minors validate. During a mixed-minor rollout, never invoke `dropUnplanned` on
 *   an older-minor node (it does not plan the newer minor's indexes and would drop them).
 * - **Log block protocol frozen within a format**: the partition-counter block state machine (`counters.blocks`,
 *   `sealed`, `next`) and the log collections' unique-key layout are frozen within a `wow_format`; any change
 *   requires incrementing `wow_format`.
 */
@InternalWowApi
object MongoFormat {
    /**
     * Makes sure of [structure] as [ddl] says ([ensure]): creating it [record]s it, validating it checks its record
     * ([validate]). Under [Ddl.NONE], DDL is skipped, but any existing format record for [structure] is still
     * checked ([checkRecorded]) so a structure recorded at another format version is refused. Answers whether the
     * record was there and matched: always under a ddl that checks. A caller that remembers what it checked remembers
     * only then ([MongoVerifiedFormats]).
     */
    fun claim(database: MongoDatabase, structure: String, version: Int, ddl: Ddl): Boolean {
        val bounded = MongoTimeouts.ddl(database)
        if (!ddl.checks) return checkRecorded(bounded, structure, version)
        ensure(ddl, structure, create = { record(bounded, structure, version) }) {
            validate(bounded, structure, version)
        }
        return true
    }

    /**
     * Makes sure of the structure [missing] names under a [ddl] that checks: [create]s it, which is idempotent, when
     * the ddl creates, then [validate]s it, which answers whether it exists; one that does not is refused, naming it.
     */
    private fun ensure(ddl: Ddl, missing: String, create: () -> Unit, validate: () -> Boolean) {
        if (ddl.creates) create()
        check(validate()) {
            if (ddl.creates) {
                "$missing does not exist after its creation."
            } else {
                "$missing does not exist, and the store only validates its schema (ddl validate): create it first, " +
                    "with ddl auto once or the migration tool."
            }
        }
    }

    /**
     * Refuses [structure] when [COLLECTION] records it at another [version]: used under [Ddl.NONE] so skipping DDL
     * never lets this version read or write a structure recorded in an unsupported format, while still allowing a
     * structure that does not yet exist or was created without a format record. Answers whether it is recorded: one
     * that is not may be made later, in another format, so its caller asks again.
     */
    internal fun checkRecorded(database: MongoDatabase, structure: String, version: Int): Boolean {
        val stored = recorded(database, structure) ?: return false
        checkVersion(structure, stored, version)
        return true
    }

    /**
     * Whether [structure] is recorded; refuses it when it is recorded at another [version], and when the collection
     * exists without a record (Wow did not record its layout), which `ddl: auto` would refuse too: not as a collection
     * that does not exist.
     */
    fun validate(database: MongoDatabase, structure: String, version: Int): Boolean {
        val stored = recorded(database, structure)
        if (stored == null) {
            check(!exists(database, structure)) { unrecorded(structure) }
            return false
        }
        checkVersion(structure, stored, version)
        return true
    }

    /**
     * Checks collections before a store reads or writes them, those its registry lists among them, [structures] being
     * the name and the format version it reads of each: one recorded at another version is refused under every [ddl],
     * and one that exists without a record under a ddl that checks, as [validate] refuses it. Answers the names the
     * caller need not check again: those whose record was there and matched, and under `none` those that exist without
     * one ([recordedSince]). A collection that does not exist yet is not among them: it may be made in another format.
     */
    internal fun validateRegistered(
        database: MongoDatabase,
        ddl: Ddl,
        structures: List<Pair<String, Int>>,
    ): Set<String> {
        if (structures.isEmpty()) return emptySet()
        val stored = database.getCollection(COLLECTION).find(Filters.`in`(ID, structures.map { it.first }))
            .mapClosing { it.getString(ID) to it.getInteger(VERSION) }.toMap()
        return structures.mapNotNullTo(HashSet()) { (structure, version) ->
            val actual = stored[structure] ?: recordedSince(database, ddl, structure, version)
            actual?.let {
                checkVersion(structure, it, version)
                structure
            }
        }
    }

    /**
     * The version of [structure], which had no record: null when it does not exist. A collection's record is written
     * before the collection ([record]), so one that exists has its record by now, which another node may have just made.
     * One that has none even then was not made by Wow, and gets no record later: it is refused under a [ddl] that
     * checks, and under `none`, whose schema is someone else's, taken at the [version] this store reads.
     */
    private fun recordedSince(database: MongoDatabase, ddl: Ddl, structure: String, version: Int): Int? {
        if (!seen(database, ddl, structure)) return null
        return recorded(database, structure) ?: version.also { check(!ddl.checks) { unrecorded(structure) } }
    }

    /** [exists]; under `none`, an account that may not list the collections has not seen it. */
    private fun seen(database: MongoDatabase, ddl: Ddl, structure: String): Boolean = try {
        exists(database, structure)
    } catch (denied: MongoCommandException) {
        if (ddl.checks || denied.code != MongoFailures.UNAUTHORIZED) throw denied
        false
    }

    /** The version [structure] is recorded at, null when it has no record. */
    private fun recorded(database: MongoDatabase, structure: String): Int? =
        database.getCollection(COLLECTION).find(Filters.eq(ID, structure)).first()?.getInteger(VERSION)

    private fun exists(database: MongoDatabase, structure: String): Boolean =
        database.listCollectionNames().filter(Filters.eq(NAME, structure)).first() != null

    private fun checkVersion(structure: String, stored: Int, version: Int) = check(stored == version) {
        "$structure is stored in format $stored; this version of Wow reads format $version. " +
            "Open it with the version of Wow that wrote it, or start from an empty store."
    }

    private fun unrecorded(structure: String): String =
        "$structure exists without a format record: Wow did not record its layout, so it is not read. " +
            "Drop it, or restore its record with it."

    /**
     * Makes sure of the index [definition] on [collection] as [ddl] says ([ensure]), nothing under one that does not
     * check: creating it is idempotent; validating it checks that the collection has it as Wow creates it ([holds]).
     * Under `ddl: auto`, an index of that name and another definition fails the creation; it is then named the same
     * way.
     */
    @InternalWowApi
    fun index(collection: MongoCollection<Document>, definition: MongoIndexDefinition, ddl: Ddl) {
        if (!ddl.checks) return
        val bounded = MongoTimeouts.ddl(collection)
        ensure(ddl, described(collection, definition), create = { createQuietly(bounded, definition) }) {
            holds(collection, bounded.listIndexes().into(ArrayList()), definition)
        }
    }

    /**
     * Creates [definition] on [collection] when missing and compares what stands against it ([holds]): used by
     * [MongoShards] when sharding a collection, where creation is already gated by `ddl.creates`. With [matchByKey],
     * an index of its keys and options under another name, beside which the server creates no second one, serves too.
     */
    internal fun createIndex(
        collection: MongoCollection<Document>,
        definition: MongoIndexDefinition,
        matchByKey: Boolean = false,
    ) {
        val bounded = MongoTimeouts.ddl(collection)
        createQuietly(bounded, definition)
        val indexes = bounded.listIndexes().into(ArrayList())
        check(holds(collection, indexes, definition, matchByKey = matchByKey)) {
            "${described(collection, definition)} does not exist after its creation."
        }
    }

    private fun createQuietly(collection: MongoCollection<Document>, definition: MongoIndexDefinition) {
        try {
            definition.createIn(collection)
        } catch (conflict: MongoCommandException) {
            // An index of this name, or of these keys, with another definition: the check names it.
            if (conflict.code !in INDEX_CONFLICTS) throw conflict
        }
    }

    /**
     * Validates [definition] on [collection] when an index of its name, or with [matchByKey] one of its keys under any
     * name, already exists: used for an index a store only creates on some topologies (`shard_key` on a sharded
     * cluster), so that one made by hand or changed since is refused under `validate` and `auto` while an unsharded
     * collection (which has none) passes. When [database] is given, skips listing indexes when [collection] does not
     * exist yet (for collections such as creation claims and reservations that have no other index and are created
     * lazily on first write).
     */
    internal fun indexIfPresent(
        collection: MongoCollection<Document>,
        definition: MongoIndexDefinition,
        database: MongoDatabase? = null,
        matchByKey: Boolean = false,
    ) {
        if (database != null && !collectionExists(database, collection.namespace.collectionName)) {
            return
        }
        val bounded = MongoTimeouts.ddl(collection)
        val indexes = bounded.listIndexes().into(ArrayList())
        if (matchByKey || indexes.any { it.getString(NAME) == definition.name }) {
            holds(collection, indexes, definition, matchByKey = matchByKey)
        }
    }

    /**
     * Whether [indexes], [collection]'s as `listIndexes` reports them, hold [definition] as Wow creates it, its keys in
     * order, `unique`, `sparse`, its partial filter and no collation ([MongoIndexDefinition]): false when no index has
     * its name. Refuses an index of its name that differs, naming each difference (#6748), and one that holds its keys
     * under another name, which Wow does not read: the log tells a duplicate request from a version conflict by the
     * key's name in the server's refusal. An index that
     * differs is to be dropped and then, as [remedy] says, made again: `ddl: auto` does under `validate`, where the
     * structures have their format records; under `none` they need not, and the operator creates it as Wow does.
     *
     * With [matchByKey], for an index whose name nothing reads, such as a shard key's, one that holds its keys under
     * another name (the one MongoDB gives by default, say) is as good when its options are the same (#11545). An index
     * of its name is still the one compared; without it, when each index of its keys differs, the first is refused
     * under the name it has.
     */
    internal fun holds(
        collection: MongoCollection<Document>,
        indexes: List<Document>,
        definition: MongoIndexDefinition,
        remedy: String = "start once with ddl auto, which creates it, or create it as ${definition.specification}",
        matchByKey: Boolean = false,
    ): Boolean {
        val described = described(collection, definition)
        val existing = indexes.firstOrNull { it.getString(NAME) == definition.name }
        if (existing == null) {
            val sameKeys = indexes.filter(definition::hasKeys)
            val other = sameKeys.firstOrNull() ?: return false
            check(matchByKey) {
                "$described is missing: its keys are the index ${other.getString(NAME)}'s, which Wow does " +
                    "not read under that name. Drop it, or create the index as ${definition.specification}."
            }
            check(sameKeys.any { definition.differences(it).isEmpty() }) {
                "The index ${other.getString(NAME)} of ${collection.namespace.collectionName}, which has the keys of " +
                    "Wow's ${definition.name}, is not the one this version of Wow creates: " +
                    "${definition.differences(other).joinToString("; ")}. Drop it and $remedy."
            }
            return true
        }
        val differences = definition.differences(existing)
        check(differences.isEmpty()) {
            "$described is not the one this version of Wow creates: ${differences.joinToString("; ")}. Drop it " +
                "and $remedy."
        }
        return true
    }

    /** Whether the collection [name] already exists in [database], checked within the DDL timeout. */
    internal fun collectionExists(database: MongoDatabase, name: String): Boolean =
        exists(MongoTimeouts.ddl(database), name)

    /** The index [definition] of [collection], as a refusal names it. */
    internal fun described(collection: MongoCollection<Document>, definition: MongoIndexDefinition): String =
        "The index ${definition.name} of ${collection.namespace.collectionName}"

    /** The collection of format versions, shared by every structure in the database. */
    const val COLLECTION = "wow_format"

    private const val ID = "_id"
    private const val VERSION = "version"

    /** A collection's name in a listing of a database's collections, an index's in a listing of its indexes. */
    private const val NAME = "name"

    /**
     * The server's refusals of an index whose name or keys an index of another definition has: `IndexOptionsConflict`
     * and `IndexKeySpecsConflict`.
     */
    private val INDEX_CONFLICTS = setOf(85, 86)

    /**
     * Records [structure], the collection about to be created in [database], at [version] when it has no version
     * yet; [validate] checks the version recorded. Fails when the collection already exists without a record.
     */
    fun record(database: MongoDatabase, structure: String, version: Int) {
        val formats = database.getCollection(COLLECTION)
        if (formats.find(Filters.eq(ID, structure)).first() == null) {
            // The record is written before the collection is created, so one without a record is not of a layout Wow
            // recorded; a collection that appeared since the first read was created by a concurrent claim, whose
            // record now exists.
            check(!exists(database, structure) || formats.find(Filters.eq(ID, structure)).first() != null) {
                unrecorded(structure)
            }
        }
        try {
            formats.insertOne(Document(ID, structure).append(VERSION, version))
        } catch (failure: MongoWriteException) {
            // Another claim recorded it first, or it was recorded before: the stored version decides.
            if (!failure.isDuplicateKey()) {
                throw failure
            }
        }
    }
}
