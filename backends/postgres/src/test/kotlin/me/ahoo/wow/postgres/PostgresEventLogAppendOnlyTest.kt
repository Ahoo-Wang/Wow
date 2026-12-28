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

package me.ahoo.wow.postgres

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.BitSet

/**
 * No code rewrites or deletes a row of the log but its access columns (documentation/designs/principles.md, article 1):
 * - the two statements that stamp the access attributes assign `access`, `access_version` and `access_as_of_epoch`, and
 *   no other column, on the log table of their aggregate type;
 * - every statement in the main sources that changes or removes rows is one of those two, or is listed here with the
 *   table it writes, which is not a log's;
 * - every other literal that holds a word of such a statement, or of one that alters or drops what holds the rows, is
 *   listed here by its text: the few statements over the schema, and the messages that only speak of one.
 *
 * A new one fails until it is listed, and so does a listed one that is gone.
 *
 * The scan reads the SQL as the sources spell it: joined over `+` and `append`, without comments, in either case. What
 * it cannot read as a statement it reports, so it never passes over one.
 */
class PostgresEventLogAppendOnlyTest {
    @Test
    fun `the stamps assign the access columns alone, on the log table of their aggregate type`() {
        val orders = PostgresEventLogTables("shop").aggregate("order")
        listOf(orders.stamp, orders.stampRows).forEach { sql ->
            sql.assert().startsWith("UPDATE ${orders.log} ")
            LOG_TABLE_NAME.findAll(sql).map { it.value }.toList().assert().containsExactly(orders.base)
            ROW_REMOVAL.containsMatchIn(sql).assert().describedAs(sql).isFalse()
            assignedColumns(sql.substringAfter(" SET ")).assert().describedAs(sql)
                .containsExactlyInAnyOrderElementsOf(ACCESS_COLUMNS)
        }
    }

    @Test
    fun `no statement of the main sources rewrites or deletes a row of the log but the two stamps`() {
        val sources = mainSources()
        // The scan reads the sources it is about: an empty or another directory would pass it.
        sources.keys.assert().contains(LOG_TABLES, "PostgresLogAccess.kt")

        val writes = sources.flatMap { (file, source) -> writesOf(file, source) }
        writes.filterNot { it.stamps() || it.key in OTHER_TABLES }.assert()
            .describedAs("Statements that change or remove rows of the log, or of a table not listed here")
            .isEmpty()
        writes.filter { it.stamps() }.map { it.declaration }.assert().containsExactlyInAnyOrder("stamp", "stampRows")
        (OTHER_TABLES - writes.map { it.key }.toSet()).assert()
            .describedAs("Listed statements the main sources no longer hold")
            .isEmpty()
        OTHER_TEXTS.filterNot { (file, text) -> text in sqlOf(sources[file].orEmpty()) }.assert()
            .describedAs("Listed texts the main sources no longer hold")
            .isEmpty()
    }

    @Test
    fun `the scan reports a statement that rewrites or deletes rows of the log, however it is spelled`() {
        listOf(
            "val bad = \"DELETE FROM \$log WHERE aggregate_id = ?\"",
            "val bad = \"UPDATE \$log SET events = ?::jsonb WHERE aggregate_id = ?\"",
            "val bad = \"TRUNCATE TABLE \$log\"",
            "val bad = \"UPDATE \$log SET access = ?::jsonb, scope = ?::jsonb WHERE aggregate_id = ?\"",
            // In the name of a stamp, but over another column than its own.
            "val stamp = \"UPDATE \$log SET access = ?::jsonb, scope = ?::jsonb WHERE aggregate_id = ?\"",
            "val stampRows = \"UPDATE \$log AS l SET access = s.access, access_version = s.as_of, \" +\n" +
                "    \"access_as_of_epoch = s.epoch, events = s.events FROM unnest(?::text[]) AS s(access)\"",
            // The access columns, but in a statement of another name.
            "val bad = \"$STAMP\"",
            "val bad = \"MERGE INTO \$log AS l USING \$input AS i ON l.version = i.version WHEN MATCHED THEN DELETE\"",
            "val bad = \"DROP TABLE IF EXISTS \$log\"",
            "val bad = \"INSERT INTO \$log (version) VALUES (?) \" +\n" +
                "    \"ON CONFLICT (tenant_id, request_id) DO UPDATE SET events = excluded.events\"",
            "val bad = \"delete from \${table.log} where version = 1\"",
            "val bad = \"UPDATE \\\"wow_log__shop__order\\\" SET version = 2\"",
            "val bad = \"\"\"\n    DELETE\n    FROM \$log\n    WHERE version = 1\n\"\"\".trimIndent()",
            "val bad = \"DELETE FROM \" + table.log + \" WHERE version = 1\"",
            "val bad = \"DELETE FROM \" + logOf(type) + \" WHERE version = 1\"",
            "append(\"WITH x AS (SELECT 1)\\nDELETE FROM \").append(table.log).append(\" WHERE version = 1\")",
            // What is no statement the scan knows is reported too, never passed over.
            "val bad = \"DELETE /* all */ FROM \$log\"",
            // A comment mark within a literal hides nothing after it.
            "val site = \"https://wow\"; val bad = \"DELETE FROM \$log\"",
        ).forEach { source ->
            violationsOf(LOG_TABLES, source).assert().describedAs(source).isNotEmpty()
        }
        // A table is listed for its own file: a log's is none of any other file's.
        violationsOf("ledger/PostgresFailureLedgerTables.kt", "val bad = \"DELETE FROM \$log\"").assert().hasSize(1)
        violationsOf("PostgresLogAccess.kt", "val stamp = \"$STAMP\"").assert().hasSize(1)
    }

