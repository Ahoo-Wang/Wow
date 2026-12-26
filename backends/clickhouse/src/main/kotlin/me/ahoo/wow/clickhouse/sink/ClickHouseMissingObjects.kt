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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseSql

/**
 * Parses ClickHouse missing-object server errors (`60` `UNKNOWN_TABLE`, `81` `UNKNOWN_DATABASE`, and `279`
 * `ALL_CONNECTION_TRIES_FAILED` when every logged replica attempt reports a missing sink table) and matches them
 * against a [ClickHouseSinkSchema]'s expected tables and `Distributed` local targets.
 */
internal object ClickHouseMissingObjects {
    private val NOT_EXIST_PHRASES = listOf("does not exist", "doesn't exist")
    private const val OF_VIEW_PREFIX = "of view "
    private const val UNKNOWN_TABLE_EXPR = "Unknown table expression identifier"
    private const val NO_TABLE_PHRASE = "There is no table"
    private const val ON_SERVER_PREFIX = "on server:"
    private const val LOG_MARKER = "Log:"
    private const val ALL_CONNECTION_TRIES_FAILED_CODE = 279

    private sealed interface MissingObject {
        fun matches(database: String, table: String): Boolean

        data class Table(val database: String?, val table: String) : MissingObject {
            override fun matches(database: String, table: String): Boolean =
                (this.database == null || this.database == database) && this.table == table
        }

        data class Database(val database: String) : MissingObject {
            override fun matches(database: String, table: String): Boolean = this.database == database
        }
    }

    /**
     * Whether [failure] is ClickHouse `ALL_CONNECTION_TRIES_FAILED` (`279`) whose `Log:` consists exclusively of one or
     * more `There is no table <ref> on server: <host:port>` clauses (even when `client-v2` collapses newlines to spaces).
     */
    fun isAllRemoteMissingTable(failure: Throwable): Boolean {
        if (ClickHouseFailures.codeOf(failure) != ALL_CONNECTION_TRIES_FAILED_CODE) return false
        val message = ClickHouseFailures.messageOf(failure) ?: return false
        return parseAllRemote279Tables(message).isNotEmpty()
    }

    /**
     * Expected Sink destinations (front names or `<distributed> -> <localDb>.<localTable>`) named as missing by
     * [cause]. For `279` (`ALL_CONNECTION_TRIES_FAILED`), returns matches only when EVERY failed attempt in `Log:`
     * reports a missing Sink destination table; any mixed cause or unrelated table returns empty so the caller keeps
     * `StorageUnavailableException`.
     */
    fun matchCause(
        cause: Throwable,
        schema: ClickHouseSinkSchema,
        expectedNames: List<String>,
        snapshot: TableMetadataSnapshot,
    ): List<String> {
        val code = ClickHouseFailures.codeOf(cause) ?: return emptyList()
        val message = ClickHouseFailures.messageOf(cause) ?: return emptyList()
        if (code == ALL_CONNECTION_TRIES_FAILED_CODE) {
            return matchRemote279(message, schema, expectedNames, snapshot)
        }
        val reported = when (code) {
            ClickHouseFailures.UNKNOWN_TABLE_CODE -> parseMissingTables(message)
            ClickHouseFailures.UNKNOWN_DATABASE_CODE -> parseMissingDatabases(message)
            else -> emptyList()
        }
        return matchReported(reported, schema, expectedNames, snapshot)
    }

    private fun matchRemote279(
        message: String,
        schema: ClickHouseSinkSchema,
        expectedNames: List<String>,
        snapshot: TableMetadataSnapshot,
    ): List<String> {
        val tables = parseAllRemote279Tables(message)
        if (tables.isEmpty()) return emptyList()
        val matched = LinkedHashSet<String>()
        for (table in tables) {
            val tableMatches = matchReported(listOf(table), schema, expectedNames, snapshot)
            if (tableMatches.isEmpty()) return emptyList()
            matched += tableMatches
        }
        return matched.toList()
    }

    private fun matchReported(
        reported: List<MissingObject>,
        schema: ClickHouseSinkSchema,
        expectedNames: List<String>,
        snapshot: TableMetadataSnapshot,
    ): List<String> {
        if (reported.isEmpty()) return emptyList()
        val matched = mutableListOf<String>()
        for (name in expectedNames) {
            if (reported.any { it.matches(schema.database, name) }) {
                matched += name
            }
            val target = snapshot.distributedTarget(name)
            if (target != null && reported.any { it.matches(target.database, target.table) }) {
                matched += "$name -> ${target.database}.${target.table}"
            }
        }
        return matched
    }

    private fun parseAllRemote279Tables(message: String): List<MissingObject.Table> {
        val logIdx = message.indexOf(LOG_MARKER, ignoreCase = true)
        if (logIdx < 0) return emptyList()
        var body = message.substring(logIdx + LOG_MARKER.length)
        val trailer = listOf(": While ", "(ALL_CONNECTION_TRIES_FAILED)")
            .mapNotNull { marker -> body.indexOf(marker, ignoreCase = true).takeIf { it >= 0 } }
            .minOrNull()
        if (trailer != null) {
            body = body.substring(0, trailer)
        }
        val tables = mutableListOf<MissingObject.Table>()
        var pos = skipSeparators(body, 0)
        while (pos < body.length) {
            if (!body.regionMatches(pos, NO_TABLE_PHRASE, 0, NO_TABLE_PHRASE.length, ignoreCase = true)) {
                return emptyList()
            }
            val afterPhrase = pos + NO_TABLE_PHRASE.length
            if (afterPhrase >= body.length || !body[afterPhrase].isWhitespace()) return emptyList()
            val (db, table, afterRef) = scanTableRef(body, skipSpaces(body, afterPhrase)) ?: return emptyList()
            val serverStart = skipSpaces(body, afterRef)
            if (!body.regionMatches(serverStart, ON_SERVER_PREFIX, 0, ON_SERVER_PREFIX.length, ignoreCase = true)) {
                return emptyList()
            }
            val hostStart = skipSpaces(body, serverStart + ON_SERVER_PREFIX.length)
            val afterHost = scanServerEndpoint(body, hostStart) ?: return emptyList()
            tables += MissingObject.Table(db, table)
            pos = skipSeparators(body, afterHost)
        }
        return tables
    }

