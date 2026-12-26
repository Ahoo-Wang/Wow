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

package me.ahoo.wow.http.matrix.corpus

import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.matrix.MatrixKey
import tools.jackson.databind.JsonNode

/** What every accepted case is asked, by what of the node reads its declaration. */
internal enum class CorpusColumn(override val key: String) : MatrixKey {
    /** The build's schema describes the JSON Wow writes of the class: it admits each value and declares each name. */
    SCHEMA("schema"),

    /** What Wow writes of an instance reads back as an equal one. */
    ROUND_TRIP("round-trip"),

    /** A read shows no marked value, and all that is not marked. */
    READ("read"),

    /** A read by a caller that may see `DISPLAY` values shows them, and no other marked one. */
    READ_REVEALED("read-revealed"),

    /** A sink publishes no marked value, masked or proved to conform. */
    PUBLISHED("published"),

    /** A sink that publishes `DISPLAY` values publishes them, and no other marked one. */
    PUBLISHED_REVEALED("published-revealed"),
}

/** What is wrong with the answers of [case] in [column], for each of its instances; nothing when the contract holds. */
internal fun problemsOf(case: AcceptedCase, column: CorpusColumn): List<String> {
    val judge: (CorpusInstance) -> List<String> = when (column) {
        CorpusColumn.SCHEMA -> SchemaContract(case)::problemsOf
        CorpusColumn.ROUND_TRIP -> RoundTripContract(case)::problemsOf
        CorpusColumn.READ -> ReadContract(case, reveals = false)::problemsOfRead
        CorpusColumn.READ_REVEALED -> ReadContract(case, reveals = true)::problemsOfRead
        CorpusColumn.PUBLISHED -> ReadContract(case, reveals = false)::problemsOfPublished
        CorpusColumn.PUBLISHED_REVEALED -> ReadContract(case, reveals = true)::problemsOfPublished
    }
    return case.instances.flatMap { instance ->
        val which = if (instance.isSparse) "the sparse instance" else "the full instance"
        judge(instance).map { "$which: $it" }
    }
}

/** The JSON Wow writes of an instance against the schema the build completed for its class. */
private class SchemaContract(private val case: AcceptedCase) {
    fun problemsOf(instance: CorpusInstance): List<String> {
        val defs = case.manifest.defs
        val state = WowJson.mapper.readTree(StateJson.mapper.writeValueAsString(instance.value))
        if (!case.isCommand) return described("the state", state, defs) + asGiven("the state", state, instance)
        val body = CommandBodyJson.tree(instance.value)
        // An ordinary write leaves the write-only values out, required or not: the schema describes it but for that.
        return described("the command's body", body, defs) + asGiven("the command's body", body, instance) +
            described("the command as a state writes it", state, DeclaredNames.withoutWriteOnlyRequired(defs))
    }

    private fun described(what: String, json: JsonNode, defs: Map<String, Any?>): List<String> =
        DeclaredNames.violations(json, case.schema, defs).map { "the schema refuses $what: $it" } +
            DeclaredNames.undeclared(json, case.schema, defs).map { "the schema does not declare $it of $what" }

    /** The full instance is written as the fixture's hand-written JSON: what is checked holds every name and value. */
    private fun asGiven(what: String, json: JsonNode, instance: CorpusInstance): List<String> =
        if (instance.isSparse || json == instance.given) {
            emptyList()
        } else {
            listOf("$what is $json, not ${instance.given}")
        }
}

/** What Wow writes of an instance, read again. */
private class RoundTripContract(private val case: AcceptedCase) {
    private val writeOnly = case.leaves.filter { it.protection == Protection.WRITE_ONLY }

    fun problemsOf(instance: CorpusInstance): List<String> {
        val state = StateJson.mapper.writeValueAsString(instance.value)
        if (!case.isCommand) return equal(StateJson.mapper.readValue(state, case.type), instance)
        val body = WowJson.mapper.readValue(CommandBodyJson.text(instance.value), case.type)
        val ordinary = listOf(state, WowJson.mapper.writeValueAsString(instance.value))
        return equal(body, instance) + ordinary.flatMap(::hiddenIn)
    }

    private fun equal(read: Any, instance: CorpusInstance): List<String> =
        if (read == instance.value) emptyList() else listOf("reads back as another instance")

    private fun hiddenIn(text: String): List<String> =
        LeakOracle.findings(text, writeOnly, reveals = false).map { "an ordinary write holds $it" } +
            writeOnly.filter { "\"${it.wireName}\"" in text }.map { "an ordinary write names ${it.wireName}" }
}

/** What a node answers and publishes of an instance, to a caller that may see `DISPLAY` values or not ([reveals]). */
private class ReadContract(private val case: AcceptedCase, private val reveals: Boolean) {
    private val reads = CaseReads(case)
    private val displayed = case.leaves.filter { it.protection == Protection.DISPLAY }

    /** Whether the reads answer the command null whole, its note with it. */
    private val isNulled = case.case.isAnsweredNull

    fun problemsOfRead(instance: CorpusInstance): List<String> = reads.payloads.flatMap { payload ->
        val answer = reads.read(payload, instance, reveals)
        val note = answer.at(payload.note)
        val kept = when {
            isNulled -> answer.at("/command").isNull
            else -> note.isString && note.stringValue() == CorpusJson.NOTE
        }
        val lost = if (kept) emptyList() else listOf("does not answer what is not marked as it is: $answer")
        (control(payload, instance) + judged(answer.toString(), instance) + lost).map { "$payload $it" }
    }

    fun problemsOfPublished(instance: CorpusInstance): List<String> {
        val notes = if (isNulled) 0 else reads.payloads.size
        val published = reads.published(instance, reveals).flatMap { text ->
            val kept = text.split(CorpusJson.NOTE).size - 1
            val lost = if (kept == notes) emptyList() else listOf("holds $kept notes, not $notes: $text")
            judged(text, instance) + lost
        }.map { "the record $it" }
        return published + reads.payloads.flatMap { payload ->
            (control(payload, instance) + unproved(payload, instance)).map { "$payload $it" }
        }
    }

    /** The stored text holds what the masks are to take: every sentinel of a full instance, none of a sparse one. */
    private fun control(payload: Payload, instance: CorpusInstance): List<String> {
        val held = LeakOracle.findings(reads.stored(payload, instance), case.leaves, reveals = false)
        val expected = if (instance.isSparse) emptySet() else LeakOracle.every(case.leaves)
        return if (held == expected) emptyList() else listOf("is stored with $held, not $expected")
    }

    private fun judged(text: String, instance: CorpusInstance): List<String> {
        val isShown = reveals && !isNulled && !instance.isSparse
        val shown = if (isShown) LeakOracle.every(displayed) else emptySet()
        val missing = shown - LeakOracle.findings(text, displayed, reveals = false)
        return LeakOracle.findings(text, case.leaves, reveals).map { "leaks $it" } +
            missing.map { "does not reveal $it" }
    }

    /** A payload published as its own text has nothing in it the masks would take: the proof and the masks agree. */
    private fun unproved(payload: Payload, instance: CorpusInstance): List<String> {
        if (!reads.conforms(payload, reveals)) return emptyList()
        if (payload == Payload.SCHEDULE) return listOf("conforms, though its command is another node's JSON")
        val leaks = LeakOracle.findings(reads.stored(payload, instance), case.leaves, reveals)
        val changed = reads.changed(payload, instance, reveals)
        return leaks.map { "conforms, yet its text holds $it" } +
            listOfNotNull(changed?.let { "conforms, yet the masks change its text to $it" })
    }
}
