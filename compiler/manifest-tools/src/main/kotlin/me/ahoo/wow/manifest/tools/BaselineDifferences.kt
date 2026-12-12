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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.api.result.FrameworkCodes

/** One path of a baseline that its record would rewrite, and what is there and what would be ([text]). */
internal data class BaselineDifference(val path: String, val text: String) {
    override fun toString(): String = "$path: $text"
}

/**
 * The paths at which a baseline differs from the one its record would write, found by walking the two JSON trees the
 * record writes ([Baseline.tree]) together, so that a difference the comparison of the Manifests does not classify
 * (a description, an order, a keyword no rule reads) is named as well as one it does (#9029).
 *
 * The paths take the grammar of the gate's change lines: an object's member as `.name` (in brackets when it is no
 * plain name: `$defs[wow.lifecycle.TransferOwner]`), an entry of a list of named objects by its name
 * (`contexts[shop].aggregates[cart]`, `errors[wow.command.refused]`, a route by `GET /path`, a parameter by
 * `query:limit`). A list whose entries cannot be told apart by one name is walked by position (`[0]`), and a list of
 * plain values is compared whole. An entry that moved and changed nothing else is named once at its list, as
 * `order changed`. The walk is total over the trees a JSON parser reads, whose nesting it bounds: it ends in a list,
 * not in an exception, so that it never stands in for the gate's own failure. A value is cut at [VALUE_BOUND], around
 * where the two sides part.
 */
internal object BaselineDifferences {
    /** How many paths the gate's message names before it counts the rest, which its report names. */
    const val MESSAGE_BOUND: Int = 10

    /** The length at which a value is cut, with `…`. */
    const val VALUE_BOUND: Int = 60

    /** How much of a value is rendered at most, to find where two long values part. */
    private const val RENDER_LIMIT: Int = 4096

    /** How much of what two values share is shown before where they part. */
    private const val LEAD: Int = 12

    /** A side that has no value at a path. */
    const val ABSENT: String = "(absent)"

    private val MEMBER = Regex("[A-Za-z_$][A-Za-z0-9_$-]*")

    /** The members whose value names an entry of a list, tried in this order: the first both lists are keyed by wins. */
    private val KEYS: List<(Map<*, *>) -> String?> = listOf(
        { entry -> pair(entry, "in", "name", ":") },
        { entry -> pair(entry, "method", "path", " ") },
        { entry -> entry["name"] as? String },
        { entry -> entry["code"] as? String },
        { entry -> entry["aggregate"] as? String },
        { entry -> entry["model"] as? String },
    )

    /** The roots of what the framework writes into every service's Manifest: its error codes, its system commands. */
    private val FRAMEWORK_ROOTS = listOf(
        "$FRAMEWORK_ERRORS[${FrameworkCodes.PREFIX}",
        "\$defs[${FrameworkCodes.PREFIX}",
    )

    /** The top-level error codes, the framework's table: its order is the framework's too. */
    private const val FRAMEWORK_ERRORS = "errors"

    private object Absent

    /** The paths at which [recorded] differs from [built], in the order of the trees. */
    fun of(recorded: Baseline, built: Baseline): List<BaselineDifference> = of(recorded.tree(), built.tree())

    /** The paths at which the JSON tree [recorded] differs from [built]. */
    fun of(recorded: Map<String, Any?>, built: Map<String, Any?>): List<BaselineDifference> =
        mutableListOf<BaselineDifference>().also { walk("", recorded, built, it) }

    /**
     * Whether every one of [differences] lies under a member the framework writes into every service's Manifest (the
     * top-level `errors` of `wow.*` codes and their order, the `$defs` of `wow.*` system commands): most likely the
     * framework's own text or shapes changed with its version. A schema override or mix-in of the service on a type a
     * system command uses changes such a `$defs` entry too, which the sentence says.
     */
    fun frameworkOnly(differences: List<BaselineDifference>): Boolean =
        differences.isNotEmpty() && differences.all { difference ->
            difference.path == FRAMEWORK_ERRORS || FRAMEWORK_ROOTS.any { difference.path.startsWith(it) }
        }

