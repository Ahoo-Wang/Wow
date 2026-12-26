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

package me.ahoo.wow.mongo.snapshot

import com.mongodb.MongoWriteException
import com.mongodb.ReadConcern
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Updates
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.mongo.MongoTopology
import me.ahoo.wow.mongo.MongoVerifiedFormats
import me.ahoo.wow.mongo.anyClosing
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.FORMAT
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.OWNER_INDEX
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.TABLES
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.bson.Document
import kotlin.reflect.KClass

/**
 * Linearizable reads on a replica set or sharded cluster, falling back to plain primary reads on a standalone server
 * (which answers no `readConcern: linearizable`). Topology is checked once via `hello`, matching `MongoReservationStore`.
 */
internal class MongoSnapshotLatestReads(private val database: MongoDatabase) {
    private val standalone: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        MongoTopology.standalone(database.runCommand(Document("hello", 1)))
    }

    /** [collection] with `readConcern: linearizable`, or [collection] itself on a standalone server. */
    fun of(collection: MongoCollection<Document>): MongoCollection<Document> =
        if (standalone) collection else collection.withReadConcern(ReadConcern.LINEARIZABLE)
}

/**
 * The registry of a [MongoSnapshotStore]'s collections, [TABLES] in [database]: one record a collection, keyed by its
 * name, claimed and marked as `SnapshotRebuildStore` says, each call blocking on the caller's thread.
 *
 * A collection, or its owner index ([OWNER_INDEX], which the store creates with it before the first claim records it),
 * missing under its record was removed ([checked]); its record says so from then on. Read before anything creates the
 * collection, the index tells it even after an insert recreated the collection, which MongoDB does for any write.
 *
 * A record is read as it is stored, and its filters compare what is stored: every field a claim writes is read as
 * written, of its type, and a record without one, or holding another type, is refused wherever it is read, naming the
 * record and the field ([tableOf]). `removed`, which only a mark writes, is false until then, as the filters that
 * compare it (`removed != true`) read it.
 */
