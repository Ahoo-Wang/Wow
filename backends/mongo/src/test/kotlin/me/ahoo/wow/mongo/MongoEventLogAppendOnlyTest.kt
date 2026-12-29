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

import com.mongodb.MongoClientSettings
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.UpdateManyModel
import com.mongodb.client.model.WriteModel
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.AggregateCollection
import me.ahoo.wow.mongo.log.MongoLogAccess
import me.ahoo.wow.mongo.log.MongoLogCollections
import me.ahoo.wow.mongo.log.MongoLogDocuments
import me.ahoo.wow.mongo.log.MongoLogLookups
import me.ahoo.wow.spi.access.AccessStamp
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * No code rewrites or deletes a document of the log but its access fields (documentation/designs/principles.md,
 * article 1):
 * - the updates that stamp the access attributes set or unset `access`, `access_key`, `access_version` and
 *   `access_as_of_epoch`, and no other field;
 * - every driver call of the main sources that changes or removes documents is a stamp, the check of the account's
 *   grant, or one listed here by its file, its receiver and its method, on a collection that is no log's;
 * - every command they run is listed here by its file and its name, and none changes a document; no pipeline of theirs
 *   stores its result in a collection.
 *
 * A new one fails until it is listed, and so does a listed one that is gone.
 *
 * The scan reads the sources without their comments, and takes a call by its receiver as it is written there. It does
 * not judge which collection that is: a receiver it does not know is reported, and so is a command it cannot read.
 */
class MongoEventLogAppendOnlyTest {
    private val updates = mutableListOf<Bson>()

    /** A log collection that takes updates and keeps them; any other call on it fails the test. */
    private val orders = mockk<MongoCollection<Document>> {
        every { updateOne(any<Bson>(), any<Bson>()) } answers {
            updates += secondArg<Bson>()
            UpdateResult.acknowledged(0, 0, null)
        }
        every { updateMany(any<Bson>(), any<Bson>()) } answers {
            updates += secondArg<Bson>()
            UpdateResult.acknowledged(1, 1, null)
        }
        every { bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } answers {
            val models = firstArg<List<UpdateManyModel<Document>>>()
            updates += models.map { checkNotNull(it.update) }
            BulkWriteResult.acknowledged(0, models.size, 0, models.size, emptyList(), emptyList())
        }
    }
    private val collections = mockk<MongoLogCollections> {
        every { of(ORDER) } returns mockk<AggregateCollection> { every { log } returns orders }
        every { unensuredLogOf(ORDER.name) } returns orders
    }
    private val walks = mockk<MongoCollection<Document>> {
        every { updateOne(any<Bson>(), any<Bson>()) } returns UpdateResult.acknowledged(0, 0, null)
    }
    private val access = MongoLogAccess(
        client = mockk(),
        standalone = true,
        dispatcher = Dispatchers.Unconfined,
        collections = collections,
        lookups = MongoLogLookups(PARTITIONS, MongoLogDocuments(ORDER.context)),
        walks = walks,
        partitions = PARTITIONS,
    )

    @Test
    fun `a stamp sets and unsets the access fields alone, whether or not an attribute has a value`() {
        val stamps = listOf(
            stamp(mapOf("owner" to "u-owner", "space" to null, "region" to "eu", "tags" to listOf("vip", "gold"))),
            stamp(emptyMap()),
        )
        runBlocking {
            stamps.forEach { access.stamp(it).assert().isEqualTo(1) }
            access.stampAll(stamps).assert().isEqualTo(stamps.size)
        }

        // Each stamp alone, then each of the two together.
        updates.assert().hasSize(stamps.size * 2)
        val written = updates.map(::fieldsByOperator)
        written.forEach { operators ->
            UPDATE_OPERATORS.containsAll(operators.keys).assert().describedAs("$operators").isTrue()
            operators.values.flatten().assert().containsExactlyInAnyOrderElementsOf(ACCESS_FIELDS)
        }
        // Both ways a stamp writes the keys were met: set with a value to scope, unset without one.
        written.map { it["\$unset"].orEmpty() }.assert()
            .containsExactly(emptySet(), setOf("access_key"), emptySet(), setOf("access_key"))
    }

