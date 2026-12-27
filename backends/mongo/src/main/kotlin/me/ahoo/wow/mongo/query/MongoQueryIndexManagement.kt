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

package me.ahoo.wow.mongo.query

import com.mongodb.MongoCommandException
import com.mongodb.MongoExecutionTimeoutException
import com.mongodb.MongoOperationTimeoutException
import com.mongodb.client.MongoDatabase
import me.ahoo.wow.query.store.QueryIndexBuild
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The query indexes of one collection under the stores' contract ([me.ahoo.wow.query.store.StoreQueryIndexes]):
 * what stands is read from `listIndexes` with each build's information (a build in progress is listed as if it stood
 * without it), a build's progress from `$currentOp`. MongoDB keeps no index whose build ended before it finished: one
 * is there and valid, or building, or missing.
 *
 * Each missing index is built in turn ([MongoIndexBuild]), and none after one that waited too long for the
 * collection's lock, was interrupted, or turned out built by another: answered as building, the caller asks again.
 * One build runs on a collection at a time: while any managed one runs, nothing is started there, and each planned
 * index this call could not start is answered as building, by that build.
 *
 * On a sharded cluster an index is asserted, never inferred from the list a mongos gives, which is one shard's: every
 * call under `auto` sends each planned index to every shard with `createIndexes`, which answers at once where it
 * stands and builds it on a shard that lacks it, whatever left it lacking (a build that failed on one shard, a node
 * stopped between shards). `validate` and an inspection read that one shard's list. A build there is not watched
 * ([MongoIndexBuild]).
 *
 * MongoDB keeps one index per specification and refuses a second under another name: an index exactly as planned
 * under a name the plan does not hold, which an earlier version or an operator built, is that planned index. It is not
 * built again and is never unplanned, so no drop removes it, and a report names it as it stands. One that MongoDB
 * counts as the same but is not exactly as planned (hidden, say) refuses the build, naming it.
 */
internal object MongoQueryIndexManagement {
    private val log = LoggerFactory.getLogger(MongoQueryIndexes::class.java)

    /**
     * The longest a drop waits for the collection's lock, the most a write queues behind it: it is given up past it,
     * and asked again later.
     */
    val DROP_LOCK_WAIT: Duration = 1.seconds

    private const val NAMESPACE_NOT_FOUND = 26
    private const val INDEX_NOT_FOUND = 27
    private const val UNAUTHORIZED = 13
    private const val MONGOS = "isdbgrid"

    /** The fields of a specification as `listIndexes` gives it that are not the index's own options. */
    private val IDENTITY_FIELDS = setOf("v", "name", "ns")

    /** The options MongoDB ignores (`background`, since 4.2): an index that names one is as if it did not. */
    private val IGNORED = setOf("background")

    /** The options of a flag's: one set false is as if not named. */
    private val FLAGS = setOf("unique", "hidden", "sparse")

    /** The options of a planned index: an index with any other is not exactly as planned. */
    private val PLANNED_OPTIONS = setOf("key", "partialFilterExpression", "sparse")