    @Test
    fun `the scan reports a statement that alters or drops what holds the rows of the log`() {
        listOf(
            "val bad = \"ALTER TABLE \$log DROP COLUMN events\"",
            "val bad = \"ALTER TABLE \$log ALTER COLUMN events TYPE jsonb USING '[]'::jsonb\"",
            "val bad = \"alter table \$log rename to spare\"",
            "val bad = \"DROP SCHEMA public CASCADE\"",
            "val bad = \"DROP INDEX \$requestKey\"",
            "append(\"ALTER TABLE \").append(table.log).append(\" DROP COLUMN events\")",
        ).forEach { source ->
            violationsOf(LOG_TABLES, source).assert().describedAs(source).isNotEmpty()
        }
        // A listed text is one in its own file alone, and whole: over another table, or with more after it, it is none.
        val unlogged = "\"Make it one: ALTER TABLE \$TABLE SET UNLOGGED\""
        violationsOf(DATABASE_LIFE, unlogged).assert().isEmpty()
        violationsOf(LOG_TABLES, unlogged).assert().hasSize(1)
        violationsOf(DATABASE_LIFE, unlogged.replace("\$TABLE", "\$log")).assert().hasSize(1)
        violationsOf(DATABASE_LIFE, unlogged.replace("UNLOGGED", "UNLOGGED, DROP COLUMN life")).assert().hasSize(2)
    }

    @Test
    fun `the scan reports a word of a write in a literal, in either case, where it reads no statement`() {
        listOf(
            "val bad = \"delete from %s where version = 1\".format(log)",
            "val bad = \"update \" + logOf(type) + \" set events = ?\"",
            "val bad = \"delete /* all */ from \$log\"",
            "val bad = \"\${if (all) \"truncate\" else \"analyze\"} \$log\"",
            // The verb alone, which is a privilege's name only where a check of the grants takes it.
            "append(\"UPDATE\").append(' ').append(log).append(\" SET events = ?\")",
            "val bad = listOf(\"UPDATE\", log, \"SET events = ?\").joinToString(\" \")",
            "val lacking = lackingPrivileges(connection, \"SELECT\"); val bad = \"UPDATE\" + rest",
            "val bad = \"SELECT format('%s %I SET events = NULL', 'UPDATE', ?)\"",
        ).forEach { source ->
            violationsOf(LOG_TABLES, source).assert().describedAs(source).isNotEmpty()
        }
    }

