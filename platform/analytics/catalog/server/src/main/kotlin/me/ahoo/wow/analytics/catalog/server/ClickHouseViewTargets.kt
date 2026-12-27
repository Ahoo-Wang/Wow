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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName

/**
 * The tables the definition of a ClickHouse view reads: [tables], and why there may be others ([problem], a predicate of
 * the view that never quotes the definition), or null when those are all.
 */
internal data class ViewTargets(val tables: Set<WarehouseTableName>, val problem: String? = null)

/**
 * Reads which tables a view is over from the definition ClickHouse keeps of it (`system.tables`), which it writes out
 * from its own syntax tree: every table qualified by its database, every alias after `AS`.
 *
 * It is no SQL parser: it follows the `FROM` and `JOIN` clauses of every query in the text and the table an `IN` takes
 * its set from, and when a word could be a clause or a name it takes the reading that finds more tables. What it cannot
 * read, and a function that looks rows up elsewhere, is a [ViewTargets.problem], never a table left out in silence.
 */
internal object ClickHouseViewTargets {
    private const val UNREADABLE = "has a definition whose tables the catalog cannot tell"
    private const val MAX_DEPTH = 200

    /** Words an unquoted table name is not: one in its place is a clause this did not expect. */
    private val RESERVED = setOf("SELECT", "FROM", "JOIN", "WHERE", "PREWHERE", "WITH", "UNION", "ON", "USING", "AS")

    /** The clauses that end the list of tables, so that a comma no longer starts another one. */
    private val AFTER_TABLES = setOf(
        "SELECT",
        "PREWHERE",
        "WHERE",
        "GROUP",
        "HAVING",
        "WINDOW",
        "QUALIFY",
        "ORDER",
        "LIMIT",
        "SETTINGS",
        "UNION",
        "INTERSECT",
        "EXCEPT",
    )
    private val SET_OPERATORS = setOf("UNION", "INTERSECT", "EXCEPT")

    /** What an operand follows: a word after one of these is a column's name, not a clause. */
    private val OPERATOR_WORDS = setOf(
        "AS", "ON", "AND", "OR", "XOR", "NOT", "IN", "LIKE", "ILIKE", "REGEXP", "BETWEEN", "IS", "DIV", "MOD",
        "CASE", "WHEN", "THEN", "ELSE", "INTERVAL",
    )
    private const val OPERATOR_SYMBOLS = ".=<>!+-*/%|?:,^"

    /** The words no operand ends with, so that `in(` after one of them is the function, not the operator. */
    private val BEFORE_OPERAND = OPERATOR_WORDS + AFTER_TABLES + RESERVED + setOf("BY", "ALL", "DISTINCT", "OFFSET", "TO")

    /** The functions whose second argument is a set, a table's rows when it is a table's name; lower-cased. */
    private val SET_FUNCTIONS = setOf(
        "in",
        "notin",
        "globalin",
        "globalnotin",
        "nullin",
        "notnullin",
        "globalnullin",
        "globalnotnullin",
    )

    /** The functions that look rows up in a dictionary or a `Join` table, beside `dictGet…`; lower-cased. */
    private val ROW_LOOKUPS = setOf("dicthas", "dictisin", "joinget", "joingetornull")
    private const val DICTIONARY_LOOKUP = "dictget"

    /** What ClickHouse writes after a backslash in a quoted text, and what it stands for. */
    private val ESCAPES = mapOf(
        '\\' to '\\',
        '\'' to '\'',
        '"' to '"',
        '`' to '`',
        'b' to '\b',
        'f' to '\u000C',
        'n' to '\n',
        'r' to '\r',
        't' to '\t',
        '0' to '\u0000',
    )

    /** The tables that [select], the query of a view of [database] (`as_select`), reads. */
    fun ofView(database: String, select: String): ViewTargets {
        if (select.isBlank()) {
            return ViewTargets(emptySet(), "has a definition the catalog is not shown")
        }
        val tokens = tokensOf(select) ?: return ViewTargets(emptySet(), UNREADABLE)
        return Reader(database, tokens).read()
    }

