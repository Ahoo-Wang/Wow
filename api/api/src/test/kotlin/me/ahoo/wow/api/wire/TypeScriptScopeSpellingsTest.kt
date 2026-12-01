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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.CrossTenant
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The `Wow-Scope` spellings of the targets a TypeScript client names, and what the node reads each as, which
 * `typescript/wow-client`'s `test/scopeSpellings.test.ts` holds its `formatScope` to: the target is the TypeScript
 * `TargetScope` (a member absent where the Kotlin target leaves it out, `null` where it names none), the header is
 * what [ScopeHeader.format] writes for it (every tenant's bare token `*` written by hand, since [ScopeHeader.format]
 * refuses a tenant `*`), and the reading is what [ScopeHeader.parse] (on a query route,
 * [ScopeHeader.parseQuery]) gives, stated here by hand and checked against the reader. So a target that names only a
 * tenant is held to keep the sender's own scope (a reading of no scope, #7498) in both languages, and so are the view
 * store's reserved scopes, which name an owner.
 *
 * Regenerate the fixture, never edit it by hand:
 * `./gradlew :api:test --tests "*TypeScriptScopeSpellingsTest" --rerun -Dwow-test.snapshot.update=true`.
 */
class TypeScriptScopeSpellingsTest {
    /** A target as a client names it, and what the node reads its header as: [reads], across [crossTenant]. */
    private class Spelling(
        val name: String,
        val target: TargetScope,
        val reads: TargetScope = target,
        val crossTenant: CrossTenant? = null,
    ) {
        /**
         * What the client writes: [ScopeHeader.format], or for every tenant the bare token `*` beside the scope, which
         * no Kotlin client writes and the TypeScript client writes for a tenant of `*`.
         */
        val header: String
            get() = if (crossTenant == null) {
                ScopeHeader.format(target)
            } else {
                listOfNotNull(
                    "${ScopeHeader.TENANT}=${ScopeHeader.ALL_TENANTS}",
                    target.scope?.let { ScopeHeader.format(TargetScope(scope = it)) },
                ).joinToString(", ")
            }
    }

    /**
     * A spelling no writer writes and the reader refuses: the [target] a client refuses to write, when there is one, and
     * the [header] the node refuses to read.
     */
    private class Refusal(val name: String, val target: TargetScope?, val header: String)