    @Test
    fun `the scan passes the stamps, the listed tables and what only names a write`() {
        listOf(
            "val stamp = \"$STAMP\"",
            "val bump = \"UPDATE \$partitions SET sequence = sequence + 1\"",
            "append(\"    UPDATE \").append(partitions).append(\" SET sequence = sequence + 1\\n\")",
            "val locked = \"SELECT partition FROM \$partitions ORDER BY partition FOR UPDATE\\n\"",
            "val granted = \"SELECT has_column_privilege(r, 'access', 'UPDATE')\"",
            "val counted = \"SELECT has_column_privilege(to_regclass(?), 'sequence', 'UPDATE')\"",
            "val lacking = lackingPrivileges(connection, \"UPDATE\", \"SELECT\")",
            "val remedy = \"Grant the store's account UPDATE on \$table.\"",
            // A name of the code is no SQL, in a template neither.
            "prepareStatement(tables.update(diff)).use { update -> update.executeUpdate() }",
            "val delete = tables.delete; val rest = \"SELECT \${path.segments.drop(1)} FROM \$log\"",
            "// \"DELETE FROM \$log\"",
            "/* \"TRUNCATE \$log\" /* nested */ \"DELETE FROM \$log\" */ val read = \"SELECT 1 FROM \$log\"",
        ).forEach { source ->
            violationsOf(LOG_TABLES, source).assert().describedAs(source).isEmpty()
        }
    }