    /**
     * The table that a materialized view of [database] writes `TO` and is read from, from its whole definition
     * ([createQuery], `create_table_query`). One that writes to none keeps the rows its query makes, so it is over the
     * tables that query ([asSelect], `as_select`) reads.
     */
    fun ofMaterializedView(database: String, createQuery: String, asSelect: String): ViewTargets {
        val tokens = tokensOf(createQuery)?.takeIf { it.isNotEmpty() } ?: return ViewTargets(emptySet(), UNREADABLE)
        fun clause(at: Int, word: String) = tokens[at].isWord(word) && tokens.getOrNull(at - 1)?.isSymbol(".") != true
        val to = tokens.indices.takeWhile { !tokens[it].isSymbol("(") && !clause(it, "AS") }
            .firstOrNull { clause(it, "TO") } ?: return ofView(database, asSelect)
        val own = tokens.getOrNull(to + 1)?.isWord("INNER") == true && tokens.getOrNull(to + 2)?.isSymbol(".") != true
        return if (own) ofView(database, asSelect) else Reader(database, tokens, to + 1).readTarget()
    }

    private enum class Kind { WORD, QUOTED, LITERAL, SYMBOL }

    private class Token(val kind: Kind, val text: String) {
        val isName: Boolean get() = kind == Kind.WORD || kind == Kind.QUOTED

        fun isSymbol(symbol: String): Boolean = kind == Kind.SYMBOL && text == symbol

        fun isWord(word: String): Boolean = kind == Kind.WORD && text.equals(word, ignoreCase = true)

        fun isWordOf(words: Set<String>): Boolean = kind == Kind.WORD && text.uppercase() in words
    }

    /** The tokens of [sql] without its comments, or null when it has a quote, a comment or a character it cannot read. */
    @Suppress("CyclomaticComplexMethod")
    private fun tokensOf(sql: String): List<Token>? {
        val tokens = ArrayList<Token>()
        var index = 0
        while (index < sql.length) {
            val ch = sql[index]
            index = when {
                ch.isWhitespace() -> index + 1
                sql.startsWith("--", index) -> sql.indexOf('\n', index).takeIf { it >= 0 } ?: sql.length
                sql.startsWith("/*", index) ->
                    sql.indexOf("*/", index + 2).takeIf { it >= 0 }?.plus(2) ?: return null
                ch == '\'' || ch == '`' || ch == '"' -> {
                    val text = StringBuilder()
                    val end = endOfQuoted(sql, index, text) ?: return null
                    tokens += Token(if (ch == '\'') Kind.LITERAL else Kind.QUOTED, text.toString())
                    end
                }
                ch in '0'..'9' -> {
                    // A number keeps its point (`1.`), which qualifies no name after it.
                    val digits = endOfWord(sql, index)
                    val end = if (sql.getOrNull(digits) == '.') endOfWord(sql, digits + 1) else digits
                    tokens += Token(Kind.LITERAL, sql.substring(index, end))
                    end
                }
                isWordPart(ch) -> {
                    val end = endOfWord(sql, index)
                    tokens += Token(Kind.WORD, sql.substring(index, end))
                    end
                }
                // `$` opens a text of its own syntax (`$tag$ … $tag$`), and no other character begins a name.
                ch == '$' || ch.code >= ASCII_END -> return null
                else -> {
                    tokens += Token(Kind.SYMBOL, ch.toString())
                    index + 1
                }
            }
        }
        return tokens
    }

