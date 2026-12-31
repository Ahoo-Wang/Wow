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

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import org.opentest4j.TestAbortedException

/**
 * Runs the case [id] of a contract, [standard] what it requires of a backend. A case the backend declares in
 * [declared] (its `semanticDivergences`) is run all the same: when the backend answers it otherwise or refuses it, a
 * known divergence of [rule], it is reported skipped as before; when it meets the standard, the declaration is stale,
 * and the case fails, naming it, so a backend's list never keeps a case it no longer diverges on. Any other failure (a
 * bug, a store out of reach or out of time) says nothing of the divergence and is the test's own. An
 * [UnsupportedOperationException] is a refusal for the backends of others that run the published TCK and refuse an
 * unsupported case directly.
 */
internal fun standard(id: String, declared: Set<String>, rule: String, standard: suspend () -> Unit) {
    if (id !in declared) {
        runBlocking { standard() }
        return
    }
    val outcome: Throwable = try {
        runBlocking { standard() }
        AssertionError("[$id] is declared as a divergence, but it meets the standard: remove it from the list.")
    } catch (diverged: AssertionError) {
        knownDivergence(id, rule, diverged)
    } catch (refused: QueryRequestException) {
        knownDivergence(id, rule, refused)
    } catch (refused: QuerySchemaValidationException) {
        // Without a violation it is a schema that does not validate: the server's fault, and no refusal of the case.
        if (refused.violation == null) refused else knownDivergence(id, rule, refused)
    } catch (refused: UnsupportedOperationException) {
        knownDivergence(id, rule, refused)
    }
    throw outcome
}

/** Reports the case [id] skipped, as `Assumptions.abort` does, with the [cause] that shows how it diverges. */
private fun knownDivergence(id: String, rule: String, cause: Throwable): TestAbortedException =
    TestAbortedException("Known divergence from the $rule: $id.", cause)

/** The rule of the filter semantics matrix ([FilterSemantics]). */
internal const val CANONICAL_SEMANTICS = "canonical semantics"

/** The rule of a date bucket's start. */
internal const val BUCKET_RULE = "bucket rule"

/** The rule of a value's order: a number by its value, a date by its instant ([SnapshotValueComparisonCases]). */
internal const val VALUE_ORDER = "value order"