    @Test
    fun `the check of the account's grant names an access field alone`() {
        access.verifyWalkGrant(ORDER.context, listOf(ORDER.name))
        updates.map(::fieldsByOperator).assert().containsExactly(mapOf("\$set" to setOf("access_version")))
    }

    @Test
    fun `no driver call of the main sources rewrites or deletes a document of the log but the stamps`() {
        val sources = mainSources()
        // The scan reads the sources it is about: an empty or another directory would pass it.
        sources.keys.assert().contains(EVENT_LOG, LOG_ACCESS)

        val calls = sources.flatMap { (file, source) -> writeCallsOf(file, source) }
        calls.filterNot { it.isListed() }.assert()
            .describedAs("Driver calls that change or remove documents of the log, or that are not listed here")
            .isEmpty()
        calls.filter { it.writesAccess() }.map { it.text }.assert().containsExactlyInAnyOrderElementsOf(LOG_WRITES)
        // One by one: a second command of a listed name, or handed on by a listed helper, is a new one too.
        calls.filter { it.isCommand }.map { it.key }.assert().containsExactlyInAnyOrderElementsOf(COMMANDS)
        (OTHER_COLLECTIONS - calls.map { it.key }.toSet()).assert()
            .describedAs("Listed calls the main sources no longer make")
            .isEmpty()
    }

    @Test
    fun `the scan reports a call that rewrites or deletes documents of the log, however it is written`() {
        listOf(
            "log.deleteOne(filter)",
            "log.deleteMany(filter)",
            "log.replaceOne(filter, doc)",
            "log.findOneAndUpdate(filter, update)",
            "log.findOneAndReplace(filter, doc)",
            "log.findOneAndDelete(filter)",
            "log.drop()",
            "log.updateOne(filter, Updates.set(\"events\", emptyList<Any>()))",
            // The calls of a stamp, but with another update than its own.
            "log.updateMany(stampFilter(stamp), Updates.set(\"events\", emptyList<Any>()))",
            "log.bulkWrite(listOf(DeleteManyModel<Document>(filter)), BulkWriteOptions().ordered(false))",
            "val updates = group.map { UpdateManyModel<Document>(stampFilter(it), Updates.unset(\"events\")) }",
            "collections.unensuredLogOf(aggregate).updateOne(Filters.eq(ID, id), Updates.set(ACCESS_VERSION, null))",
            "collections.of(type)\n    .log\n    .deleteMany(filter)",
            "log.withWriteConcern(WriteConcern.MAJORITY).deleteMany(filter)",
            "log?.deleteMany(filter)",
            "log.run { deleteMany(filter) }",
            "filters.forEach(log::deleteMany)",
            "collections.of(type).log.let { it.deleteMany(filter) }",
            "val target = collections.of(type).log; target.deleteMany(filter)",
            "log.renameCollection(ns)",
            // Nothing in the log's sources deletes, replaces or drops, whichever collection it names.
            "walks.deleteOne(filter)",
            "counters.drop()",
            // A comment mark within a literal hides nothing after it.
            "val site = \"mongodb://wow\"; log.deleteMany(filter)",
        ).forEach { source ->
            violationsOf(LOG_ACCESS, source).assert().describedAs(source).isNotEmpty()
        }
        // The text of a stamp is one in its own file alone.
        violationsOf(EVENT_LOG, LOG_WRITES.first()).assert().hasSize(1)
    }

