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

package me.ahoo.wow.http.problem

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.Manifest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * A problem's title is the same for every occurrence of its code (RFC 9457, #7528): a domain code's description as a
 * context declares it, whichever context the route resolves in, and the reason phrase when the Manifest gives none.
 */
class ProblemTitlesTest {
    /**
     * Two contexts: `sales` declares `sales.order.late` alone, both declare `shared.agreed` alike and `shared.split`
     * with two descriptions, and `stock` declares `shared.bare` with none.
     */
    private val statuses = ErrorStatuses(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "sales",
                    errors = listOf(
                        ErrorManifest("sales.order.late", 409, "The order is late."),
                        ErrorManifest("shared.agreed", 422, "Agreed by both."),
                        ErrorManifest("shared.split", 409, "Split, as sales says."),
                    ),
                ),
                ContextManifest(
                    "stock",
                    errors = listOf(
                        ErrorManifest("shared.agreed", 422, "Agreed by both."),
                        ErrorManifest("shared.split", 409, "Split, as stock says."),
                        ErrorManifest("shared.bare", 409),
                    ),
                ),
            ),
            errors = FrameworkErrors.ALL,
        ),
    )

    @ParameterizedTest(name = "{0} in {1}: {3}")
    @CsvSource(
        nullValues = ["-"],
        value = [
            // A code its context declares, in that context, in another one, and where the route has none.
            "sales.order.late, sales, 409, The order is late.",
            "sales.order.late, stock, 409, The order is late.",
            "sales.order.late, -, 409, The order is late.",
            // A code two contexts declare alike: the same description everywhere.
            "shared.agreed, stock, 422, Agreed by both.",
            "shared.agreed, -, 422, Agreed by both.",
            // A code two contexts declare with two descriptions: each context's own; with no context to decide, the
            // reason phrase, since neither is the code's.
            "shared.split, sales, 409, 'Split, as sales says.'",
            "shared.split, stock, 409, 'Split, as stock says.'",
            "shared.split, -, 409, Conflict",
            // A code declared with no description, and one nothing declares: the reason phrase.
            "shared.bare, stock, 409, Conflict",
            "nobody.declares, -, 422, Unprocessable Content",
            "nobody.declares, sales, 410, Gone",
        ],
    )
    fun `a domain code's title should be its description wherever it is answered`(
        code: String,
        context: String?,
        status: Int,
        title: String,
    ) {
        statuses.title(code, context, status).assert().isEqualTo(title)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(value = [FrameworkCodes.COMMAND_BUSY, FrameworkCodes.STORAGE_UNAVAILABLE])
    fun `a framework code's title should be its catalog's, in any context`(code: String) {
        listOf("sales", "stock", null).map { statuses.title(code, it, 500) }.distinct()
            .assert().containsExactly(FrameworkErrors.TITLES.getValue(code))
    }
}
