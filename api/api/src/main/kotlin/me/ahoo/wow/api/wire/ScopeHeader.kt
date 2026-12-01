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

package me.ahoo.wow.api.wire

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.CrossTenant
import java.io.ByteArrayOutputStream

/**
 * The `Wow-Scope` header: an RFC 8941 dictionary whose members, all optional, are `tenant`, `owner` and
 * `space`, each an id, and for `owner` and `space` also the Boolean `?0`, none:
 * `Wow-Scope: tenant="t1", owner="u1", space="s1"`.
 *
 * An id, in any member and in a tenant list, is a string (printable ASCII, `"` and `\` escaped), a token (ASCII: a
 * letter or `*` first, then RFC 8941's token characters) or an RFC 9651 Display String, `%"…"`: its UTF-8, `%`, `"`
 * and every byte outside printable ASCII written `%` and two lowercase hex digits, for an id no string holds
 * (`owner=%"%e5%bc%a0%e4%b8%89"`, #7700). The three that spell one id mean the same. [format] writes an id a string
 * holds as a string, and any other as a Display String; it writes no token. No id holds a control character (C0, DEL
 * or C1) or a line or paragraph separator (U+2028, U+2029), which break a line in most viewers as a line feed does:
 * a Display String that decodes to one is malformed, and [format] refuses to write one. A format character (a
 * zero-width joiner, a direction mark) is kept, since an id in some scripts holds one.
 *
 * - `tenant` names the tenant to act in; without it, the sender's own.
 * - `owner` and `space` name the scope as a whole. A header that names neither keeps the sender's own owner and space
 *   (the [TargetScope] it reads has a null [TargetScope.scope]), so `tenant="t1"` alone acts in `t1` in the sender's
 *   own scope (#7498). A header that names either names the scope: a member it leaves out is none, and `?0` names
 *   none outright. No owner and no space is written `owner=?0, space=?0`, which [format] writes for [Scope.NONE];
 *   `owner=?0` alone reads the same. A Boolean is no id: no string or token a host gives an owner or a space is one.
 *
 * On a query route alone ([parseQuery]), `tenant` may name several tenants instead: the bare token `tenant=*` for
 * every tenant, or an inner list of ids, `tenant=("t1" "t2")`. Only the bare token means every tenant: a string or a
 * Display String that spells `*`, and a `*` in a list, name no tenant and are malformed, and [format] refuses a tenant
 * `*`, so no spelling of it means one thing to one reader and another to the next.
 *
 * A member that is not one of them, one without a value (RFC 8941's true), a value that is no id (or, for a query's
 * `tenant`, an inner list of them; for `owner` and `space`, `?0`), `?1`, a member with parameters,
 * a member given twice, and a dictionary without members are malformed. RFC 8941 lets a member given twice take its
 * last value; here it is refused, so no proxy that appends one chooses the scope. The lines of a header given more
 * than once are one dictionary, joined by commas, as the routes read them.
 *
 * It is public as the one parser of a public header: a gateway in front of a node, or a host of its own, reads
 * `Wow-Scope` exactly as Wow does.
 */
object ScopeHeader {
    const val TENANT: String = "tenant"
    const val OWNER: String = "owner"
    const val SPACE: String = "space"

    private val MEMBERS = setOf(TENANT, OWNER, SPACE)

    /** Every tenant, as `tenant` names it on a query route. */
    const val ALL_TENANTS: String = "*"

    /** No owner, or no space: RFC 8941's false, which no id is. */
    private const val NONE = "?0"

    /** The target scope [value] spells, which names one tenant at most. */
    fun parse(value: String): TargetScope {
        val query = parseQuery(value)
        require(query.crossTenant == null) {
            "Wow-Scope names several tenants (tenant=* or an inner list) on a query route alone."
        }
        return query.targetScope
    }