    /**
     * The gate's sentences of [differences] of [baseline]: the first [MESSAGE_BOUND] paths, then how many more the
     * [report] names; [update] is the task that records them.
     */
    fun message(differences: List<BaselineDifference>, baseline: String, report: String, update: String): String {
        if (differences.isEmpty()) return " ${nothingShown(baseline).replaceFirstChar(Char::uppercaseChar)}"
        val more = differences.size - MESSAGE_BOUND
        return " The record would rewrite ${differences.size} path(s) of $baseline:\n" +
            differences.take(MESSAGE_BOUND).joinToString("") { "  - $it\n" } +
            (if (more > 0) "  … and $more more, every one in $report\n" else "") +
            framework(differences, update)
    }

    /** The report's section of [differences] of [baseline], every one of them; [update] is the task that records them. */
    fun report(differences: List<BaselineDifference>, baseline: String, update: String): String {
        if (differences.isEmpty()) return "Baseline differences: ${nothingShown(baseline)}\n"
        return "Baseline differences: ${differences.size} path(s) of $baseline that $update would rewrite\n" +
            differences.joinToString("") { "  - $it\n" } + framework(differences, update)
    }

    private fun nothingShown(baseline: String): String =
        "no path of $baseline differs as the record writes it, though the recorded baseline and the build differ."

    private fun framework(differences: List<BaselineDifference>, update: String): String =
        if (frameworkOnly(differences)) {
            "Only members the framework writes differ (its error codes, its system commands): most likely the " +
                "framework's own text or shapes changed with its version (a schema override of the service on a type " +
                "a system command uses changes them too); run $update to record them.\n"
        } else {
            ""
        }

    private fun walk(path: String, recorded: Any?, built: Any?, out: MutableList<BaselineDifference>) {
        if (recorded == built) return
        when {
            recorded is Map<*, *> && built is Map<*, *> -> walkObject(path, recorded, built, out)
            recorded is List<*> && built is List<*> -> walkList(path, recorded, built, out)
            else -> out += changed(path, recorded, built)
        }
    }

    private fun walkObject(path: String, recorded: Map<*, *>, built: Map<*, *>, out: MutableList<BaselineDifference>) {
        (recorded.keys + built.keys.filterNot { it in recorded.keys }).forEach { key ->
            walk(member(path, key.toString()), valueAt(recorded, key), valueAt(built, key), out)
        }
    }

    private fun walkList(path: String, recorded: List<*>, built: List<*>, out: MutableList<BaselineDifference>) {
        val keyed = KEYS.firstNotNullOfOrNull { key ->
            keyedBy(recorded, key)?.let { old -> keyedBy(built, key)?.let { new -> old to new } }
        }
        when {
            keyed != null -> walkKeyed(path, keyed.first, keyed.second, out)
            (recorded + built).any { it is Map<*, *> || it is List<*> } -> walkIndexed(path, recorded, built, out)
            else -> out += changed(path, recorded, built)
        }
    }

    private fun walkKeyed(
        path: String,
        recorded: Map<String, Any?>,
        built: Map<String, Any?>,
        out: MutableList<BaselineDifference>,
    ) {
        (recorded.keys + built.keys.filterNot { it in recorded.keys }).forEach { name ->
            walk("$path[$name]", valueAt(recorded, name), valueAt(built, name), out)
        }
        val recordedOrder = recorded.keys.filter { it in built.keys }
        val builtOrder = built.keys.filter { it in recorded.keys }
        if (recordedOrder != builtOrder) {
            out += BaselineDifference(path, "order changed: ${contrast(recordedOrder, builtOrder)}")
        }
    }

    private fun walkIndexed(path: String, recorded: List<*>, built: List<*>, out: MutableList<BaselineDifference>) {
        for (index in 0 until maxOf(recorded.size, built.size)) {
            walk("$path[$index]", recorded.getOrElse(index) { Absent }, built.getOrElse(index) { Absent }, out)
        }
    }

