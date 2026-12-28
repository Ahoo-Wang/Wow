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

package me.ahoo.wow.architecture

import me.ahoo.wow.architecture.SourceLexer.balanced
import me.ahoo.wow.architecture.SourceLexer.extractStringLiterals
import me.ahoo.wow.architecture.SourceLexer.skipWhitespace
import me.ahoo.wow.architecture.SourceLexer.statementEnd

/**
 * Storage field and column reachability scanners for PostgreSQL, ClickHouse, MongoDB, Elasticsearch, and `core/spi`,
 * delegated from [KeyAndStorageReachabilityRules.auditStorageFields]. What counts as a use:
 *
 * - **A constant** (MongoDB, Elasticsearch, `core/spi`): the name used as a member of the very object or class that
 *   declares it ([MemberUses]). A sibling object's constant of the same name is neither a use nor an excuse.
 * - **A PostgreSQL column**: its name in a string of the file that defines the table, or of one that refers to the
 *   object that does, never in another table's file alone. DDL and messages (a logger's, an exception's, a
 *   `require`'s) are no use.
 * - **A ClickHouse column**: its name in SQL, JSON or a row's key in the file that defines the schema object or one in
 *   `backends/clickhouse` or `platform/analytics` that refers to that object (or its constant used). Messages and prose
 *   are no use, so that `context` or `format` in a log line excuses nothing.
 *
 * **How far the check for write-only columns goes.** A PostgreSQL column is reported as written and never read when
 * its name stands only in strings that are an `INSERT INTO` with no `SELECT`, `WHERE`, `RETURNING`, `ORDER BY`,
 * `GROUP BY`, `HAVING` or `DO UPDATE`. A string with any of these counts as reading every column it names: an upsert's
 * `DO UPDATE SET` and a statement that inserts and selects are not split into what they write and what they read, and
 * neither is a constant that lists columns for both an insert and a select. ClickHouse columns and the constants of the
 * other stores are checked for being used at all, not for being read.
 */