    /** Every Kotlin main source of this module by its path, the module's own package left out of it, in order. */
    private fun mainSources(): Map<String, String> {
        val root = Path.of("src/main/kotlin").toFile()
        root.isDirectory.assert().describedAs("$root, from ${Path.of("").toAbsolutePath()}").isTrue()
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).invariantSeparatorsPath.removePrefix(PACKAGE) to it.readText() }
            .toSortedMap()
    }

    private fun violationsOf(file: String, source: String): List<RowWrite> =
        writesOf(file, source).filterNot { it.stamps() || it.key in OTHER_TABLES }

    /**
     * The statements of [source] that change or remove rows, then every other word of a write, but where it is known to
     * be no statement or stands in a text listed for [file].
     */
    private fun writesOf(file: String, source: String): List<RowWrite> {
        val sql = sqlOf(source)
        val statements = ROW_WRITES.flatMap { (verb, statement) ->
            statement.findAll(sql).map { Statement(verb, it.groupValues[1], it.range) }
        } + upsertsOf(sql)
        val texts = OTHER_TEXTS.filter { it.first == file }.map { Regex.fromLiteral(it.second) }
        val known = statements.map { it.range } +
            (texts + NO_STATEMENT).flatMap { text -> text.findAll(sql).map { it.range } }
        val unread = WRITE_WORD.findAll(sql)
            .filter { word -> known.none { word.range.first in it } }
            .map { Statement("UNREAD", sql.substring(it.range.first).substringBefore('"'), it.range) }
        return (statements + unread).map { statement ->
            RowWrite(
                file = file,
                verb = statement.verb,
                table = statement.table.trim('"', '\\').replace(SIMPLE_TEMPLATE) { "\$${it.groupValues[1]}" },
                declaration = DECLARATION.findAll(sql.substring(0, statement.range.first)).lastOrNull()
                    ?.groupValues?.get(1).orEmpty(),
                assigned = assignedColumns(sql.substring(statement.range.last + 1)),
            )
        }
    }

    /** Each `ON CONFLICT ... DO UPDATE`, which writes over rows of the table the insert before it names. */
    private fun upsertsOf(sql: String): List<Statement> = CONFLICT_UPDATE.findAll(sql).map { update ->
        val insert = INSERT.findAll(sql.substring(0, update.range.first)).lastOrNull()
        Statement("UPSERT", insert?.groupValues?.get(1).orEmpty(), update.range)
    }.toList()

    /** [source] without its comments, a statement written over several literals or `append`s joined to one. */
    private fun sqlOf(source: String): String = KotlinSource(source).sql()
        .replace(ESCAPED_SPACE, " ")
        .replace(JOINED_NAME) { joined -> "\${${joined.groupValues.drop(1).first { it.isNotEmpty() }}}" }
        .replace(JOINED_LITERALS, "")

    /** The columns the assignments that [text] starts with write, up to the clause or the literal's end after them. */
    private fun assignedColumns(text: String): List<String> {
        var assignments = text.substringBefore('"')
        while (PARENTHESES.containsMatchIn(assignments)) {
            assignments = assignments.replace(PARENTHESES, "")
        }
        return assignments.split(NEXT_CLAUSE).first().split(',').map { it.substringBefore('=').trim() }
    }

    /**
     * A statement as [writesOf] finds it: where it stands in the joined SQL, and the table as it is spelled there; of
     * one it cannot read, the text from its word on.
     */
    private class Statement(val verb: String, val table: String, val range: IntRange)

    /** A statement of [file], in the declaration it is written in, and the columns it assigns when it is an update. */
    private data class RowWrite(
        val file: String,
        val verb: String,
        val table: String,
        val declaration: String,
        val assigned: List<String>,
    ) {
        /** What the list of the other tables names it by. */
        val key: String get() = "$file: $verb $table"

        /** Whether it is one of the two statements that stamp the access columns, and writes those alone. */
        fun stamps(): Boolean = key == "$LOG_TABLES: UPDATE \$log" && declaration in STAMPS &&
            assigned.sorted() == ACCESS_COLUMNS
    }

    /** Kotlin source text, read once to take its comments out and to tell the text of its literals from its code. */
    private class KotlinSource(private val source: String) {
        private val kept = StringBuilder(source.length)

        /** Which characters of [kept] are the text of a literal: the code of a template within it is not. */
        private val quoted = BitSet(source.length)
        private var at = 0

        /**
         * The source without its comments, its literals as they are written. A [WRITE_WORD] that is a name of the code,
         * such as `update` or `drop`, gets an underscore: it is no SQL. In upper case it stays, and is reported.
         */
        fun sql(): String {
            code(template = false)
            return WRITE_WORD.replace(kept) { word ->
                val isName = !quoted[word.range.first] && word.value != word.value.uppercase()
                if (isName) "${word.value}_" else word.value
            }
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
                    quote != RAW_QUOTE && next("\\") -> keep(2, text = true)
                    quote != "'" && next("\${") -> {
                        keep(2)
                        code(template = true)
                    }

                    else -> keep(1, text = true)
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

        private fun keep(count: Int, text: Boolean = false) {
            val end = minOf(at + count, source.length)
            quoted.set(kept.length, kept.length + end - at, text)
            kept.append(source, at, end)
            at = end
        }
    }

    private companion object {
        const val PACKAGE = "me/ahoo/wow/postgres/"
        const val LOG_TABLES = "PostgresEventLogTables.kt"
        const val DATABASE_LIFE = "subscription/PostgresDatabaseLife.kt"
        const val QUERY_INDEXES = "query/PostgresQueryIndexes.kt"

        /** The columns that say who may see a stream now, the only ones written after its append. */
        val ACCESS_COLUMNS = listOf("access", "access_as_of_epoch", "access_version")

        /** The declarations of [LOG_TABLES] whose statements write them. */
        val STAMPS = setOf("stamp", "stampRows")
        const val STAMP = "UPDATE \$log SET access = ?::jsonb, access_version = ?, access_as_of_epoch = ? " +
            "WHERE aggregate_id = ? AND tenant_id = ?"

        /** Every other statement that changes or removes rows: its file, and the table it writes, none a log's. */
        val OTHER_TABLES = setOf(
            "PostgresAccessWalks.kt: UPDATE \${PostgresEventLogTables.REGISTRY}",
            "$LOG_TABLES: UPDATE \$partitions",
            "ledger/PostgresFailureLedgerTables.kt: DELETE \$table",
            "ledger/PostgresFailureLedgerTables.kt: UPDATE \$table",
            "reservation/PostgresReservationTables.kt: DELETE \$table",
            "reservation/PostgresReservationTables.kt: UPDATE \$table",
            "snapshot/PostgresSnapshotRebuilds.kt: DELETE \$table",
            "snapshot/PostgresSnapshotRebuilds.kt: UPDATE \$table",
            "snapshot/PostgresSnapshotTables.kt: UPDATE \$TABLES",
            "snapshot/PostgresSnapshotTables.kt: UPDATE \$snapshot",
            "snapshot/PostgresSnapshotTables.kt: UPSERT \$snapshot",
            "subscription/PostgresCheckpointStore.kt: UPDATE \$TABLE",
            "subscription/PostgresLeaseStatements.kt: DELETE \$MEMBERS_TABLE",
            "subscription/PostgresLeaseStatements.kt: UPDATE \$LEASES",
            "subscription/PostgresLeaseStatements.kt: UPSERT \$LEASES",
            "subscription/PostgresLeaseStatements.kt: UPSERT \$MEMBERS_TABLE",
            "timer/PostgresTimerTables.kt: UPDATE \$table",
            "timer/PostgresTimerTables.kt: UPSERT \$table",
        )

        /**
         * Every other text that holds a [WRITE_WORD], by its file: the statements over the schema and the hints to run
         * one, up to the quote that ends each, then what the messages say in prose. None changes what a log holds.
         */
        val OTHER_TEXTS = listOf(
            "PostgresSchema.kt" to "^\\s*ALTER\\s+TABLE\\s+\$NAME\\s+ADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS\\s+",
            QUERY_INDEXES to "\"DROP INDEX CONCURRENTLY IF EXISTS \${quoteIdentifier(name)}\"",
            QUERY_INDEXES to "\"DROP INDEX CONCURRENTLY IF EXISTS \${quoteIdentifier(index.name)}\"",
            DATABASE_LIFE to "Make it one: ALTER TABLE \$TABLE SET UNLOGGED\"",
            "PostgresConnections.kt" to "with ALTER SYSTEM or on its command line\"",
            "PostgresConnections.kt" to "undo it with ALTER ROLE ALL RESET synchronous_commit\"",
            "PostgresConnections.kt" to "undo it with ALTER DATABASE ... RESET synchronous_commit\"",
            "PostgresConnections.kt" to "undo it with ALTER ROLE ... RESET synchronous_commit\"",
            "PostgresConnections.kt" to "undo it with ALTER ROLE ... IN DATABASE ... RESET synchronous_commit\"",
            "PostgresFormat.kt" to "Drop it, or restore its record with it.",
            "PostgresFormat.kt" to "(do not drop \$TABLE)",
            "PostgresLogAccess.kt" to "This store's account may not update the registry ",
            "PostgresLogAccess.kt" to "This store's account may not update the log table ",
            "PostgresLogCatalog.kt" to "This store's account may not update the partition counters table ",
            "timer/PostgresTimerTables.kt" to ", or drop unused table(s).",
        )

        const val RAW_QUOTE = "\"\"\""

        /** A table as the sources spell it: a template, a quoted name or a plain one, the quotes around it included. */
        const val TABLE = """((?:\\?"|\$\{[^}]*}|[\w.$])+)"""
        val ROW_WRITES = listOf(
            "UPDATE" to sql("""\bUPDATE\s+(?:ONLY\s+)?$TABLE(?:\s+AS)?(?:\s+\w+)?\s+SET\b"""),
            "DELETE" to sql("""\bDELETE\s+FROM\s+(?:ONLY\s+)?$TABLE"""),
            "TRUNCATE" to sql("""\bTRUNCATE\s+(?:TABLE\s+)?(?:ONLY\s+)?$TABLE"""),
            "MERGE" to sql("""\bMERGE\s+INTO\s+(?:ONLY\s+)?$TABLE"""),
        )
        val INSERT = sql("""\bINSERT\s+INTO\s+$TABLE""")
        val CONFLICT_UPDATE = sql("""\bDO\s+UPDATE\b""")

        /** The words of a statement that changes or removes rows, or that alters or drops what holds them. */
        val WRITE_WORD = sql("""\b(?:UPDATE|DELETE|TRUNCATE|MERGE|ALTER|DROP)\b""")

        /** Where such a word is a row lock, the privilege a check asks about, or a refusal's that asks for a grant. */
        val NO_STATEMENT = Regex(
            """\bFOR\s+(?:NO\s+KEY\s+)?UPDATE\b|\bUPDATE on\b|\blackingPrivileges\([\w.,\s"]*"UPDATE"|""" +
                """\bhas_(?:column|table)_privilege\((?:\w+|to_regclass\(\?\)), (?:'\w+', )?'UPDATE'\)""",
        )

        val ROW_REMOVAL = sql("""\b(?:DELETE|TRUNCATE|MERGE|ALTER|DROP|INSERT)\b""")
        val LOG_TABLE_NAME = Regex("""wow_log\w*""")
        val DECLARATION = Regex("""\b(?:val|fun)\s+(\w+)""")
        val SIMPLE_TEMPLATE = Regex("""\$\{(\w+)}""")
        val ESCAPED_SPACE = Regex("""\\[nrt]""")

        /** A name between two literals: `" + name + "`, or `").append(name).append("`. */
        val JOINED_NAME = Regex(""""\s*(?:\+\s*([\w.]+)\s*\+|\)\s*\.append\(([\w.]+)\)\s*\.append\()\s*"""")
        val JOINED_LITERALS = Regex(""""\s*(?:\+|\)\s*(?:\w*\.)?append\()\s*"""")
        val PARENTHESES = Regex("""\([^()]*\)""")
        val NEXT_CLAUSE = sql("""\b(?:FROM|WHERE|RETURNING)\b""")

        fun sql(pattern: String): Regex = Regex(pattern, RegexOption.IGNORE_CASE)
    }
}