    /**
     * Where the text quoted from [start] on ends, what it says appended to [text]; null when its quote never closes, or
     * when a backslash is before a character that this does not know the meaning of there, so the text would be another.
     */
    private fun endOfQuoted(sql: String, start: Int, text: StringBuilder): Int? {
        val quote = sql[start]
        var index = start + 1
        while (index < sql.length) {
            val ch = sql[index]
            val next = sql.getOrNull(index + 1)
            when {
                ch == '\\' -> {
                    text.append(ESCAPES[next] ?: return null)
                    index += 2
                }
                ch != quote -> {
                    text.append(ch)
                    index++
                }
                next == quote -> {
                    text.append(quote)
                    index += 2
                }
                else -> return index + 1
            }
        }
        return null
    }

    private const val ASCII_END = 128

    private fun isWordPart(ch: Char): Boolean = ch == '_' || ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

    private fun endOfWord(sql: String, start: Int): Int {
        var end = start
        while (end < sql.length && (isWordPart(sql[end]) || sql[end] == '$')) end++
        return end
    }

    /** The [table] a name says, of the view's own database unless its text is [qualified]. */
    private class NamedTable(val table: WarehouseTableName, val qualified: Boolean)

    /** Walks [tokens] from [pos], one call per pair of parentheses, collecting the tables of a view of [database]. */
    private class Reader(private val database: String, private val tokens: List<Token>, private var pos: Int = 0) {
        private val tables = linkedSetOf<WarehouseTableName>()
        private var problem: String? = null
        private var depth = 0

        fun read(): ViewTargets {
            query(emptySet())
            if (pos < tokens.size) report(UNREADABLE)
            return ViewTargets(tables, problem)
        }

        fun readTarget(): ViewTargets =
            tableNameAt(pos)?.let { ViewTargets(setOf(it.table)) } ?: ViewTargets(emptySet(), UNREADABLE)

        private fun report(reason: String) {
            if (problem == null) problem = reason
        }

        private fun token(at: Int = pos): Token? = tokens.getOrNull(at)

        private fun symbol(symbol: String, at: Int = pos): Boolean = token(at)?.isSymbol(symbol) == true

        private fun word(word: String, at: Int = pos): Boolean = token(at)?.isWord(word) == true

        private fun opens(at: Int = pos): Boolean = token(at)?.let { it.kind == Kind.SYMBOL && it.text in CLOSERS } == true

        private fun closes(at: Int = pos): Boolean =
            token(at)?.let { it.kind == Kind.SYMBOL && it.text in CLOSERS.values } == true

        /** Whether the word at [pos] begins a clause: it stands where no operand does. */
        private fun beginsClause(): Boolean {
            val before = token(pos - 1) ?: return true
            return when (before.kind) {
                Kind.SYMBOL -> before.text !in OPERATOR_SYMBOLS
                else -> !before.isWordOf(OPERATOR_WORDS)
            }
        }

        /** Whether the `FROM` at [pos] begins a table list; the one of `ORDER BY … WITH FILL FROM` begins a range. */
        private fun beginsTables(): Boolean =
            word("FROM") && !symbol(".", pos - 1) && !(word("FILL", pos - 1) && word("WITH", pos - 2))

        /** Reads one query up to its closing parenthesis; [inherited] are the `WITH` names it may use. */
        @Suppress("CyclomaticComplexMethod")
        private fun query(inherited: Set<String>) {
            var names = inherited
            var starting = true
            var from = false
            var listing = false
            while (pos < tokens.size && !closes()) {
                val started = starting
                starting = false
                when {
                    started && word("WITH") -> names = commonTables(names)
                    beginsTables() -> {
                        from = true
                        listing = true
                        pos++
                        table(names)
                    }
                    // The arrays an ARRAY JOIN lists are columns.
                    word("ARRAY") && word("JOIN", pos + 1) && !word("AS", pos - 1) -> {
                        listing = false
                        pos += 2
                    }
                    from && word("JOIN") && !symbol(".", pos - 1) -> {
                        listing = true
                        pos++
                        table(names)
                    }
                    listing && symbol(",") -> {
                        pos++
                        table(names)
                    }
                    word("USING") && !symbol("(", pos + 1) && beginsClause() -> {
                        listing = false
                        pos++
                    }
                    token()?.isWordOf(AFTER_TABLES) == true && beginsClause() -> {
                        listing = false
                        val another = anotherQuery()
                        if (another != null) {
                            // Each query of a UNION is written with a WITH of its own: the one before names nothing here.
                            names = inherited
                            starting = true
                            from = false
                        }
                        pos = another ?: (pos + 1)
                    }
                    else -> operand(names)
                }
            }
        }