    @Test
    fun `the scan reports a call outside the log's sources, whatever its receiver is called`() {
        listOf(
            "query/MongoSnapshotQueryBackend.kt" to "collection.deleteMany(filter)",
            "query/MongoQueries.kt" to "builds.getCollection(collection(type)).deleteMany(filter)",
            EVENT_QUERIES to "collections.of(type).log.updateMany(filter, update)",
            EVENT_QUERIES to "collections.of(type).appends.deleteOne(filter)",
            EVENT_QUERIES to "collections.unensuredLogOf(type.name).drop()",
            EVENT_QUERIES to "collections.of(type).log.run { deleteMany(filter) }",
            EVENT_QUERIES to "collections.of(type).log.let { it.deleteMany(filter) }",
            EVENT_QUERIES to "val target = collections.of(type).log; target.deleteMany(filter)",
            EVENT_QUERIES to "database.getCollection(\"wow_log__shop__order\").deleteMany(filter)",
            EVENT_QUERIES to "client.bulkWrite(models)",
            // A receiver is listed for its own file, and for its own methods.
            EVENT_QUERIES to "ledger.deleteOne(filter)",
            FAILURE_LEDGER to "ledger.deleteMany(filter)",
            FAILURE_LEDGER to "entries.deleteOne(filter)",
        ).forEach { (file, source) ->
            violationsOf(file, source).assert().describedAs("$file: $source").hasSize(1)
        }
    }

    @Test
    fun `the scan reports a command that is not listed, or that it cannot read`() {
        listOf(
            "database.runCommand(Document(\"delete\", logNameOf(type)).append(\"deletes\", all))",
            "database.runCommand(Document(\"update\", name).append(\"updates\", all))",
            "database.runCommand(BsonDocument(\"findAndModify\", name).append(\"remove\", yes))",
            "database.runCommand(session, Document(\"delete\", name).append(\"deletes\", all))",
            "database.runCommand(unknownCommand)",
            "database.runCommand(Document.parse(json))",
            "commands.map(database::runCommand)",
            // The document alone, which a listed helper could hand on.
            "return Document(\"delete\", collection).append(\"deletes\", all)",
        ).forEach { source ->
            listOf(LOG_ACCESS, EVENT_QUERIES, SHARDING, INDEX_BUILD).forEach { file ->
                violationsOf(file, source).assert().describedAs("$file: $source").isNotEmpty()
            }
        }
        // What the helper runs is read where the helper is called; it is listed for its own file alone.
        violationsOf(SHARDING, "tryCommand(admin, database, Document(\"delete\", namespace))").assert().isNotEmpty()
        violationsOf(SHARDING, "tryCommand(admin, database, command)").assert().hasSize(1)
        violationsOf(EVENT_QUERIES, "admin.runCommand(command)").assert().hasSize(1)
        violationsOf(EVENT_QUERIES, "database.runCommand(createIndexes())").assert().hasSize(1)
    }

    @Test
    fun `the scan reports a pipeline that stores its result in a collection`() {
        listOf(
            "log.aggregate(listOf(Aggregates.merge(name))).toCollection()",
            "log.aggregate(listOf(Aggregates.out(name))).toCollection()",
            "log.aggregate(pipeline).toCollection()",
            "log.aggregate(listOf(Aggregates.merge(name))).first()",
            "import com.mongodb.client.model.Aggregates.merge",
            "log.aggregate(listOf(Document(\"\\\$merge\", name)))",
            "log.aggregate(listOf(Document(\"\\\$out\", name)))",
            "log.aggregate(listOf(Document.parse(\"\"\"{\"\${'\$'}out\": \"wow_log__shop__order\"}\"\"\")))",
            "log.mapReduce(map, reduce).collectionName(name).first()",
        ).forEach { source ->
            listOf(LOG_ACCESS, EVENT_QUERIES).forEach { file ->
                violationsOf(file, source).assert().describedAs("$file: $source").isNotEmpty()
            }
        }
    }

