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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.generate.ShadowComparison
import org.junit.jupiter.api.Test

/** Verifies [ShadowComparison]'s diff detection, formatting, known-difference filtering, and truncation (#8862). */
class ShadowSchemaGeneratorTest {
    @Test
    fun `require passes when maps hold equal schemas regardless of keyword order`() {
        val victools = mapOf(
            "a.Item" to mapOf(
                "type" to "object",
                "properties" to mapOf("b" to mapOf("type" to "integer"), "a" to mapOf("type" to "string")),
                "required" to listOf("a", "b"),
            ),
        )
        val model = mapOf(
            "a.Item" to mapOf(
                "required" to listOf("a", "b"),
                "properties" to mapOf("a" to mapOf("type" to "string"), "b" to mapOf("type" to "integer")),
                "type" to "object",
            ),
        )
        ShadowComparison.differences(victools, model).assert().isEmpty()
        ShadowComparison.require(victools, model)
    }

    @Test
    fun `differences reports missing, extra, keyword, list, and value mismatches`() {
        val victools = mapOf(
            "a.OnlyVictools" to mapOf("type" to "string"),
            "a.KeywordDiff" to mapOf("type" to "object", "additionalProperties" to true),
            "a.ExtraKeyword" to mapOf("type" to "string"),
            "a.ListItemDiff" to mapOf("required" to listOf("a", "b")),
            "a.ListSizeDiff" to mapOf("required" to listOf("a")),
            "a.ValueDiff" to mapOf("type" to "integer"),
        )
        val model = mapOf(
            "a.OnlyModel" to mapOf("type" to "string"),
            "a.KeywordDiff" to mapOf("type" to "object"),
            "a.ExtraKeyword" to mapOf("type" to "string", "format" to "uuid"),
            "a.ListItemDiff" to mapOf("required" to listOf("a", "c")),
            "a.ListSizeDiff" to mapOf("required" to listOf("a", "b")),
            "a.ValueDiff" to mapOf("type" to "string"),
        )
        val diffs = ShadowComparison.differences(victools, model)
        diffs.map { it.place to it.what }.assert().containsExactly(
            "a.ExtraKeyword/format" to "only the model writes it",
            "a.KeywordDiff/additionalProperties" to "only victools writes it",
            "a.ListItemDiff/required/1" to "they differ",
            "a.ListSizeDiff/required" to "they differ",
            "a.OnlyModel" to "the model defines it, victools does not",
            "a.OnlyVictools" to "victools defines it, the model does not",
            "a.ValueDiff/type" to "they differ",
        )
        val error = runCatching { ShadowComparison.require(victools, model) }.exceptionOrNull()
        error.assert().isInstanceOf(IllegalStateException::class.java)
        error!!.message.assert().contains("in 7 of 7 definitions", "a.ValueDiff/type: they differ")
    }

    @Test
    fun `require filters known differences and truncates output past twenty definitions`() {
        val victools = (1..25).associate { i -> "a.T$i" to mapOf("type" to "string") }
        val model = (1..25).associate { i -> "a.T$i" to mapOf("type" to "integer") }
        val allKnown = (1..25).mapTo(HashSet()) { i -> "a.T$i/type" }
        ShadowComparison.require(victools, model, known = allKnown)

        val error = runCatching { ShadowComparison.require(victools, model) }.exceptionOrNull()
        error.assert().isInstanceOf(IllegalStateException::class.java)
        error!!.message.assert().contains("in 25 of 25 definitions", "and 5 more")
    }
}