    private fun scanServerEndpoint(text: String, start: Int): Int? {
        if (start >= text.length) return null
        var end = start
        while (end < text.length && !isSeparator(text[end])) end++
        val token = text.substring(start, end).removeSuffix(".")
        val colon = token.lastIndexOf(':')
        if (colon <= 0 || colon == token.lastIndex) return null
        return end.takeIf { token.substring(colon + 1).all(Char::isDigit) }
    }

    private fun skipSeparators(text: String, start: Int): Int {
        var pos = start
        while (pos < text.length && isSeparator(text[pos])) pos++
        return pos
    }

    private fun isSeparator(ch: Char): Boolean = ch.isWhitespace() || ch == ';' || ch == ','

    private fun parseMissingTables(message: String): List<MissingObject.Table> = buildList {
        forEachKeyword(message, "table") { afterKeyword ->
            val (db, table, afterName) = scanTableRef(message, afterKeyword) ?: return@forEachKeyword
            if (followedByNotExist(message, afterName)) {
                add(MissingObject.Table(db, table))
            }
        }
        forEachKeyword(message, UNKNOWN_TABLE_EXPR) { afterKeyword ->
            scanTableRef(message, afterKeyword)?.let { (db, table, _) -> add(MissingObject.Table(db, table)) }
        }
    }

    private fun parseMissingDatabases(message: String): List<MissingObject.Database> = buildList {
        forEachKeyword(message, "database") { afterKeyword ->
            val (db, afterName) = scanIdentifier(message, afterKeyword) ?: return@forEachKeyword
            if (followedByNotExist(message, afterName)) {
                add(MissingObject.Database(db))
            }
        }
    }

    private fun forEachKeyword(text: String, keyword: String, onMatch: (Int) -> Unit) {
        var pos = 0
        while (pos < text.length) {
            val found = text.indexOf(keyword, startIndex = pos, ignoreCase = true)
            if (found < 0) return
            val end = found + keyword.length
            val wordStart = found == 0 || !isIdentChar(text[found - 1])
            val hasSpace = end < text.length && text[end].isWhitespace()
            if (wordStart && hasSpace) {
                onMatch(skipSpaces(text, end))
            }
            pos = end
        }
    }

    private fun scanTableRef(text: String, start: Int): Triple<String?, String, Int>? {
        if (start >= text.length) return null
        if (text[start] == '\'') {
            val out = StringBuilder()
            val end = ClickHouseSql.scanQuoted(text, start, out) ?: return null
            val inner = out.toString()
            val (db, table, consumed) = scanQualifiedIdentifier(inner, 0) ?: return null
            return if (consumed == inner.length) Triple(db, table, end + 1) else null
        }
        return scanQualifiedIdentifier(text, start)
    }

    private fun scanQualifiedIdentifier(text: String, start: Int): Triple<String?, String, Int>? {
        val (first, afterFirst) = scanIdentifier(text, start) ?: return null
        return if (afterFirst < text.length && text[afterFirst] == '.') {
            val (second, afterSecond) = scanIdentifier(text, afterFirst + 1) ?: return null
            Triple(first, second, afterSecond)
        } else {
            Triple(null, first, afterFirst)
        }
    }

    private fun scanIdentifier(text: String, start: Int): Pair<String, Int>? {
        if (start >= text.length) return null
        if (ClickHouseSql.isQuote(text[start])) {
            val out = StringBuilder()
            val end = ClickHouseSql.scanQuoted(text, start, out) ?: return null
            return out.toString().takeIf { it.isNotEmpty() }?.let { it to (end + 1) }
        }
        var end = start
        while (end < text.length && isIdentChar(text[end])) end++
        return if (end > start) text.substring(start, end) to end else null
    }

    private fun followedByNotExist(text: String, start: Int): Boolean {
        var pos = skipSpaces(text, start)
        if (pos < text.length && text[pos] == '(') {
            val close = text.indexOf(')', startIndex = pos + 1)
            if (close < 0) return false
            pos = skipSpaces(text, close + 1)
        }
        if (text.regionMatches(pos, OF_VIEW_PREFIX, 0, OF_VIEW_PREFIX.length, ignoreCase = true)) {
            val afterView = skipViewToken(text, skipSpaces(text, pos + OF_VIEW_PREFIX.length)) ?: return false
            pos = skipSpaces(text, afterView)
        }
        return NOT_EXIST_PHRASES.any { text.regionMatches(pos, it, 0, it.length, ignoreCase = true) }
    }

    private fun skipViewToken(text: String, start: Int): Int? {
        if (start >= text.length) return null
        if (ClickHouseSql.isQuote(text[start])) {
            return ClickHouseSql.scanQuoted(text, start)?.let { it + 1 }
        }
        var end = start
        while (end < text.length && !text[end].isWhitespace()) end++
        return end
    }

    private fun skipSpaces(text: String, start: Int): Int {
        var pos = start
        while (pos < text.length && text[pos].isWhitespace()) pos++
        return pos
    }

    private fun isIdentChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'
}
