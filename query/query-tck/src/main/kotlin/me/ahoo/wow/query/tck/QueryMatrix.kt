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

package me.ahoo.wow.query.tck

import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryRequestException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * What a cell of the query backends' matrix (#7612) gives, compared by value: the rows a query answers, a refusal of
 * it, or a failure of the store, which no rule passes.
 *
 * No case is added within 10.x, so a `when` over it may name every case.
 */
internal sealed interface QueryAnswer {
    /** The rows, in order, each its canonical text ([canonical]). */
    data class Rows(val rows: List<String>) : QueryAnswer

    /** A refusal, by its framework code and the code of the rule it breaks. */
    data class Refused(val errorCode: String, val code: String) : QueryAnswer

    /** A failure of the store or of the backend's own code, by its code or its class. */
    data class Failed(val code: String) : QueryAnswer
}

/** The answer [block] gives: its rows, or the refusal or failure it throws. */
@Suppress("TooGenericExceptionCaught")
internal suspend fun answerOf(block: suspend () -> List<String>): QueryAnswer = try {
    QueryAnswer.Rows(block())
} catch (refused: QueryRequestException) {
    QueryAnswer.Refused(refused.errorCode, refused.code)
} catch (failed: Exception) {
    val error = failed as? QueryError
    if (error != null && error.errorCode in REQUEST_CODES) {
        QueryAnswer.Refused(error.errorCode, error.violations.firstOrNull()?.code.orEmpty())
    } else {
        QueryAnswer.Failed(error?.errorCode ?: failed.javaClass.name)
    }
}

/** [answer] as one line of a row that holds several queries' answers. */
internal fun outcome(answer: QueryAnswer): String = when (answer) {
    is QueryAnswer.Rows -> answer.rows.toString()
    is QueryAnswer.Refused -> "refused ${answer.code}"
    is QueryAnswer.Failed -> "failed ${answer.code}"
}

/** The framework codes of a refused request (400), as against a failure of the store or the backend. */
private val REQUEST_CODES = setOf(QueryErrors.INVALID, QueryErrors.MALFORMED)

/**
 * [node] as text, its numbers by their value (`10.50` and `10.5` alike, `10.430000000000001` itself), its fields by
 * name: two backends that answer the same value write the same text.
 */
internal fun canonical(node: JsonNode): String = when {
    node is ObjectNode -> node.propertyNames().sorted().joinToString(",", "{", "}") { "$it:${canonical(node.get(it))}" }
    node.isArray -> node.values().joinToString(",", "[", "]") { canonical(it) }
    node.isNumber -> BigDecimal(node.asString()).stripTrailingZeros().toPlainString()
    else -> node.toString()
}

/** A row of a spec's matrix, by its stable key. */
internal class QueryMatrixRow(val key: String)

/**
 * Runs the cell of [row]: [answer] judged against [expected]; a cell [outOfContract] names is not judged. A store
 * failure passes no rule.
 */
internal fun matrixCell(
    row: QueryMatrixRow,
    expected: QueryAnswer,
    outOfContract: String? = null,
    answer: () -> QueryAnswer,
) {
    if (outOfContract != null) return
    val given = answer()
    if (given is QueryAnswer.Failed || given != expected) {
        throw AssertionError("[${row.key}] expected $expected, answered $given")
    }
}