    /**
     * The target scope [value] spells on a query route: a `tenant` of `*` or an inner list is the
     * [QueryTarget.crossTenant] of a cross-tenant query, its [QueryTarget.targetScope] then naming no tenant.
     */
    fun parseQuery(value: String): QueryTarget {
        val members = Dictionary(value).parse()
        require(members.isNotEmpty()) { "Wow-Scope names a tenant, an owner or a space." }
        val unknown = members.keys - MEMBERS
        require(unknown.isEmpty()) { "Wow-Scope takes only tenant, owner and space: $unknown" }
        val owner = members[OWNER]
        val space = members[SPACE]
        // Neither an owner nor a space: the sender's own scope. Either: the scope as a whole, the other none.
        val scope = if (owner == null && space == null) null else Scope(owner?.id(OWNER), space?.id(SPACE))
        val tenant = members[TENANT]?.also {
            require(!it.none) { "Wow-Scope's tenant is a string or a token: a target names a tenant or leaves it out." }
        }
        require(tenant == null || ALL_TENANTS !in tenant.values || tenant.token) {
            "Wow-Scope's tenant names * as no tenant: every tenant is the bare token tenant=*, alone."
        }
        return when {
            tenant == null -> QueryTarget(TargetScope(scope = scope), null)
            tenant.inner -> QueryTarget(TargetScope(scope = scope), CrossTenant(tenant.values.toSet()))
            tenant.values.single() == ALL_TENANTS -> QueryTarget(TargetScope(scope = scope), CrossTenant.ALL)
            else -> QueryTarget(TargetScope(tenant.values.single(), scope), null)
        }
    }

    /**
     * What `Wow-Scope` names on a query route: the [targetScope] and, for a cross-tenant query, the tenants it reads
     * ([crossTenant]), in which case [targetScope] names no tenant.
     */
    class QueryTarget @InternalWowApi constructor(val targetScope: TargetScope, val crossTenant: CrossTenant?) {
        override fun equals(other: Any?): Boolean =
            this === other || other is QueryTarget && targetScope == other.targetScope && crossTenant == other.crossTenant

        override fun hashCode(): Int = 31 * targetScope.hashCode() + crossTenant.hashCode()

        override fun toString(): String = "QueryTarget(targetScope=$targetScope, crossTenant=$crossTenant)"
    }

    /** The id [key] names: a string or a token; null for `?0`, none. */
    private fun Member.id(key: String): String? {
        require(!inner) { "Wow-Scope member $key is a string or a token, not a list." }
        return if (none) null else values.single()
    }

    /**
     * A member's value: a string or a token, the strings and tokens of an [inner] list, or the Boolean `?0`, [none],
     * which holds no value.
     */
    private class Member(
        val values: List<String>,
        val inner: Boolean,
        val none: Boolean = false,
        val token: Boolean = false,
    )

    /**
     * [target] as [parse] reads it: its tenant when it names one; its scope when it names one, the owner and the space
     * it names, or `owner=?0, space=?0` for [Scope.NONE]; nothing of a scope it keeps ([TargetScope.scope] null), so
     * the node acts in the sender's own. A target that names neither a tenant nor a scope is no target, and has no
     * header.
     */
    fun format(target: TargetScope): String {
        val scope = target.scope
        require(target.tenantId != null || scope != null) { "A target that names nothing is no target." }
        require(target.tenantId != ALL_TENANTS) {
            "A target's tenant is not *, which Wow-Scope reads as every tenant: no writer writes a tenant of that id."
        }
        val members = buildList {
            target.tenantId?.let { add("$TENANT=${idOf(it)}") }
            if (scope == Scope.NONE) {
                add("$OWNER=$NONE")
                add("$SPACE=$NONE")
            } else if (scope != null) {
                scope.ownerId?.let { add("$OWNER=${idOf(it)}") }
                scope.spaceId?.let { add("$SPACE=${idOf(it)}") }
            }
        }
        return members.joinToString(", ")
    }