        /** Where the query after the set operator at [pos] begins; null at another word, as the `EXCEPT` of columns is. */
        private fun anotherQuery(): Int? {
            if (token()?.isWordOf(SET_OPERATORS) != true) return null
            val at = if (word("ALL", pos + 1) || word("DISTINCT", pos + 1)) pos + 2 else pos + 1
            return at.takeIf(::startsQuery)
        }

        /** Reads the list of a `WITH`: the names of its queries, which name no table after it, joined to [inherited]. */
        private fun commonTables(inherited: Set<String>): Set<String> {
            pos++
            val recursive = word("RECURSIVE")
            if (recursive) pos++
            var names = inherited
            while (pos < tokens.size && !closes() && !startsQuery()) {
                val body = commonTableBody()
                if (body != null) {
                    val name = tokens[pos].text
                    pos = body
                    // A query that is not recursive reads the table of its own name, not itself.
                    group(if (recursive) names + name else names)
                    names = names + name
                } else {
                    operand(names)
                }
            }
            return names
        }

        private fun startsQuery(): Boolean = word("SELECT") || word("FROM")

        /** Where the query of `name [(columns)] AS [MATERIALIZED] (query)` at [pos] opens, or null when it is no such. */
        private fun commonTableBody(): Int? {
            if (token()?.isName != true || symbol(".", pos - 1)) return null
            var at = pos + 1
            if (symbol("(", at)) {
                while (at < tokens.size && !symbol(")", at)) at++
                at++
            }
            if (!word("AS", at)) return null
            at++
            if (word("MATERIALIZED", at)) at++
            return at.takeIf { symbol("(", it) && startsQuery(it) }
        }

        /** Whether the parenthesis at [at] holds a query, itself in any number of parentheses. */
        private fun startsQuery(at: Int): Boolean {
            var first = at
            while (symbol("(", first)) first++
            return word("SELECT", first) || word("WITH", first) || word("FROM", first)
        }

        /** Reads what the bracket at [pos] encloses, and the closing one. */
        private fun group(names: Set<String>) {
            val open = tokens[pos].text
            if (++depth > MAX_DEPTH) {
                report(UNREADABLE)
                pos = tokens.size
                return
            }
            val isQuery = open == "(" && startsQuery(pos)
            pos++
            if (isQuery) {
                query(names)
            } else {
                while (pos < tokens.size && !closes()) operand(names)
            }
            if (token()?.text != CLOSERS[open]) report(UNREADABLE)
            pos++
            depth--
        }

        /**
         * Reads the bracket or the token at [pos] of an expression, with the table whose rows an `IN` or a function there
         * takes. That table is only looked at: the walk goes on over its name, which no clause is mistaken for.
         */
        private fun operand(names: Set<String>) {
            if (opens()) {
                group(names)
                return
            }
            if (takesSet()) tableSet(pos + 1, argument = false, names)
            if (symbol("(", pos + 1)) token()?.takeIf { it.isName }?.let { call(it.text, names) }
            pos++
        }

        /** Whether the word at [pos] is an `IN` before its set; `x AS in` and `t.in` are names, with no set after them. */
        private fun takesSet(): Boolean =
            word("IN") && (symbol("(", pos + 1) || !word("AS", pos - 1) && !symbol(".", pos - 1))