internal object StorageFieldReachability {
    private val CONST_STRING_DECL = Regex("""\bconst\s+val\s+([A-Z][A-Z0-9_]*)\s*(?::\s*String)?\s*=\s*"([^"]*)"""")
    private val STRING_VAL_DECL = Regex(
        """(?:const\s+)?val\s+([A-Z][A-Z0-9_]*)\s*(?::\s*String)?\s*=\s*(?:${"\"\"\""}(.*?)${"\"\"\""}|"([^"]*)")""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val CREATE_TABLE_BLOCK = Regex(
        """CREATE\s+(?:(?:UNLOGGED|TEMP|TEMPORARY)\s+)?TABLE\s+IF\s+NOT\s+EXISTS\s+([^\s(]+)\s*\((.*?)\)\s*(?:PARTITION|")""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val CONST_COL_NAME_DECL =
        Regex("""\bconst\s+val\s+[A-Z][A-Z0-9_]*\s*(?::\s*String)?\s*=\s*"[a-z][a-z0-9_]*"""")
    private val CREATE_TABLE_HEADER = Regex(
        """\bCREATE\s+(?:(?:UNLOGGED|TEMP|TEMPORARY)\s+)?TABLE\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ALTER_ADD_COLUMN = Regex("""ALTER\s+TABLE[^\n]*ADD\s+COLUMN[^\n]*""", RegexOption.IGNORE_CASE)
    private val PG_COLUMN_LINE = Regex(
        """^([a-z][a-z0-9_]*)\s+(?:BIGINT|INT|INTEGER|TEXT|VARCHAR|BOOLEAN|BOOL|TIMESTAMPTZ|TIMESTAMP|JSONB|BYTEA|SMALLINT|DOUBLE|NUMERIC|UUID)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CLICKHOUSE_COLUMN_DECL = Regex("""\bClickHouseColumn\s*\(\s*(?:"([^"]+)"|([A-Z][A-Z0-9_]*))""")
    private val CLICKHOUSE_COLUMN_CALL = Regex("""\bClickHouseColumn\s*\(""")
    private val TEMPLATE_EXPR = Regex("""\$\{([\w.]+)}|\$([A-Za-z_][A-Za-z0-9_]*)""")
    private val INSERT_ONLY_SQL = Regex("""\bINSERT\s+INTO\b""", RegexOption.IGNORE_CASE)
    private val READ_SQL_SIGNAL = Regex(
        """\b(?:SELECT|WHERE|RETURNING|ORDER\s+BY|GROUP\s+BY|HAVING|DO\s+UPDATE)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** What writes a message: a logger's call, an exception made, `error(...)`; and a `throw`, whole. */
    private val MESSAGE_CALL = Regex(
        """\b(?:logger|log|LOG|LOGGER)\s*\.\s*(?:trace|debug|info|warn|error|log)\b|\berror\b(?=\s*\()|""" +
            """\b\w+(?:Exception|Error)\b(?=\s*\()|\bthrow\b""",
    )

    /** A check whose condition may read a field and whose lambda is its message. */
    private val CHECK_CALL = Regex("""\b(?:require|requireNotNull|check|checkNotNull|checkExecution)\s*\(""")
    private val SQL_KEYWORD = Regex(
        """\b(?:SELECT|INSERT|ALTER|CREATE|FROM|WHERE|PREWHERE|JOIN|HAVING|VALUES|SETTINGS|ENGINE|TTL|LIMIT|""" +
            """(?:ORDER|GROUP|PARTITION|LIMIT)\s+BY|AS|AND|OR|IN|DESC|ASC)\b""",
    )
    private val PROSE = Regex("""(?<![\w`"'.$])[A-Za-z]?[a-z]+ [a-z]+(?![\w`"'(=])""")
    private val ISSUE_REFERENCE = Regex("""#\d+""")

    /** ClickHouse companion row writers that serialize a schema's columns without naming the schema in code. */
    private val CLICKHOUSE_SCHEMA_CO_OWNERS = mapOf("ClickHouseSinkSchema" to setOf("ClickHouseRows"))

    private data class StorageScan(val tables: Int, val scanned: Int, val unused: List<String>)

    fun audit(
        sources: List<MainSource>,
        evolutionReserved: Map<String, String>,
        trackedDefects: Map<String, String>,
    ): KeyAndStorageReachabilityRules.StorageAuditResult {
        val violations = ArrayList<String>()
        violations += allowlistHygiene(evolutionReserved, trackedDefects)

        val pg = scanPostgresColumns(sources)
        val ch = scanClickHouseColumns(sources)
        val mongo = scanOwnerScopedConstFields(sources, "backends/mongo", moduleScopedOnly = true)
        val es = scanOwnerScopedConstFields(sources, "backends/elasticsearch", moduleScopedOnly = true)
        val spi = scanOwnerScopedConstFields(sources, "core/spi", moduleScopedOnly = false)

        val unused = linkedSetOf<String>().apply {
            addAll(pg.unused)
            addAll(ch.unused)
            addAll(mongo.unused)
            addAll(es.unused)
            addAll(spi.unused)
        }
        val excused = evolutionReserved.keys + trackedDefects.keys
        for (item in unused.sorted()) {
            if (item !in excused) violations += "unused storage field/column: $item"
        }
        for (item in excused.sorted()) {
            if (item !in unused) violations += "stale storage allowlist entry (field is now used or removed): $item"
        }
        return KeyAndStorageReachabilityRules.StorageAuditResult(
            postgresTablesScanned = pg.tables,
            postgresColumnsScanned = pg.scanned,
            clickHouseColumnsScanned = ch.scanned,
            mongoConstantsScanned = mongo.scanned,
            elasticsearchConstantsScanned = es.scanned,
            spiConstantsScanned = spi.scanned,
            violations = violations.sorted(),
        )
    }

    private fun scanPostgresColumns(sources: List<MainSource>): StorageScan {
        val pgSources = sources.filter { it.path.startsWith("backends/postgres/src/main/") }
        val stringVals = collectStringVals(pgSources)
        val ddlFragmentNames = collectDdlFragmentNames(pgSources)
        val readSql = HashMap<String, String>()
        var tableCount = 0
        var columnCount = 0
        val unused = ArrayList<String>()

        for (src in pgSources) {
            for (match in CREATE_TABLE_BLOCK.findAll(src.noComments)) {
                tableCount++
                val owners = src.ownersAt(match.range.first).filterNotNull().map { it.substringAfterLast('.') }
                val readSqlText = pgSources.filter { it.path == src.path || owners.any(it.identifiers::containsKey) }
                    .joinToString("\n") { readSql.getOrPut(it.path) { readSqlOf(it, stringVals, ddlFragmentNames) } }
                for (rawEntry in splitTopLevelCommas(expandStringRefs(match.groupValues[2], stringVals))) {
                    val col = PG_COLUMN_LINE.find(rawEntry.trim())?.groupValues?.get(1) ?: continue
                    columnCount++
                    if (!Regex("""\b${Regex.escape(col)}\b""").containsMatchIn(readSqlText)) {
                        unused += "${src.path}:$col"
                    }
                }
            }
        }
        return StorageScan(tableCount, columnCount, unused)
    }

    private fun collectDdlFragmentNames(pgSources: List<MainSource>): Set<String> {
        val names = HashSet<String>()
        for (src in pgSources) {
            for (match in CREATE_TABLE_BLOCK.findAll(src.noComments)) {
                TEMPLATE_EXPR.findAll(match.groupValues[2]).forEach { ref ->
                    names += ref.groupValues[1].ifEmpty { ref.groupValues[2] }
                }
            }
        }
        return names
    }

    /** The strings of [src] that may read a column: all but DDL and its fragments, messages, and pure inserts. */
    private fun readSqlOf(src: MainSource, stringVals: Map<String, String>, ddlFragmentNames: Set<String>): String {
        val withoutFragments = STRING_VAL_DECL.replace(withoutMessages(src)) { match ->
            if (match.groupValues[1] in ddlFragmentNames) " " else match.value
        }
        return extractStringLiterals(expandStringRefs(withoutFragments, stringVals)).filterNot { literal ->
            CREATE_TABLE_HEADER.containsMatchIn(literal) || ALTER_ADD_COLUMN.containsMatchIn(literal) ||
                (INSERT_ONLY_SQL.containsMatchIn(literal) && !READ_SQL_SIGNAL.containsMatchIn(literal))
        }.joinToString("\n")
    }

    /** [src] without its comments and without the messages it logs or throws. */
    private fun withoutMessages(src: MainSource): String = MainSource.blank(src.noComments, messageRanges(src.code))

    private fun messageRanges(code: String): List<IntRange> {
        val messages = MESSAGE_CALL.findAll(code).map { match ->
            val start = match.range.last + 1
            start until if (match.value == "throw") statementEnd(code, start) else callEnd(code, start)
        }
        val checks = CHECK_CALL.findAll(code).map { match ->
            val message = skipWhitespace(code, balanced(code, match.range.last, '(', ')') + 1)
            message until if (code.startsWith("{", message)) balanced(code, message, '{', '}') + 1 else message
        }
        return (messages + checks).toList()
    }

    /** The end of the call whose arguments follow [from]: its parentheses, its lambda, or both. */
    private fun callEnd(code: String, from: Int): Int {
        var end = from
        val open = skipWhitespace(code, end)
        if (code.startsWith("(", open)) end = balanced(code, open, '(', ')') + 1
        val lambda = skipWhitespace(code, end)
        if (code.startsWith("{", lambda)) end = balanced(code, lambda, '{', '}') + 1
        return minOf(end, code.length)
    }

    private fun scanClickHouseColumns(sources: List<MainSource>): StorageScan {
        val chSources = sources.filter { it.path.startsWith("backends/clickhouse/src/main/") }
        val consumerSources = chSources + sources.filter { it.path.startsWith("platform/analytics/") }
        val constValues = collectStringVals(chSources)
        val uses = MemberUses { src -> MainSource.blank(src.templated, columnCallRanges(src.code)) }
        val stringsByPath = HashMap<String, String>()

        val seenCols = LinkedHashSet<Pair<String, String>>()
        val unused = ArrayList<String>()
        for (src in chSources) {
            for (match in CLICKHOUSE_COLUMN_DECL.findAll(src.noComments)) {
                val constRef = match.groupValues[2]
                val col = match.groupValues[1].ifEmpty { constValues[constRef] ?: continue }
                if (!seenCols.add(src.path to col)) continue
                val owners = src.ownersAt(match.range.first).filterNotNull().map { it.substringAfterLast('.') }
                val ownerKeys = owners + owners.flatMap { CLICKHOUSE_SCHEMA_CO_OWNERS[it].orEmpty() }
                val scopedConsumers = consumerSources.filter {
                    it.path == src.path || ownerKeys.any(it.identifiers::containsKey)
                }
                val scopedStrings = scopedConsumers.joinToString("\n") { consumer ->
                    stringsByPath.getOrPut(consumer.path) { clickHouseFieldTextOf(consumer) }
                }
                val usedInStrings = Regex("""\b${Regex.escape(col)}\b""").containsMatchIn(scopedStrings)
                val usedViaConst = constRef.isNotEmpty() && isConstUsed(constRef, src, chSources, scopedConsumers, uses)
                if (!usedInStrings && !usedViaConst) unused += "${src.path}:$col"
            }
        }
        return StorageScan(0, seenCols.size, unused)
    }

    private fun clickHouseFieldTextOf(src: MainSource): String {
        val withoutColDecls = CLICKHOUSE_COLUMN_DECL.replace(withoutMessages(src), " ")
        return extractStringLiterals(CONST_COL_NAME_DECL.replace(withoutColDecls, " "))
            .filter(::isFieldText)
            .joinToString("\n")
    }

    private fun splitTopLevelCommas(body: String): List<String> {
        val parts = ArrayList<String>()
        var depth = 0
        var start = 0
        for (i in body.indices) {
            when (body[i]) {
                '(' -> depth++
                ')' -> if (depth > 0) depth--
                ',' -> if (depth == 0) {
                    parts += body.substring(start, i)
                    start = i + 1
                }
            }
        }
        parts += body.substring(start)
        return parts
    }

    /** Whether a string is one that names fields: a key, a list of them, or SQL, and no sentence. */
    private fun isFieldText(literal: String): Boolean =
        SQL_KEYWORD.containsMatchIn(literal) || !PROSE.containsMatchIn(literal)

    private fun columnCallRanges(code: String): List<IntRange> = CLICKHOUSE_COLUMN_CALL.findAll(code)
        .map { it.range.first..balanced(code, it.range.last, '(', ')') }.toList()

    /** Whether the constant [name], as [from] sees it, is used other than to declare a column. */
    private fun isConstUsed(
        name: String,
        from: MainSource,
        declaring: List<MainSource>,
        scope: List<MainSource>,
        uses: MemberUses,
    ): Boolean {
        val declaration = Regex("""\bconst\s+val\s+${Regex.escape(name)}\b""")
        return (listOf(from) + declaring).firstNotNullOfOrNull { src ->
            declaration.find(src.code)?.let { uses.isUsed(src, it.range.first, name, scope) }
        } ?: false
    }

    private fun scanOwnerScopedConstFields(
        sources: List<MainSource>,
        modulePrefix: String,
        moduleScopedOnly: Boolean,
    ): StorageScan {
        val targetSources = sources.filter { it.path.startsWith("$modulePrefix/src/main/") }
        val scope = if (moduleScopedOnly) targetSources else sources
        val uses = MemberUses()

        var scanned = 0
        val unused = ArrayList<String>()
        for (src in targetSources) {
            val constants = CONST_STRING_DECL.findAll(src.noComments).toList()
            val declaredTimes = constants.groupingBy { it.groupValues[1] }.eachCount()
            for (match in constants) {
                scanned++
                val name = match.groupValues[1]
                if (uses.isUsed(src, match.range.first, name, scope)) continue
                // Named with its object where the file has more than one of the name.
                val owner = src.ownersAt(match.range.first).first()?.takeIf { declaredTimes.getValue(name) > 1 }
                unused += "${src.path}:${listOfNotNull(owner, name).joinToString(".")}"
            }
        }
        return StorageScan(0, scanned, unused)
    }

    private fun collectStringVals(sources: List<MainSource>): Map<String, String> {
        val map = HashMap<String, String>()
        for (src in sources) {
            for (match in STRING_VAL_DECL.findAll(src.noComments)) {
                val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
                map.putIfAbsent(match.groupValues[1], value)
            }
        }
        return map
    }

    private fun expandStringRefs(text: String, values: Map<String, String>): String {
        var out = text
        repeat(3) {
            out = TEMPLATE_EXPR.replace(out) { match ->
                val ref = match.groupValues[1].ifEmpty { match.groupValues[2] }
                values[ref] ?: match.value
            }
        }
        return out
    }

    private fun allowlistHygiene(
        evolutionReserved: Map<String, String>,
        trackedDefects: Map<String, String>,
    ): List<String> {
        val issues = ArrayList<String>()
        for (overlap in evolutionReserved.keys.intersect(trackedDefects.keys)) {
            issues += "$overlap: listed in both EVOLUTION_RESERVED_FIELDS and TRACKED_STORAGE_DEFECTS"
        }
        for ((key, note) in evolutionReserved) {
            if (note.isBlank()) issues += "$key: evolution-reserved storage field must document its evolution purpose"
        }
        for ((key, note) in trackedDefects) {
            if (!ISSUE_REFERENCE.containsMatchIn(note)) {
                issues += "$key: tracked storage defect must reference a GitHub issue (#N)"
            }
        }
        return issues
    }
}