    /**
     * [value] as a string when a string holds it (printable ASCII), else as a Display String (#7700); an id that holds
     * a control character or a line separator ([breaksLine]) is none a header names.
     */
    private fun idOf(value: String): String {
        require(value.none(::breaksLine)) { CONTROL }
        return if (value.all { it.code in PRINTABLE }) {
            "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        } else {
            displayString(value)
        }
    }

    /**
     * [value] as an RFC 9651 Display String: its UTF-8, `%`, `"` and every byte outside printable ASCII written `%` and
     * two lowercase hex digits. UTF-16 that no UTF-8 encodes (an unpaired surrogate) is no id a header can name.
     */
    private fun displayString(value: String): String {
        val bytes = try {
            value.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (invalid: CharacterCodingException) {
            throw IllegalArgumentException("A Wow-Scope id is well-formed UTF-16, which UTF-8 encodes.", invalid)
        }
        return buildString {
            append("%\"")
            bytes.forEach { byte ->
                val code = byte.toUByte().toInt()
                if (code in PRINTABLE && code != '%'.code && code != '"'.code) {
                    append(code.toChar())
                } else {
                    append('%').append("%02x".format(code))
                }
            }
            append('"')
        }
    }

    /** The characters a string holds: printable ASCII. */
    private val PRINTABLE = 0x20..0x7E

    /**
     * Whether [char] is one no id holds: a control character (C0, DEL or C1), or the line or paragraph separator
     * (U+2028, U+2029), each of which starts a line of an audit log or a viewer as a line feed does.
     */
    private fun breaksLine(char: Char): Boolean = char.isISOControl() || char == '\u2028' || char == '\u2029'

    /** Why an id that [breaksLine] is refused, read or written; the id is not echoed. */
    private const val CONTROL =
        "A Wow-Scope id holds no control character (C0, DEL or C1) and no line or paragraph separator (U+2028, U+2029)."

    /** A parser of the subset of RFC 8941 §4.2.2 dictionaries whose members are strings or tokens. */
    private class Dictionary(private val input: String) {
        private var at = 0

        fun parse(): Map<String, Member> {
            val members = LinkedHashMap<String, Member>()
            skipSpaces()
            while (at < input.length) {
                val key = key()
                require(peek() == '=') { "Wow-Scope member $key has no value." }
                require(key !in members) { "Wow-Scope names $key twice." }
                at++
                members[key] = when (peek()) {
                    '(' -> innerList()
                    '?' -> boolean(key)
                    // A bare token, not a string or a Display String: only it spells every tenant, `*`.
                    else -> peek().let { first ->
                        Member(listOf(item()), inner = false, token = first != '"' && first != '%')
                    }
                }
                skipSpaces()
                if (at == input.length) {
                    break
                }
                require(peek() == ',') { "Wow-Scope members are separated by commas, at ${at + 1}." }
                at++
                skipSpaces()
                require(at < input.length) { "Wow-Scope ends with a comma." }
            }
            return members
        }

        private fun key(): String {
            val start = at
            require(peek()?.let { it in 'a'..'z' || it == '*' } == true) { "Not a Wow-Scope key at ${at + 1}." }
            while (peek()?.let { it in 'a'..'z' || it in '0'..'9' || it in "_-.*" } == true) {
                at++
            }
            return input.substring(start, at)
        }

        /**
         * The Boolean `?0` of [key], without parameters: none, which only an owner or a space takes. `?1` names
         * nothing, and is refused.
         */
        private fun boolean(key: String): Member {
            require(input.startsWith(NONE, at)) { "Wow-Scope member $key is a string, a token or ?0, at ${at + 1}." }
            at += NONE.length
            require(peek() != ';') { "Wow-Scope members take no parameters." }
            return Member(emptyList(), inner = false, none = true)
        }

        /** An RFC 8941 inner list of strings and tokens, without parameters: `("t1" "t2")`. */
        private fun innerList(): Member {
            at++
            val values = mutableListOf<String>()
            while (true) {
                val start = at
                while (peek() == ' ') {
                    at++
                }
                requireNotNull(peek()) { "A Wow-Scope list is not closed." }
                if (peek() == ')') {
                    at++
                    break
                }
                require(
                    values.isEmpty() || at > start
                ) { "Wow-Scope list items are separated by spaces, at ${at + 1}." }
                values += bareItem()
                require(peek() != ';') { "Wow-Scope list items take no parameters." }
            }
            require(values.isNotEmpty()) { "A Wow-Scope list names at least one tenant." }
            require(peek() != ';') { "Wow-Scope members take no parameters." }
            return Member(values, inner = true)
        }

        private fun item(): String {
            val value = bareItem()
            require(peek() != ';') { "Wow-Scope members take no parameters." }
            return value
        }

        private fun bareItem(): String {
            val value = when (val first = peek()) {
                '"' -> string()
                '%' -> displayString()
                null -> throw IllegalArgumentException("A Wow-Scope member has no value.")
                else -> {
                    require(first.isAsciiLetter() || first == '*') { "Not a string or a token at ${at + 1}." }
                    token()
                }
            }
            require(value.isNotBlank()) { "A Wow-Scope member is not blank." }
            return value
        }

        private fun string(): String {
            at++
            val value = StringBuilder()
            while (true) {
                val char = requireNotNull(peek()) { "A Wow-Scope string is not closed." }
                at++
                when (char) {
                    '"' -> return value.toString()
                    '\\' -> {
                        val escaped = peek()
                        require(escaped == '"' || escaped == '\\') { "Only \\\" and \\\\ are escapes, at $at." }
                        value.append(escaped)
                        at++
                    }

                    else -> {
                        require(char.code in PRINTABLE) { "A Wow-Scope string holds printable ASCII only." }
                        value.append(char)
                    }
                }
            }
        }

        /**
         * An RFC 9651 Display String, `%"…"`: printable ASCII, `%` and two lowercase hex digits an escaped byte, the
         * bytes UTF-8 (#7700).
         */
        private fun displayString(): String {
            at++
            require(peek() == '"') { "A Wow-Scope Display String opens with %\", at ${at + 1}." }
            at++
            val bytes = ByteArrayOutputStream()
            while (true) {
                val char = requireNotNull(peek()) { "A Wow-Scope Display String is not closed." }
                at++
                when {
                    char == '"' -> break
                    char == '%' -> bytes.write(escaped())
                    else -> {
                        require(char.code in PRINTABLE) { "A Wow-Scope Display String holds printable ASCII only." }
                        bytes.write(char.code)
                    }
                }
            }
            val id = try {
                bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
            } catch (invalid: CharacterCodingException) {
                throw IllegalArgumentException("A Wow-Scope Display String holds UTF-8 only.", invalid)
            }
            require(id.none(::breaksLine)) { CONTROL }
            return id
        }

        /** The byte of a Display String's escape: two lowercase hex digits after its `%`. */
        private fun escaped(): Int {
            val digits = input.substring(at, minOf(at + 2, input.length))
            require(digits.length == 2 && digits.all { it in '0'..'9' || it in 'a'..'f' }) {
                "A Wow-Scope Display String escapes a byte as % and two lowercase hex digits, at $at."
            }
            at += 2
            return digits.toInt(HEX_RADIX)
        }

        /**
         * An RFC 8941 token: ASCII alone, as a string is printable ASCII, so a letter of another script ends it, and
         * the dictionary then refuses what follows.
         */
        private fun token(): String {
            val start = at
            while (peek()?.let { it.isAsciiLetter() || it in '0'..'9' || it in TOKEN_CHARS } == true) {
                at++
            }
            return input.substring(start, at)
        }

        private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

        private fun peek(): Char? = input.getOrNull(at)

        private fun skipSpaces() {
            while (peek() == ' ' || peek() == '\t') {
                at++
            }
        }

        private companion object {
            const val TOKEN_CHARS = "!#$%&'*+-.^_`|~:/"
            const val HEX_RADIX = 16
        }
    }
}