internal class MongoSnapshotTables(
    private val database: MongoDatabase,
    private val ddl: Ddl,
    /** The store's configured name, which its warning names. */
    private val store: String,
) {
    /**
     * The store's collections whose format was found readable, the registry among them: under `ddl: none`, one that does
     * not exist yet is not.
     */
    val formats = MongoVerifiedFormats(database, FORMAT, ddl)

    /** Linearizable reads of snapshot table records (plain reads on standalone servers). */
    val latest = MongoSnapshotLatestReads(database)

    /**
     * The registry, its format record claimed before this store first reads or writes it: a revision's claim may come
     * before any snapshot collection is made sure of, and its insert would create the registry without its record.
     */
    private val claimed: MongoCollection<Document> by lazy {
        formats.claim(TABLES)
        database.getCollection(TABLES)
    }

    /** [claimed], its format checked again while it does not exist ([MongoVerifiedFormats]). */
    private val tables: MongoCollection<Document> get() = claimed.also { formats.check(TABLES) }

    /** Read-only check whether [structure]'s persisted record in [TABLES] says removed; creates nothing. */
    fun isRemovedPersisted(structure: String): Boolean {
        val doc = database.getCollection(TABLES).find(Filters.eq(ID, structure)).first() ?: return false
        return tableOf(doc, store).removed
    }

    /**
     * The record of [structure]'s collection; one whose collection or owner index is missing, while this store manages
     * its structures, is recorded removed first, on the record that was read: while it is still at that generation and
     * not removed, so the mark lands only on that record. When it does not land, the record changed since (a renewal,
     * which makes the structure before it raises the record's generation, or another node's mark), and the record read
     * again is checked again. A mark that missed a record still at the generation it was read at, and not removed,
     * cannot land on it at all: that fails, naming the record, rather than marking it again. The generation only rises,
     * so the checks end. One index listing a check, which the maintenance makes once a round.
     */
    fun checked(structure: String): SnapshotTable? {
        val current = latest.of(tables)
        var table = current.find(Filters.eq(ID, structure)).first()?.let { tableOf(it, store) } ?: return null
        while (!table.removed && ddl.checks && !indexed(database, structure)) {
            markRemoved(structure, table)?.let { return it }
            val read = current.find(Filters.eq(ID, structure)).first() ?: return null
            val again = tableOf(read, store)
            check(again.removed || again.generation > table.generation) {
                "The record $structure in $TABLES of the store $store does not take the mark of its missing " +
                    "collection or index $OWNER_INDEX, though it is still at generation ${table.generation} and not " +
                    "removed: it holds $read, which this version of Wow did not write."
            }
            table = again
        }
        return table
    }

    /**
     * Records [structure]'s table removed while its record is still at [checked]'s generation and not removed; the
     * record after, or null when the mark did not land.
     */
    private fun markRemoved(structure: String, checked: SnapshotTable): SnapshotTable? {
        val marked = tables.findOneAndUpdate(
            Filters.and(
                Filters.eq(ID, structure),
                Filters.eq(GENERATION, checked.generation),
                Filters.ne(REMOVED, true),
            ),
            Updates.set(REMOVED, true),
            FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
        ) ?: return null
        logger.warn {
            "The collection $structure of the store $store, or its index $OWNER_INDEX, is missing under its record in " +
                "$TABLES: the snapshots it held are taken as removed, and the store serves it no more."
        }
        return tableOf(marked, store)
    }

    /**
     * Atomically replaces [structure]'s table record when every field equals [before] (or inserts [after] when
     * [before] is null and no record exists); returns whether it did. Unknown fields stored by a later version are
     * preserved because updates use `$set` on known fields only.
     */
    fun replace(structure: String, before: SnapshotTable?, after: SnapshotTable): Boolean {
        if (before == null) {
            return try {
                tables.insertOne(documentOf(structure, after))
                true
            } catch (failure: MongoWriteException) {
                if (!failure.isDuplicateKey()) {
                    throw failure
                }
                false
            }
        }
        val removedFilter = if (before.removed) {
            Filters.eq(REMOVED, true)
        } else {
            Filters.or(Filters.eq(REMOVED, false), Filters.exists(REMOVED, false))
        }
        val filter = Filters.and(
            Filters.eq(ID, structure),
            Filters.eq(REVISION, before.revision),
            Filters.eq(ACCESS_SCHEMA, before.accessSchema),
            Filters.eq(EPOCH, before.epoch),
            Filters.eq(REBUILDING, before.rebuilding),
            Filters.eq(BACKFILLED, before.backfilled),
            Filters.eq(FILL, WireNames.of(before.fill)),
            removedFilter,
            Filters.eq(GENERATION, before.generation),
            Filters.eq(MARKS, before.marks),
        )
        val update = Updates.combine(
            Updates.set(REVISION, after.revision),
            Updates.set(ACCESS_SCHEMA, after.accessSchema),
            Updates.set(EPOCH, after.epoch),
            Updates.set(REBUILDING, after.rebuilding),
            Updates.set(BACKFILLED, after.backfilled),
            Updates.set(FILL, WireNames.of(after.fill)),
            Updates.set(REMOVED, after.removed),
            Updates.set(GENERATION, after.generation),
            Updates.set(MARKS, after.marks),
        )
        return tables.updateOne(filter, update).matchedCount == 1L
    }

    private fun documentOf(structure: String, table: SnapshotTable): Document = Document(ID, structure)
        .append(REVISION, table.revision)
        .append(ACCESS_SCHEMA, table.accessSchema)
        .append(EPOCH, table.epoch)
        .append(REBUILDING, table.rebuilding)
        .append(BACKFILLED, table.backfilled)
        .append(FILL, WireNames.of(table.fill))
        .append(GENERATION, table.generation)
        .append(MARKS, table.marks)
        .also { if (table.removed) it.append(REMOVED, true) }

    companion object {
        /** The store's own: these lines moved from it, and an operator's filter names it. */
        private val logger = KotlinLogging.logger(MongoSnapshotStore::class.java.name)

        /**
         * Whether [structure]'s table in [database] was removed under its record, read only, whatever the store's
         * `ddl`: its record says so, or it has a record and the collection or its owner index is missing. The record is
         * read first: a first claim makes the collection and the index before it writes the record. What creates a
         * snapshot collection beside the store asks it first, so that it does not create one again; so does a query
         * where no maintenance round looks for the index (`ddl: none`).
         */
        fun removedUnder(
            tables: MongoCollection<Document>,
            database: MongoDatabase,
            structure: String,
        ): Boolean {
            val record = tables.find(Filters.eq(ID, structure)).first() ?: return false
            return tableOf(record, store = null).removed || !indexed(database, structure)
        }

        /**
         * The table [record] of [TABLES] records, each field read as it is stored ([read]), of the store named [store]
         * (null where the caller does not know it). The fill by its wire name: no case is added within 10.x
         * ([SnapshotFill]), so one this version does not know is refused, naming it.
         */
        private fun tableOf(record: Document, store: String?): SnapshotTable {
            val fill = record.required<String>(FILL, store)
            return SnapshotTable(
                revision = record.required(REVISION, store),
                accessSchema = record.required(ACCESS_SCHEMA, store),
                epoch = record.required(EPOCH, store),
                rebuilding = record.required(REBUILDING, store),
                backfilled = record.required(BACKFILLED, store),
                fill = checkNotNull(WireNames.entryOf<SnapshotFill>(fill)) {
                    "${subject(record, store)} holds the fill $fill, which is not one this version of Wow reads."
                },
                removed = record.read(REMOVED, store) ?: false,
                generation = record.required(GENERATION, store),
                marks = record.required(MARKS, store),
            )
        }

        /** [field] of this record, of [T] as a claim, a mark or a renewal writes it; refused when it is missing. */
        private inline fun <reified T : Any> Document.required(field: String, store: String?): T =
            read<T>(field, store) ?: throw IllegalStateException(unreadable(this, field, T::class, store, "has no"))

        /**
         * [field] of this record, of [T] as it is written, or null when the record does not hold it; refused, naming
         * the record and the field, when it holds another type.
         */
        private inline fun <reified T : Any> Document.read(field: String, store: String?): T? {
            val value = this[field] ?: return null
            return value as? T ?: throw IllegalStateException(unreadable(this, field, T::class, store, "holds another"))
        }

        /** Why [record] is refused: what it [has] of [field] and what it holds (e.g. a record edited by hand). */
        private fun unreadable(record: Document, field: String, type: KClass<*>, store: String?, has: String): String =
            "${subject(record, store)} $has $field of the type this version of Wow writes (${type.simpleName}): it " +
                "holds ${record.toJson()}, not a record this version wrote."

        private fun subject(record: Document, store: String?): String =
            "The record ${record[ID]} in $TABLES" + (store?.let { " of the store $it" } ?: "")

        /** Whether [structure]'s collection has its owner index, which the store creates with it. */
        private fun indexed(database: MongoDatabase, structure: String): Boolean =
            database.getCollection(structure).listIndexes().anyClosing { it.getString(NAME) == OWNER_INDEX }

        private const val NAME = "name"
        private const val REVISION = "revision"
        private const val ACCESS_SCHEMA = "access_schema"
        private const val EPOCH = "epoch"
        private const val REBUILDING = "rebuilding"
        private const val BACKFILLED = "backfilled"
        private const val FILL = "fill"
        private const val REMOVED = "removed"
        private const val GENERATION = "generation"
        private const val MARKS = "marks"
    }
}
