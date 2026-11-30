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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.http.CART_EMPTY
import me.ahoo.wow.http.CONTEXT
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The members a [Problem] writes, which `typescript/wow-client`'s `Problem` declares and its `test/problem.test.ts`
 * holds its type to (#7500): it fails when the committed fixture no longer lists what [Problem.members] writes on a
 * problem that has every member. A member added here changes the fixture, and the client then fails until its type
 * declares it, so a value the pages name (`version`) never lands among a client's extensions unnoticed.
 *
 * Regenerate the fixture, never edit it by hand:
 * `./gradlew :http:test --tests "*TypeScriptProblemMembersTest" --rerun -Dwow-test.snapshot.update=true`.
 */
class TypeScriptProblemMembersTest {
    companion object {
        private val FIXTURE: Path =
            Path.of("..", "..", "typescript", "wow-client", "test", "fixtures", "problem-members.json")

        /** What the fixture says wrote it. */
        private const val SOURCE: String =
            "http TypeScriptProblemMembersTest: Problem.members() of a problem with every member"

        /** A problem with every member: a rejection's, with its result, violations and version. */
        private fun everyMember(): Problem {
            val result = CommandResult(
                commandId = "cmd-1",
                requestId = "req-1",
                correlationId = "cmd-1",
                ref = AggregateType(CONTEXT, "cart").ref("t", "c-1"),
                hop = Hop.committed(CONTEXT),
                function = FunctionInfo(FunctionKind.COMMAND, CONTEXT, "cart", "Checkout"),
                status = CommandResult.Status.REJECTED,
                error = ErrorInfo(CART_EMPTY, "The cart is empty."),
                signalTime = 1L,
            )
            return Problem(
                status = 409,
                title = "Conflict",
                detail = "The cart is empty.",
                code = CART_EMPTY,
                violations = listOf(Violation("items", "not-empty", "must not be empty")),
                result = result,
                version = 3,
            )
        }

        private fun render(): String = buildString {
            append("{\n")
            append("  \"source\": \"$SOURCE\",\n")
            append("  \"members\": [\n")
            append(everyMember().members().keys.joinToString(",\n") { "    \"$it\"" })
            append("\n  ]\n}\n")
        }
    }

    @Test
    fun `the fixture should list the members a problem writes, which the TypeScript client declares`() {
        val actual = render()
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            FIXTURE.writeText(actual)
        }
        FIXTURE.readText().assert()
            .describedAs(
                "Regenerate $FIXTURE with ./gradlew :http:test --tests \"*TypeScriptProblemMembersTest\" --rerun " +
                    "-Dwow-test.snapshot.update=true, then make typescript/wow-client's Problem follow until its " +
                    "problem.test.ts passes.",
            )
            .isEqualTo(actual)
    }
}