    @Test
    fun `the scan passes the stamps, the listed collections and what is no driver call`() {
        val passed = LOG_WRITES + listOf(
            "walks.updateOne(filter, Updates.set(ACCESS_WALK, documentOf(after)))",
            "import com.mongodb.client.model.DeleteManyModel",
            "val rest = batch.drop(1).map { it.log }",
            "val all = found.toCollection(ArrayList())",
            "val latest = Document(\"\\\$mergeObjects\", listOf(first, second))",
            "val advice = \"Restore it, or drop the unused collection.\"",
            "// log.deleteMany(filter)",
            "/* log.drop() /* nested */ log.deleteMany(filter) */ val read = log.find(filter)",
        )
        passed.forEach { source ->
            violationsOf(LOG_ACCESS, source).assert().describedAs(source).isEmpty()
        }
        listOf(
            FAILURE_LEDGER to "ledger.deleteOne(filter)",
            SHARDING to "admin.runCommand(Document(\"shardCollection\", namespace).append(\"key\", key))",
            SHARDING to "private fun tryCommand(admin: MongoDatabase, command: Document) = admin.runCommand(command)",
            SHARDING to "tryCommand(admin, database, Document(\"split\", namespace).append(\"middle\", bound))",
            INDEX_BUILD to "database.runCommand(\n    Document(\"listIndexes\", collection)\n)",
        ).forEach { (file, source) ->
            violationsOf(file, source).assert().describedAs("$file: $source").isEmpty()
        }
    }

    private fun stamp(attributes: Map<String, Any?>) =
        AccessStamp(ORDER.ref("t1", "ord-1"), attributes, asOf = 4, epoch = 2, from = 1, until = 4)