    /** The entries of [list] by their names, when every one is an object that [key] names by a name of its own. */
    private fun keyedBy(list: List<*>, key: (Map<*, *>) -> String?): Map<String, Any?>? {
        val keyed = LinkedHashMap<String, Any?>()
        list.forEach { entry ->
            val name = (entry as? Map<*, *>)?.let(key) ?: return null
            if (keyed.put(name, entry) != null) return null
        }
        return keyed
    }

    private fun valueAt(map: Map<*, *>, key: Any?): Any? = if (map.containsKey(key)) map[key] else Absent

    private fun member(path: String, key: String): String = when {
        !MEMBER.matches(key) -> "$path[$key]"
        path.isEmpty() -> key
        else -> "$path.$key"
    }

    private fun changed(path: String, recorded: Any?, built: Any?): BaselineDifference =
        BaselineDifference(path, contrast(recorded, built))

    /**
     * `from -> to` of two values: each as JSON cut at [VALUE_BOUND], from a little before where they part when they
     * share a longer start (a sentence added to a long description, a value added to the end of a long list), so that
     * what differs shows. Two values whose JSON is the same are told apart by their types (a number read as another
     * type), or, past [RENDER_LIMIT], by saying so.
     */
    private fun contrast(recorded: Any?, built: Any?): String {
        val from = render(recorded)
        val to = render(built)
        if (from == to) {
            val note = if (from.length > RENDER_LIMIT) {
                "differ past the first $RENDER_LIMIT characters"
            } else {
                "${typeOf(recorded)} -> ${typeOf(built)}"
            }
            return "${cut(from)} -> ${cut(to)} ($note)"
        }
        val parting = from.commonPrefixWith(to).length
        if (parting < VALUE_BOUND - LEAD) return "${cut(from)} -> ${cut(to)}"
        val start = parting - LEAD
        return "…${cut(from.substring(start))} -> …${cut(to.substring(start))}"
    }

    private fun cut(text: String): String =
        if (text.length > VALUE_BOUND) text.substring(0, VALUE_BOUND - 1) + "…" else text

    private fun typeOf(value: Any?): String = value?.let { it::class.simpleName } ?: "null"

    /** [value] as JSON, up to a little past [RENDER_LIMIT]; [ABSENT] for no value. */
    private fun render(value: Any?): String {
        if (value === Absent) return ABSENT
        return StringBuilder().also { append(it, value) }.toString()
    }

    /** Appends [value] as JSON to [out], stopping once [out] is past [RENDER_LIMIT]: a large subtree is cut anyway. */
    private fun append(out: StringBuilder, value: Any?) {
        when {
            out.length > RENDER_LIMIT -> return
            value is String -> appendString(out, value)
            value is Map<*, *> -> appendEntries(out, value.entries, '{', '}') { entry ->
                appendString(out, entry.key.toString())
                out.append(':')
                append(out, entry.value)
            }

            value is Collection<*> -> appendEntries(out, value, '[', ']') { append(out, it) }
            else -> out.append(value.toString())
        }
    }

    private fun <T> appendEntries(out: StringBuilder, entries: Collection<T>, open: Char, close: Char, each: (T) -> Unit) {
        out.append(open)
        entries.forEachIndexed { index, entry ->
            if (out.length > RENDER_LIMIT) return
            if (index > 0) out.append(',')
            each(entry)
        }
        out.append(close)
    }

    private fun appendString(out: StringBuilder, value: String) {
        out.append('"')
        value.forEach { char ->
            if (out.length > RENDER_LIMIT) return
            when {
                char == '"' || char == '\\' -> out.append('\\').append(char)
                char == '\n' -> out.append("\\n")
                char < ' ' -> out.append("\\u%04x".format(char.code))
                else -> out.append(char)
            }
        }
        out.append('"')
    }

    private fun pair(entry: Map<*, *>, first: String, second: String, separator: String): String? {
        val left = entry[first] as? String ?: return null
        val right = entry[second] as? String ?: return null
        return "$left$separator$right"
    }
}