    /**
     * Manages [indexes], those planned on [collection], as [mode] says: under `auto` builds each missing one, never one
     * that stands or whose build runs, unless [create] is false (only what stands is answered). [ensure] makes sure of
     * the collection before a build, as its store would. [admin] is the `admin` database, `$currentOp`'s and
     * `killOp`'s.
     */
    fun manage(
        database: MongoDatabase,
        admin: MongoDatabase,
        mode: Ddl,
        collection: String,
        indexes: List<MongoQueryIndex>,
        create: Boolean = true,
        ensure: (index: MongoQueryIndex) -> Unit = {},
    ): QueryIndexReport {
        if (!mode.checks) return QueryIndexReport.NONE
        val before = found(database, admin, collection)
        val plan = before.standingIn(indexes)
        if (!mode.creates || !create) return report(plan, before, emptyList(), emptyList(), before)
        // Through a mongos, an index listed as standing may be missing on a shard a killed build left.
        val everyShard = isMongos(admin)
        val pending = pendingOf(plan, before, everyShard)
        if (pending.isEmpty()) return report(plan, before, emptyList(), emptyList(), before)
        // Another build runs on the collection: nothing is started beside it.
        heldByOther(plan, pending, before, before)?.let { return it }
        ensure(pending.first())
        // Re-read after `ensure`: creating a missing collection also creates its store-owned indexes (`owner_ix`,
        // `space_ix`), which may already match a planned index of the same specification (#10716).
        val ensured = found(database, admin, collection)
        val ensuredPlan = ensured.standingIn(indexes)
        val toBuild = pendingOf(ensuredPlan, ensured, everyShard)
        val stoodByEnsure = stoodAfterEnsure(ensuredPlan, toBuild, ensured)
        if (toBuild.isEmpty()) {
            return report(ensuredPlan, before, emptyList(), emptyList(), ensured, stood = stoodByEnsure)
        }
        heldByOther(ensuredPlan, toBuild, before, ensured, stoodByEnsure)?.let { return it }
        val built = buildEach(database, admin, collection, toBuild, everyShard)
        logShardedSummary(collection, everyShard, built)
        val (created, held) = built.created to built.held
        val after = found(database, admin, collection)
        val answered = created + built.stood + held.map { it.name }
        val waiting = waitingOf(toBuild, answered, after)
        // Built by this call on a shard that lacked it: missing there before, whatever the listing said.
        val repaired = created.filter { it in before.valid }
        return report(ensuredPlan, before, created, repaired, after, held + waiting, built.stood + stoodByEnsure)
    }

    private fun heldByOther(
        plan: List<MongoQueryIndex>,
        pending: List<MongoQueryIndex>,
        before: Found,
        current: Found,
        stood: List<String> = emptyList(),
    ): QueryIndexReport? {
        val names = plan.mapTo(HashSet()) { it.name }
        val other = current.builds.entries.firstOrNull { (name, _) -> QueryIndexNames.isManaged(name) || name in names }
            ?: return null
        val held = pending.filter { it.name !in current.valid }.map { building(it, other.value.builder, null) }
        return report(plan, before, emptyList(), emptyList(), current, held, stood)
    }

    private fun pendingOf(plan: List<MongoQueryIndex>, state: Found, everyShard: Boolean): List<MongoQueryIndex> =
        plan.filter { it.name !in state.builds && (everyShard || it.name !in state.valid) }

    private fun stoodAfterEnsure(
        plan: List<MongoQueryIndex>,
        toBuild: List<MongoQueryIndex>,
        ensured: Found,
    ): List<String> = plan.filter { it !in toBuild && it.name in ensured.valid }.map { it.name }

    private fun waitingOf(
        toBuild: List<MongoQueryIndex>,
        answered: List<String>,
        after: Found,
    ): List<QueryIndexBuild> = toBuild.filter {
        it.name !in answered && it.name !in after.valid && it.name !in after.builds
    }.map { building(it, null, MongoIndexBuild.WAITING) }

    private fun logShardedSummary(collection: String, everyShard: Boolean, built: Built) {
        if (everyShard && built.stood.isNotEmpty()) {
            log.info(
                "Ensured query indexes of {}: created {} ({}), already present {} ({}).",
                collection,
                built.created.size,
                built.created,
                built.stood.size,
                built.stood,
            )
        }
    }