    companion object {
        private val FIXTURE: Path =
            Path.of("..", "..", "typescript", "wow-client", "test", "fixtures", "scope-spellings.json")

        private val SPELLINGS = listOf(
            Spelling("a tenant alone keeps the sender's own owner and space", TargetScope("t2")),
            Spelling("a tenant with no owner and no space", TargetScope("t2", Scope.NONE)),
            Spelling("no owner and no space in the sender's own tenant", TargetScope(scope = Scope.NONE)),
            Spelling("an owner alone, with no space", TargetScope(scope = Scope("u1"))),
            Spelling("a space alone, with no owner", TargetScope(scope = Scope(spaceId = "s1"))),
            Spelling("a tenant, an owner and a space", TargetScope("t2", Scope("u1", "s1"))),
            Spelling("quotes and backslashes escaped", TargetScope("t\"2", Scope("u\\1"))),
            Spelling("an id with a space and a quote, still a string", TargetScope("acme corp", Scope("o\"neil"))),
            // #7700: an id a string cannot hold, outside printable ASCII, is a Display String of its UTF-8.
            Spelling("an owner outside printable ASCII, a Display String", TargetScope(scope = Scope("张三"))),
            Spelling(
                "a tenant outside printable ASCII, its quote and percent sign escaped and its backslash itself",
                TargetScope("café 50%\"\\"),
            ),
            // Every tenant is the bare token *, which the TypeScript client writes for a tenantId of '*'.
            Spelling(
                "every tenant on a query route, in the sender's own owner and space",
                TargetScope(ScopeHeader.ALL_TENANTS),
                reads = TargetScope(),
                crossTenant = CrossTenant.ALL,
            ),
            Spelling(
                "every tenant on a query route, with no owner and no space",
                TargetScope(ScopeHeader.ALL_TENANTS, Scope.NONE),
                reads = TargetScope(scope = Scope.NONE),
                crossTenant = CrossTenant.ALL,
            ),
            // @ahoo-wang/wow-view-store's SHARED_SCOPE and SYSTEM_SCOPE: each names an owner, so neither changed.
            Spelling("view store: the shared views", TargetScope(scope = Scope("(shared)"))),
            Spelling("view store: the stored system views", TargetScope("(platform)", Scope("(system)"))),
        )

        private val REFUSALS = listOf(
            Refusal(
                "an id holding a control character",
                TargetScope(scope = Scope(spaceId = "a\tb")),
                "space=%\"a%09b\"",
            ),
            // U+2028 and U+2029 break a line in most viewers, as a line feed does.
            Refusal("an id holding a line separator", TargetScope(scope = Scope("a\u2028b")), "owner=%\"a%e2%80%a8b\""),
            Refusal("an id holding a paragraph separator", TargetScope("t\u2029"), "tenant=%\"t%e2%80%a9\""),
            Refusal("a tenant * spelt as a string", null, "tenant=\"*\""),
            Refusal("a tenant * spelt as a Display String", null, "tenant=%\"*\""),
            Refusal("a tenant list holding *", null, "tenant=(\"t1\" \"*\")"),
        )

        /** [value] as a JSON string: a quote, a backslash, a control character and a line separator escaped. */
        private fun json(value: String?): String = value?.let { text ->
            text.map { char ->
                when {
                    char == '"' || char == '\\' -> "\\$char"
                    char.isISOControl() || char == '\u2028' || char == '\u2029' -> "\\u%04x".format(char.code)
                    else -> char.toString()
                }
            }.joinToString("", "\"", "\"")
        } ?: "null"

        /** [target] as the TypeScript `TargetScope` names it: a member left out absent, one of none `null`. */
        private fun clientTarget(target: TargetScope): String {
            val members = buildList {
                target.tenantId?.let { add("\"tenantId\": ${json(it)}") }
                target.scope?.let { scope ->
                    if (scope == Scope.NONE) {
                        add("\"ownerId\": null")
                        add("\"spaceId\": null")
                    } else {
                        scope.ownerId?.let { add("\"ownerId\": ${json(it)}") }
                        scope.spaceId?.let { add("\"spaceId\": ${json(it)}") }
                    }
                }
            }
            return members.joinToString(", ", "{ ", " }")
        }

        private fun reading(spelling: Spelling): String {
            val scope = spelling.reads.scope?.let { scope ->
                val owner = json(scope.ownerId)
                "{ \"ownerId\": $owner, \"spaceId\": ${json(scope.spaceId)} }"
            }
            val crossTenant = spelling.crossTenant?.let { across ->
                across.tenantIds?.sorted()?.joinToString(", ", "[", "]") { json(it) } ?: json(ScopeHeader.ALL_TENANTS)
            }
            return "{ \"tenantId\": ${json(spelling.reads.tenantId)}, \"scope\": ${scope ?: "null"}" +
                crossTenant?.let { ", \"crossTenant\": $it" }.orEmpty() + " }"
        }

        private fun render(): String = buildString {
            append("{\n")
            append("  \"source\": \"api TypeScriptScopeSpellingsTest: ScopeHeader.format of each target, but ")
            append("every tenant's bare token *, written by hand since format refuses a tenant *, and what ")
            append("ScopeHeader reads it as; a scope of null is the sender's own\",\n")
            append("  \"spellings\": [\n")
            append(
                SPELLINGS.joinToString(",\n") { spelling ->
                    "    {\n" +
                        "      \"name\": ${json(spelling.name)},\n" +
                        "      \"target\": ${clientTarget(spelling.target)},\n" +
                        "      \"header\": ${json(spelling.header)},\n" +
                        "      \"reads\": ${reading(spelling)}\n" +
                        "    }"
                },
            )
            append("\n  ],\n")
            append("  \"refusals\": [\n")
            append(
                REFUSALS.joinToString(",\n") { refusal ->
                    "    {\n" +
                        "      \"name\": ${json(refusal.name)},\n" +
                        "      \"target\": ${refusal.target?.let(::clientTarget) ?: "null"},\n" +
                        "      \"header\": ${json(refusal.header)}\n" +
                        "    }"
                },
            )
            append("\n  ]\n}\n")
        }
    }

    @Test
    fun `each spelling should read as the target it states`() {
        SPELLINGS.forEach { spelling ->
            val header = spelling.header
            ScopeHeader.parseQuery(header).assert().describedAs(spelling.name)
                .isEqualTo(ScopeHeader.QueryTarget(spelling.reads, spelling.crossTenant))
            if (spelling.crossTenant == null) {
                ScopeHeader.parse(header).assert().describedAs(spelling.name).isEqualTo(spelling.reads)
            }
        }
    }

    @Test
    fun `each refusal should be refused by the reader, and its target by the writer`() {
        REFUSALS.forEach { refusal ->
            assertThrows<IllegalArgumentException>(refusal.name) { ScopeHeader.parseQuery(refusal.header) }
            refusal.target?.let { target ->
                assertThrows<IllegalArgumentException>(refusal.name) { ScopeHeader.format(target) }
            }
        }
    }

    @Test
    fun `the fixture should hold the spellings the TypeScript client writes`() {
        val actual = render()
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            FIXTURE.writeText(actual)
        }
        FIXTURE.readText().assert()
            .describedAs(
                "Regenerate $FIXTURE with ./gradlew :api:test --tests \"*TypeScriptScopeSpellingsTest\" --rerun " +
                    "-Dwow-test.snapshot.update=true, then make typescript/wow-client follow until its " +
                    "scopeSpellings.test.ts passes.",
            )
            .isEqualTo(actual)
    }
}