    /** The fields [update] writes, by the operator that writes them. */
    private fun fieldsByOperator(update: Bson): Map<String, Set<String>> =
        update.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())
            .mapValues { (_, fields) -> (fields as BsonDocument).keys }

    /** Every Kotlin main source of this module by its path, the module's own package left out of it, in order. */
    private fun mainSources(): Map<String, String> {
        val root = Path.of("src/main/kotlin").toFile()
        root.isDirectory.assert().describedAs("$root, from ${Path.of("").toAbsolutePath()}").isTrue()
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).invariantSeparatorsPath.removePrefix(PACKAGE) to it.readText() }
            .toSortedMap()
    }

    private fun violationsOf(file: String, source: String): List<WriteCall> =
        writeCallsOf(file, source).filterNot { it.isListed() }

    /**
     * Every driver call of [source] that changes or removes documents or runs a command, every model of one a bulk
     * write carries, and every stage or command document that writes by its name.
     */
    private fun writeCallsOf(file: String, source: String): List<WriteCall> {
        val code = KotlinSource(source).withoutComments()
        return callsOf(file, code.replace(IMPORT, "")) +
            NAMED_WRITE.findAll(code).map { WriteCall(file, receiver = "", method = it.value, arguments = "") }
    }

    private fun callsOf(file: String, code: String): List<WriteCall> = WRITE_CALL.findAll(code)
        .filter { it.groups[ACCESSOR] != null || it.groups[OPENING] != null }
        .map { call ->
            val arguments = call.groups[OPENING]?.takeIf { it.value == "(" }
                ?.let { code.substring(it.range.first, closingOf(code, it.range.first)) }.orEmpty()
            WriteCall(
                file = file,
                receiver = if (call.groups[ACCESSOR] == null) "" else receiverOf(code, call.range.first),
                method = checkNotNull(call.groups[METHOD]).value,
                arguments = arguments.replace(SPACES, " "),
            )
        }.toList()

    /** The expression that ends at [end], read backwards over its names, dots and calls, without the space in it. */
    private fun receiverOf(code: String, end: Int): String {
        var at = end
        while (at > 0) {
            val char = code[at - 1]
            at = when {
                char == ')' -> openingOf(code, at - 1)
                char.isLetterOrDigit() || char in "_.?!" -> at - 1
                // A chain broken over lines goes on before the space.
                char.isWhitespace() && code[at] in ".?" -> code.substring(0, at).trimEnd().length
                else -> break
            }
        }
        return code.substring(at, end).replace(SPACES, "")
    }

    /** Where the parenthesis that [close] ends opens. */
    private fun openingOf(code: String, close: Int): Int {
        var depth = 0
        for (at in close downTo 0) {
            if (code[at] == ')') depth++
            if (code[at] == '(' && --depth == 0) return at
        }
        return 0
    }

    /** Where the parenthesis that opens at [open] has closed. */
    private fun closingOf(code: String, open: Int): Int {
        var depth = 0
        for (at in open until code.length) {
            if (code[at] == '(') depth++
            if (code[at] == ')' && --depth == 0) return at + 1
        }
        return code.length
    }

    /**
     * A call of [file] that changes or removes documents, or may, as it is written. It has no [receiver] when it names
     * none, as within `run { }`; nor has a model, a stage or a command's document.
     */
    private data class WriteCall(val file: String, val receiver: String, val method: String, val arguments: String) {
        private val called: String get() = if (receiver.isEmpty()) method else "$receiver.$method"

        /** Whether it runs a command, whose name says what it does, not the call. */
        val isCommand: Boolean get() = method in COMMAND_CALLS

        /** The whole call, which a write of the log is listed by. */
        val text: String get() = "$called$arguments"

        /**
         * What every other call is listed by: its file, and the call without its arguments. Of a command, the method
         * and the command's name, or the arguments as they are written when they do not spell it.
         */
        val key: String get() = if (isCommand) {
            "$file: $method" + (COMMAND_NAME.find(arguments)?.let { " ${it.groupValues[1]}" } ?: arguments)
        } else {
            "$file: $called"
        }

        /** Whether it is one of [LOG_WRITES], in the file that makes them. */
        fun writesAccess(): Boolean = file == LOG_ACCESS && text in LOG_WRITES

        fun isListed(): Boolean = writesAccess() || key in OTHER_COLLECTIONS || key in COMMANDS
    }

    /** Kotlin source text, read once to take its comments out and leave its literals as they are written. */
    private class KotlinSource(private val source: String) {
        private val kept = StringBuilder(source.length)
        private var at = 0

        fun withoutComments(): String {
            code(template = false)
            return kept.toString()
        }

        /** Reads code to the end of the source, or to the brace that ends the [template] it is the expression of. */
        private fun code(template: Boolean) {
            var depth = 0
            while (at < source.length && (depth >= 0 || !template)) {
                when {
                    next("//") -> at = source.indexOf('\n', at).takeIf { it >= 0 } ?: source.length
                    next("/*") -> blockComment()
                    next(RAW_QUOTE) -> literal(RAW_QUOTE)
                    next("\"") -> literal("\"")
                    next("'") -> literal("'")
                    else -> {
                        if (next("{")) depth++
                        if (next("}")) depth--
                        keep(1)
                    }
                }
            }
        }

        private fun literal(quote: String) {
            keep(quote.length)
            while (at < source.length && !closes(quote)) {
                when {
                    quote != RAW_QUOTE && next("\\") -> keep(2)
                    quote != "'" && next("\${") -> {
                        keep(2)
                        code(template = true)
                    }

                    else -> keep(1)
                }
            }
            keep(quote.length)
        }

        /** Whether [quote] ends its literal here: a raw one ends at the last three of the quotes in a row. */
        private fun closes(quote: String): Boolean = next(quote) && !(quote == RAW_QUOTE && next("$RAW_QUOTE\""))

        /** Passes over a block comment and those nested in it, leaving one space. */
        private fun blockComment() {
            var depth = 0
            do {
                val opens = next("/*")
                val ends = next("*/")
                if (opens) depth++
                if (ends) depth--
                at += if (opens || ends) 2 else 1
            } while (depth > 0 && at < source.length)
            kept.append(' ')
        }

        private fun next(text: String): Boolean = source.startsWith(text, at)

        private fun keep(count: Int) {
            val end = minOf(at + count, source.length)
            kept.append(source, at, end)
            at = end
        }
    }

    private companion object {
        val ORDER = AggregateType("shop", "order")
        const val PARTITIONS = 4
        const val PACKAGE = "me/ahoo/wow/mongo/"
        const val EVENT_LOG = "log/MongoEventLog.kt"
        const val LOG_ACCESS = "log/MongoLogAccess.kt"
        const val EVENT_QUERIES = "query/MongoEventQueryStorage.kt"
        const val FAILURE_LEDGER = "ledger/MongoFailureLedger.kt"
        const val INDEX_BUILD = "query/MongoIndexBuild.kt"
        const val SHARDING = "MongoSharding.kt"

        val UPDATE_OPERATORS = setOf("\$set", "\$unset")

        /** The fields that say who may see a stream now, the only ones written after its insert. */
        val ACCESS_FIELDS = listOf("access", "access_key", "access_version", "access_as_of_epoch")

        /**
         * The writes over log documents, all of [LOG_ACCESS]: a stamp, a page's stamps and the update each of them is,
         * and the check of the account's grant, whose filter no document of a log matches.
         */
        val LOG_WRITES = listOf(
            "log.updateMany(stampFilter(stamp), stamped(stamp))",
            "log.bulkWrite(updates, BulkWriteOptions().ordered(false))",
            "UpdateManyModel(stampFilter(it), stamped(it))",
            "collections.unensuredLogOf(aggregate)" +
                ".updateOne(Filters.eq(ID, GRANT_PROBE), Updates.set(ACCESS_VERSION, null))",
        )

        /**
         * Every other write of the main sources, none on a log: those of the log's own claims, counters and walks, then
         * those of the other stores.
         */
        val OTHER_COLLECTIONS = setOf(
            "log/MongoCreationClaims.kt: claims.findOneAndUpdate",
            "log/MongoLogPartitions.kt: counters.updateOne",
            "$LOG_ACCESS: walks.updateOne",
            "log/MongoSequencer.kt: counters.updateOne",
            "log/MongoSequencer.kt: deadline.of(counters).findOneAndUpdate",
            "$FAILURE_LEDGER: ledger.deleteOne",
            "$FAILURE_LEDGER: ledger.updateOne",
            "reservation/MongoReservationStore.kt: reservations.deleteOne",
            "reservation/MongoReservationStore.kt: reservations.updateOne",
            "snapshot/MongoSnapshotRebuilds.kt: snapshots.deleteOne",
            "snapshot/MongoSnapshotRebuilds.kt: snapshots.updateOne",
            "snapshot/MongoSnapshotStore.kt: UpdateOneModel",
            "snapshot/MongoSnapshotStore.kt: snapshots.bulkWrite",
            "snapshot/MongoSnapshotStore.kt: snapshots.updateOne",
            "snapshot/MongoSnapshotTables.kt: tables.findOneAndUpdate",
            "snapshot/MongoSnapshotTables.kt: tables.updateOne",
            "snapshot/MongoSnapshotWrites.kt: snapshots.updateOne",
            "subscription/MongoCheckpointStore.kt: UpdateOneModel",
            "subscription/MongoCheckpointStore.kt: checkpoints.bulkWrite",
            "subscription/MongoCheckpointStore.kt: saves.bulkWrite",
            "subscription/MongoLeaseStore.kt: deadline.of(leases).findOneAndUpdate",
            "subscription/MongoLeaseStore.kt: deadline.of(leases).updateMany",
            "subscription/MongoLeaseStore.kt: deadline.of(members).updateOne",
            "subscription/MongoLeaseStore.kt: leases.updateOne",
            "subscription/MongoLeaseStore.kt: members.deleteOne",
            "subscription/MongoLeaseStore.kt: timed.deleteMany",
            "timer/MongoTimerStore.kt: UpdateOneModel",
            "timer/MongoTimerStore.kt: collection.timers.bulkWrite",
            "timer/MongoTimerStore.kt: collectionOf(owner.type).timers.updateMany",
            "timer/MongoTimerStore.kt: collectionOf(owner.type).timers.updateOne",
            "timer/MongoTimerStore.kt: timers.updateOne",
        )

        /**
         * Every command of the main sources: they read the server, build an index, or place the chunks of a sharded
         * collection. Two sites run what a helper gives them: `createIndexes()` builds the one it is named after, and
         * `tryCommand` is listed by the command of each of its callers.
         */
        val COMMANDS = listOf(
            "MongoServerVersion.kt: runCommand buildInfo",
            "$SHARDING: runCommand hello",
            "$SHARDING: runCommand listShards",
            "$SHARDING: runCommand shardCollection",
            "$SHARDING: runCommand(command)",
            "$SHARDING: tryCommand moveChunk",
            "$SHARDING: tryCommand split",
            "MongoStoreProvider.kt: runCommand ping",
            "MongoTopology.kt: runCommand hello",
            "$INDEX_BUILD: runCommand killOp",
            "$INDEX_BUILD: runCommand listIndexes",
            "$INDEX_BUILD: runCommand(createIndexes())",
            "query/MongoQueryIndexManagement.kt: runCommand hello",
            "query/MongoQueryIndexManagement.kt: runCommand listIndexes",
            "reservation/MongoReservationStore.kt: runCommand hello",
            "snapshot/MongoSnapshotTables.kt: runCommand hello",
            "subscription/MongoCheckpointStore.kt: runCommand hello",
        )

        const val RAW_QUOTE = "\"\"\""

        /** The groups of [WRITE_CALL]: how the receiver is accessed, the method or model, and what opens the call. */
        const val ACCESSOR = 1
        const val METHOD = 2
        const val OPENING = 3

        /**
         * A call by its receiver, by an implicit one or by reference. A `drop` of a number is a list's, one of
         * `toCollection` with an argument is Kotlin's, and a name after `fun` is a declaration.
         */
        val WRITE_CALL = Regex(
            """(\??\.\s*|::\s*)?(?<!\bfun )\b(updateOne|updateMany|replaceOne|deleteOne|deleteMany|""" +
                """findOneAndUpdate|findOneAndReplace|findOneAndDelete|bulkWrite|renameCollection|mapReduce|""" +
                """runCommand|tryCommand|drop(?!\(\d)|toCollection(?!\(\s*[^\s)])|""" +
                """(?:UpdateOne|UpdateMany|ReplaceOne|DeleteOne|DeleteMany)Model)\b(?:<[^>]*>)?\s*([({])?""",
        )

        /** The methods of [WRITE_CALL] that run a command: the driver's, and the helper of [SHARDING] over it. */
        val COMMAND_CALLS = setOf("runCommand", "tryCommand")

        /** The name of the command that the arguments of one of [COMMAND_CALLS] spell, after what they pass by name. */
        val COMMAND_NAME = Regex("""^\(\s*(?:\w+, )*(?:Bson)?Document\("(\w+)"""")

        /**
         * What writes by a name the server reads: the stages that store a pipeline's result, by their builder or in a
         * document, and the document of a command that changes or removes documents, whoever runs it.
         */
        val NAMED_WRITE = Regex(
            """\bAggregates\s*(?:\.|::)\s*(?:merge|out)\b|(?:\\?\$|\$\{'\$'})(?:merge|out)\b|""" +
                """\b(?:Bson)?Document\(\s*"(?:delete|update|findAndModify|findandmodify|bulkWrite|mapReduce|""" +
                """drop|dropDatabase|renameCollection|collMod|convertToCapped|applyOps)\b""",
        )
        val IMPORT = Regex("""(?m)^import .*$""")
        val SPACES = Regex("""\s+""")
    }
}
