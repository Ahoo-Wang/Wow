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
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Updates
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.mongo.MongoFormat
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
     * The registry, its format record claimed before this store first reads or writes it: a revision's claim may come
     * before any snapshot collection is made sure of, and its insert would create the registry without its record.
     */
    private val tables: MongoCollection<Document> by lazy {
        MongoFormat.claim(database, TABLES, FORMAT, ddl)
        database.getCollection(TABLES)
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
        var table = tables.find(Filters.eq(ID, structure)).first()?.let { tableOf(it, store) } ?: return null
        while (!table.removed && ddl.checks && !indexed(database, structure)) {
            markRemoved(structure, table)?.let { return it }
            val read = tables.find(Filters.eq(ID, structure)).first() ?: return null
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

    /** Claims [structure]'s table as [MongoSnapshotStore.claim] says; its record after. */
    fun claim(structure: String, revision: Int, fill: SnapshotFill, lower: Boolean): SnapshotTable {
        try {
            tables.insertOne(
                Document(ID, structure).append(REVISION, revision).append(REBUILDING, revision != 1)
                    .append(BACKFILLED, false).append(FILL, WireNames.of(fill)).append(GENERATION, 1)
                    .append(NULLS_MARKED, true),
            )
        } catch (failure: MongoWriteException) {
            if (!failure.isDuplicateKey()) {
                throw failure
            }
            val changes = if (lower) Filters.ne(REVISION, revision) else Filters.lt(REVISION, revision)
            tables.updateOne(
                Filters.and(Filters.eq(ID, structure), changes),
                Updates.combine(Updates.set(REVISION, revision), Updates.set(REBUILDING, true)),
            )
        }
        return tableOf(checkNotNull(tables.find(Filters.eq(ID, structure)).first()), store)
    }

    /**
     * Renews [structure]'s table as [MongoSnapshotStore.renew] says: while its record's generation is below
     * [generation], [make] makes its collection and owner index, then the record is reset while it still is; its
     * record after, or null when it has none.
     */
    fun renew(structure: String, generation: Int, make: () -> Unit): SnapshotTable? {
        val recorded = tables.find(Filters.eq(ID, structure)).first()?.let { tableOf(it, store) } ?: return null
        if (recorded.generation >= generation) {
            return recorded
        }
        // The collection before the record: a reset record never stands over a missing collection.
        make()
        tables.updateOne(
            Filters.and(Filters.eq(ID, structure), Filters.lt(GENERATION, generation)),
            Updates.combine(
                Updates.set(BACKFILLED, false),
                Updates.set(FILL, WireNames.of(SnapshotFill.BACKFILL)),
                Updates.set(REMOVED, false),
                Updates.set(GENERATION, generation),
                Updates.set(NULLS_MARKED, true),
            ),
        )
        return tables.find(Filters.eq(ID, structure)).first()?.let { tableOf(it, store) }
    }

    /** Marks [structure]'s table backfilled while it is at [revision] and [generation]; its record after, or null. */
    fun markBackfilled(structure: String, revision: Int, generation: Int): SnapshotTable? = tables.findOneAndUpdate(
        Filters.and(Filters.eq(ID, structure), Filters.eq(REVISION, revision), Filters.eq(GENERATION, generation)),
        Updates.set(BACKFILLED, true),
        FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
    )?.let { tableOf(it, store) }

    /** Marks [structure]'s table as [MongoSnapshotStore.mark] says; its record after, or null. */
    fun mark(structure: String, revision: Int, rebuilding: Boolean?, backfilled: Boolean?): SnapshotTable? {
        val filter = Filters.and(Filters.eq(ID, structure), Filters.eq(REVISION, revision))
        val changes = listOfNotNull(
            rebuilding?.let { Updates.set(REBUILDING, it) },
            backfilled?.let { Updates.set(BACKFILLED, it) },
        )
        val marked = if (changes.isEmpty()) {
            tables.find(filter).first()
        } else {
            tables.findOneAndUpdate(
                filter,
                Updates.combine(changes),
                FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
            )
        }
        return marked?.let { tableOf(it, store) }
    }

    companion object {
        /** The store's own: these lines moved from it, and an operator's filter names it. */
        private val logger = KotlinLogging.logger(MongoSnapshotStore::class.java.name)

        /**
         * Whether [structure]'s table in [database] was removed under its record, read only: its record says so, or,
         * for a store that manages its structures ([ddl]), the collection or its owner index is missing. What creates
         * a snapshot collection beside the store asks it first, so that it does not create one again.
         */
        fun removedUnder(database: MongoDatabase, structure: String, ddl: Ddl): Boolean {
            val record = database.getCollection(TABLES).find(Filters.eq(ID, structure)).first() ?: return false
            return tableOf(record, store = null).removed || ddl.checks && !indexed(database, structure)
        }

        /**
         * Whether [structure]'s snapshot table record in [database] records that `accessNull` backfill has completed
         * ([NULLS_MARKED], #7425): `true` when done, `false` when the record exists without the flag (pre-marker table),
         * or `null` when no record exists yet.
         */
        fun nullsMarked(database: MongoDatabase, structure: String): Boolean? {
            val record = database.getCollection(TABLES).find(Filters.eq(ID, structure)).first() ?: return null
            return record.read<Boolean>(NULLS_MARKED, store = null) ?: false
        }

        /** Records [NULLS_MARKED] `true` on [structure]'s existing record in `wow_snapshot_table`; returns whether one matched. */
        fun markNullsMarked(database: MongoDatabase, structure: String): Boolean =
            database.getCollection(TABLES).updateOne(
                Filters.eq(ID, structure),
                Updates.set(NULLS_MARKED, true),
            ).matchedCount > 0

        /**
         * The table [record] of [TABLES] records, each field read as it is stored ([read]), of the store named [store]
         * (null where the caller does not know it). The fill by its wire name: no case is added within 10.x
         * ([SnapshotFill]), so one this version does not know is refused, naming it.
         */
        private fun tableOf(record: Document, store: String?): SnapshotTable {
            val fill = record.required<String>(FILL, store)
            return SnapshotTable(
                revision = record.required(REVISION, store),
                rebuilding = record.required(REBUILDING, store),
                backfilled = record.required(BACKFILLED, store),
                fill = checkNotNull(WireNames.entryOf<SnapshotFill>(fill)) {
                    "${subject(record, store)} holds the fill $fill, which is not one this version of Wow reads."
                },
                removed = record.read(REMOVED, store) ?: false,
                generation = record.required(GENERATION, store),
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

        /**
         * Why [record] is refused: what it [has] of [field], what it holds, and the way out. A record this version did
         * not write: a 10.0 pre-release's registry, which is not carried over, or one edited by hand.
         */
        private fun unreadable(record: Document, field: String, type: KClass<*>, store: String?, has: String): String =
            "${subject(record, store)} $has $field of the type this version of Wow writes (${type.simpleName}): it " +
                "holds ${record.toJson()}, not a record this version wrote. A 10.0 pre-release's registry is not " +
                "carried over; to keep this database, stop every node and run the statements of Operate > Upgrades, " +
                "\"A snapshot table's record holds its generation\"."

        private fun subject(record: Document, store: String?): String =
            "The record ${record[ID]} in $TABLES" + (store?.let { " of the store $it" } ?: "")

        /** Whether [structure]'s collection has its owner index, which the store creates with it. */
        private fun indexed(database: MongoDatabase, structure: String): Boolean =
            database.getCollection(structure).listIndexes().any { it.getString(NAME) == OWNER_INDEX }

        private const val NAME = "name"
        private const val REVISION = "revision"
        private const val REBUILDING = "rebuilding"
        private const val BACKFILLED = "backfilled"
        private const val FILL = "fill"
        private const val REMOVED = "removed"
        private const val GENERATION = "generation"

        /** Done-flag recorded on a table's document once every snapshot holds `accessNull` (#7425). */
        const val NULLS_MARKED = "nulls_marked"
    }
}