    /**
     * Under `auto`, once every one of [indexes] is valid and no build runs on [collection], drops each managed index
     * of [collection] they do not name, each waiting at most [DROP_LOCK_WAIT] for the collection's lock. Answers the
     * names dropped.
     *
     * Never invoke this on an older-minor node while newer-minor nodes are running in a mixed rollout: the older node
     * does not plan indexes introduced by the newer minor and would drop them.
     */
    fun dropUnplanned(
        database: MongoDatabase,
        admin: MongoDatabase,
        mode: Ddl,
        collection: String,
        indexes: List<MongoQueryIndex>,
    ): List<String> {
        if (!mode.creates) return emptyList()
        val found = found(database, admin, collection)
        val plan = found.standingIn(indexes)
        if (plan.any { it.name !in found.valid } || found.builds.isNotEmpty()) return emptyList()
        val planned = plan.mapTo(HashSet()) { it.name }
        val dropped = mutableListOf<String>()
        for (name in found.valid.filter { QueryIndexNames.isManaged(it) && it !in planned }.sorted()) {
            log.info("Dropping the query index {} of {}, which the plan no longer names.", name, collection)
            // Bounded by the call's own timeout, which the driver sends as the command's: it ignores a per-call
            // maxTime under the database's timeout (0, unbounded, for the builds).
            try {
                database.withTimeout(DROP_LOCK_WAIT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    .getCollection(collection).dropIndex(name)
            } catch (ignored: MongoOperationTimeoutException) {
                // A transaction holds the collection: the drop is asked again later, holding no write back meanwhile.
                break
            } catch (ignored: MongoExecutionTimeoutException) {
                // The server's answer of the same: the call's time ran out while it waited for the collection.
                break
            } catch (failure: MongoCommandException) {
                // Through a mongos, an earlier drop given up may have dropped it on some shards: it is gone there.
                if (failure.errorCode != INDEX_NOT_FOUND) throw failure
            }
            dropped += name
        }
        return dropped
    }

    /** What [buildEach] came to: the indexes it [created], those that [stood] already, and the one [held] back. */
    private class Built(val created: List<String>, val stood: List<String>, val held: List<QueryIndexBuild>)

    /**
     * Builds each of [pending] in turn ([MongoIndexBuild]) until one is killed, interrupted or found built by another,
     * after which none is started: answered as building, as that one's build when another runs it.
     */
    private fun buildEach(
        database: MongoDatabase,
        admin: MongoDatabase,
        collection: String,
        pending: List<MongoQueryIndex>,
        everyShard: Boolean,
    ): Built {
        val created = mutableListOf<String>()
        val stood = mutableListOf<String>()
        for (index in pending) {
            val outcome = MongoIndexBuild(database, admin, collection, index, everyShard).run()
            when (outcome) {
                MongoIndexBuild.Outcome.BUILT -> created += index.name
                MongoIndexBuild.Outcome.STOOD -> stood += index.name
                // Answered as waiting for the collection's lock, as those after it are, or as the other's build.
                MongoIndexBuild.Outcome.KILLED, MongoIndexBuild.Outcome.JOINED -> return Built(
                    created,
                    stood,
                    emptyList()
                )
                MongoIndexBuild.Outcome.INTERRUPTED ->
                    return Built(created, stood, listOf(building(index, null, MongoIndexBuild.INTERRUPTED_PHASE)))
            }
        }
        return Built(created, stood, emptyList())
    }

    private fun isMongos(admin: MongoDatabase): Boolean = admin.runCommand(Document("hello", 1)).getString("msg") == MONGOS

    /**
     * What [collection] holds: each index that stands, and each build in progress with who runs it and how far, by
     * name, with the specification `listIndexes` gives each.
     */
    private class Found(
        val valid: Set<String>,
        val builds: Map<String, QueryIndexBuild>,
        val specs: Map<String, Document> = emptyMap(),
    ) {
        /**
         * [indexes] as they stand here: each one an index exactly as it stands for, under a name the plan does not
         * hold, which MongoDB would refuse to build again, under that name instead. So it is not built again, never
         * unplanned nor dropped, and a report names it as it stands.
         */
        fun standingIn(indexes: List<MongoQueryIndex>): List<MongoQueryIndex> {
            val taken = indexes.mapTo(HashSet()) { it.name }
            return indexes.map { index ->
                if (index.name in valid || index.name in builds) return@map index
                val other = specs.entries.firstOrNull { (name, spec) -> name !in taken && index.isExactly(spec) }?.key
                    ?: return@map index
                log.info("The query index {} stands as {}, of the same specification.", index, other)
                taken += other
                index.copy(name = other)
            }
        }
    }

    /**
     * Whether [spec], as `listIndexes` gives it, is exactly this index: the same keys in order, the same filter and
     * sparseness, and no other option (a hidden index, a collation, a uniqueness, an expiry, a storage engine's).
     */
    private fun MongoQueryIndex.isExactly(spec: Document): Boolean {
        val key = spec["key"] as Document
        val expected = keyDocument()
        val options = spec.filter { (field, value) -> field !in IGNORED && !(field in FLAGS && value == false) }.keys
        return (options - IDENTITY_FIELDS - PLANNED_OPTIONS).isEmpty() &&
            key.keys.toList() == keys &&
            expected.all { (field, direction) ->
                (key[field] as? Number)?.toDouble() == (direction as Number).toDouble()
            } &&
            spec.get("partialFilterExpression", Document::class.java) == partialFilter() &&
            spec.getBoolean("sparse", false) == sparse
    }

    private fun found(database: MongoDatabase, admin: MongoDatabase, collection: String): Found {
        val listed = try {
            database.runCommand(
                Document("listIndexes", collection).append("includeIndexBuildInfo", true)
                    .append("cursor", Document("batchSize", Int.MAX_VALUE)),
            ).let { it["cursor"] as Document }.getList("firstBatch", Document::class.java)
        } catch (failure: MongoCommandException) {
            if (failure.errorCode == NAMESPACE_NOT_FOUND) emptyList() else throw failure
        }
        val valid = HashSet<String>()
        val builds = HashMap<String, QueryIndexBuild>()
        val specs = HashMap<String, Document>()
        listed.forEach { entry ->
            val spec = entry["spec"] as Document
            val name: String = spec.getString("name")
            specs[name] = spec
            val info = entry.get("indexBuildInfo", Document::class.java)
            if (info == null) {
                valid += name
            } else {
                val opid = info["opid"]
                val (done, total) = progressOf(admin, opid)
                builds[name] = QueryIndexBuild(name, "opid $opid", info.getString("phaseStr"), done, total)
            }
        }
        return Found(valid, builds, specs)
    }

    /**
     * How far the build [opid] runs, as `$currentOp` shows it: done and total, each null when it does not say. The
     * build runs on a thread of the server's own, of no user, which `$currentOp` lists only with every user's
     * operations and the idle ones: to a user who may see them (`inprog`, as `clusterMonitor` grants), else to none.
     */
    private fun progressOf(admin: MongoDatabase, opid: Any?): Pair<Long?, Long?> {
        val stage = Document("\$currentOp", Document("allUsers", true).append("idleConnections", true))
        val progress = try {
            admin.aggregate(listOf(stage, Document("\$match", Document("opid", opid)))).first()
                ?.get("progress", Document::class.java)
        } catch (failure: MongoCommandException) {
            if (failure.errorCode == UNAUTHORIZED) null else throw failure
        }
        return (progress?.get("done") as? Number)?.toLong() to (progress?.get("total") as? Number)?.toLong()
    }

    private fun building(index: MongoQueryIndex, builder: String?, phase: String?) =
        QueryIndexBuild(index.name, builder, phase, null, null)

    /**
     * The report of [indexes]: what [before] held missing (MongoDB holds none invalid), with those [repaired] on a
     * shard that lacked them and without those that [stood] when this call built them, what this call [created], and,
     * as [after] holds them, the builds of planned indexes, with those [held] back, and the managed indexes the plan
     * does not name.
     */
    private fun report(
        indexes: List<MongoQueryIndex>,
        before: Found,
        created: List<String>,
        repaired: List<String>,
        after: Found,
        held: List<QueryIndexBuild> = emptyList(),
        stood: List<String> = emptyList(),
    ): QueryIndexReport {
        val planned = indexes.mapTo(LinkedHashSet()) { it.name }
        val unplanned = (after.valid + after.builds.keys).filter { QueryIndexNames.isManaged(it) && it !in planned }
        // One that stood when this call built it was built by another meanwhile: it is not missing.
        val missing = indexes.filter {
            it.name !in before.valid && it.name !in before.builds && it.name !in stood || it.name in repaired
        }
        return QueryIndexReport(
            created = created,
            missing = missing.map { it.name },
            invalid = emptyList(),
            building = planned.mapNotNull { after.builds[it] } + held,
            unplanned = unplanned.sorted(),
        )
    }
}