        /** Looks at the call of [function] at [pos]: whether it reads the rows of a table its arguments name. */
        private fun call(function: String, names: Set<String>) {
            val name = function.lowercase()
            when {
                name.startsWith(DICTIONARY_LOOKUP) || name in ROW_LOOKUPS ->
                    report("reads external rows through [$function], whose rows the catalog cannot trace")
                // The operator's `x IN (a, b)` is a list, whose names are no tables.
                name in SET_FUNCTIONS && !(word("IN") && followsOperand(pos)) ->
                    secondArgument(pos + 1)?.let { tableSet(it, argument = true, names) }
            }
        }

        /** Whether an operand ends right before [at], or before the `NOT` or `GLOBAL` there. */
        private fun followsOperand(at: Int): Boolean {
            val before = token(at - 1) ?: return false
            return when {
                before.kind == Kind.SYMBOL -> closes(at - 1)
                before.isWord("NOT") || before.isWord("GLOBAL") -> followsOperand(at - 1)
                else -> !before.isWordOf(BEFORE_OPERAND)
            }
        }

        /** Where the second argument of the call whose parenthesis is at [open] begins, or null when it has none. */
        private fun secondArgument(open: Int): Int? {
            var nested = 0
            for (at in open + 1 until tokens.size) {
                when {
                    opens(at) -> nested++
                    closes(at) -> if (--nested < 0) return null
                    nested == 0 && symbol(",", at) -> return at + 1
                }
            }
            return null
        }

        /**
         * Adds the table that stands at [at] as the set of an `IN`, or as the last [argument] of a function that is one,
         * in any number of parentheses. A query, a list, a value or a call there is no table: the walk reads it as it comes.
         */
        private fun tableSet(at: Int, argument: Boolean, names: Set<String>) {
            var first = at
            while (symbol("(", first)) first++
            // ClickHouse quotes the name of a table called `null`.
            if (token(first)?.isName != true || word("NULL", first)) return
            val end = endOfName(first)
            val enclosed = argument || first > at
            val alone = if (enclosed) symbol(")", end) || word("AS", end) else !symbol("(", end)
            if (!alone) return
            val table = tableNameAt(first)
            when {
                table != null -> add(table, names)
                enclosed && symbol(")", end) -> report(UNREADABLE)
            }
        }

        /** Reads the table, the query or the table function that stands after `FROM`, `JOIN` or a comma. */
        private fun table(names: Set<String>) {
            if (symbol("(")) {
                if (startsQuery(pos)) group(names) else report(UNREADABLE)
                return
            }
            val table = tableNameAt(pos)
            if (table == null) {
                report(UNREADABLE)
                return
            }
            pos = endOfName(pos)
            if (symbol("(")) {
                report("reads the table function [${table.table.table}], whose rows the catalog cannot trace")
            } else {
                add(table, names)
            }
        }

        /** Adds [named], unless it is one of [names], those of the queries of a `WITH`. */
        private fun add(named: NamedTable, names: Set<String>) {
            if (named.qualified || named.table.table !in names) tables += named.table
        }

        /** Where the name that begins at [at] ends, with every part after a point. */
        private fun endOfName(at: Int): Int {
            var end = at + 1
            while (symbol(".", end)) end += 2
            return end
        }

        /** The table the name at [at] says, or null when it is no name of one. */
        private fun tableNameAt(at: Int): NamedTable? {
            val first = token(at)?.takeIf { it.isName && !it.isWordOf(RESERVED) } ?: return null
            if (!symbol(".", at + 1)) return NamedTable(WarehouseTableName(database, first.text), qualified = false)
            val second = token(at + 2)?.takeIf { it.isName } ?: return null
            return NamedTable(WarehouseTableName(first.text, second.text), qualified = true)
                .takeUnless { symbol(".", at + 3) }
        }
    }

    private val CLOSERS = mapOf("(" to ")", "[" to "]", "{" to "}")
}
