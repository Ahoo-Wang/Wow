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
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.PACKAGE
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Row
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.File

/**
 * Design step 3's differential rows: over every fixture class of this module's test output, on both writers, the
 * check's answer ([UnwrittenReads]) against `main`'s ([MainUnwrittenReads]), compared exactly (the refusals, their path
 * labels and their order). A difference passes only where a row of the tables that record both answers
 * ([UnwrittenReadsModelTest]'s and the corpus tests') lists that class and writer with `main`'s answer and the check's
 * as found; every other difference fails, each named. Every difference, listed or not, is written to the module's
 * build reports by [report].
 */
class UnwrittenReadsMainDifferentialTest {
    /** [type]'s answers on [writer] where they differ: `main`'s and the check's, without the package. */
    private data class Difference(
        val type: Class<*>,
        val writer: UnwrittenReads.Writer,
        val main: List<String>,
        val now: List<String>,
    ) {
        fun listedBy(row: Row): Boolean = row.type == type && row.writer == writer && row.main == main && row.now == now

        override fun toString(): String = "${type.name.removePrefix(PACKAGE)} ${writer.name}: main $main, head $now"
    }

    companion object {
        private const val GROWING_MID = "a non-final class holding a final growing type: `main`'s walk overflows only " +
            "after building thousands of levels, and runs out of heap once an earlier overflow has left Jackson's " +
            "caches half built; UnwrittenReadsModelTest holds the check's answer, walked on a small stack"

        /** The fixtures not compared, each by name with why: `main` overflows or runs out of heap on each. */
        private val SKIPPED: Map<String, String> = mapOf(
            "UrHoldsOpenMid" to GROWING_MID,
            "UrOpenMid" to GROWING_MID,
            "WoMidAndSku" to GROWING_MID,
            "WoTwiceMid" to GROWING_MID,
            "UrHoldsDeepWriteOnly" to "a write-only value whose reader Jackson cannot build: `main` runs out of heap " +
                "or overflows, and on a command the body's own mapper overflows in CommandBodyJson for either check; " +
                "UnwrittenReadsModelTest holds the check's answer on an event",
        )

        /**
         * Each row that records `main`'s answer and the check's, with the table it is in: [UnwrittenReadsModelTest]'s
         * and the corpus tests'.
         */
        private fun rows(): List<Pair<String, Row>> = listOf(
            "UnwrittenReadsModelTest" to UnwrittenReadsModelTest.rows(),
            "UnwrittenReadsCorpusTest" to UnwrittenReadsCorpusTest.rows(),
            "UnwrittenReadsCorpusAxesTest" to UnwrittenReadsCorpusAxesTest.rows(),
            "UnwrittenReadsCorpusBoundTest" to UnwrittenReadsCorpusBoundTest.rows(),
            "UnwrittenReadsCorpusDeclaredTest" to UnwrittenReadsCorpusDeclaredTest.rows(),
            "UnwrittenReadsCorpusPlacesTest" to UnwrittenReadsCorpusPlacesTest.rows(),
            "UnwrittenReadsReaderFixesTest" to UnwrittenReadsReaderFixesTest.rows(),
        ).flatMap { (table, rows) -> rows.map { "$table.rows()" to it.get()[0] as Row } }

        /**
         * Writes every difference, listed or not, to the module's build reports, named by the Jackson the run reads
         * with: a line per class and writer, its class, writer, `main`'s answer, the check's (each answer's refusals
         * joined by ` | `), and `listed:` with the table whose row lists it ([listed]), or `UNLISTED`.
         */
        private fun report(differences: List<Difference>, listed: Map<Difference, String?>) {
            val file = File("build/reports/unwritten-reads-differential-${WowJson.mapper.version()}.tsv")
            file.parentFile.mkdirs()
            val lines = differences.map { difference ->
                listOf(
                    difference.type.name.removePrefix(PACKAGE),
                    difference.writer.name,
                    difference.main.joinToString(" | "),
                    difference.now.joinToString(" | "),
                    listed[difference]?.let { "listed:$it" } ?: "UNLISTED",
                ).joinToString("\t")
            }
            file.writeText((listOf("class\twriter\tmain\thead\tlisted") + lines).joinToString("\n", postfix = "\n"))
        }

        /** The mappers whose caches an overflow leaves a serializer half built in: each writer's, and the body's. */
        private val mappers: List<JsonMapper> = listOf(StateJson.mapper, WowJson.mapper) +
            listOf("mapper", "whole", "wholeWithTypeId").map { name ->
                CommandBodyJson::class.java.getDeclaredField(name).apply { isAccessible = true }.get(null) as JsonMapper
            }

        /** [block]'s answer from clear caches, without the package; one that throws, as its exception's class. */
        private fun answer(block: () -> List<String>): List<String> {
            mappers.forEach { it.clearCaches() }
            return runCatching(block).fold(
                { found -> found.map { it.replace(PACKAGE, "") } },
                { listOf("THROWS ${it.javaClass.simpleName}") },
            )
        }

        /** The classes compiled under [root] in this package, but the tests' own. */
        private fun classesOf(root: File): Set<String> =
            root.walkTopDown().filter { it.isFile && it.extension == "class" }
                .map { it.relativeTo(root).path.removeSuffix(".class").replace(File.separatorChar, '.') }
                .filter { it.startsWith(PACKAGE) && "Test" !in it }
                .toSet()
    }

    @Test
    fun `each fixture's answer on each writer is main's, or a row's that records both where it changed`() {
        // The Kotlin test output (this class's) and the Java test output (UcJavaInstantiated's), each class once.
        val roots = listOf(javaClass, UcJavaInstantiated::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()) }.distinct()
        val types = roots.flatMap { classesOf(it) }.distinct().sorted()
            .map { Class.forName(it, false, javaClass.classLoader) }
            .filterNot { it.isAnonymousClass || it.isSynthetic || it.isAnnotation }
            .filterNot { it.isInterface && !it.isSealed }
        val (skipped, compared) = types.partition { it.simpleName in SKIPPED }
        val differences = try {
            compared.flatMap { type ->
                UnwrittenReads.Writer.entries.mapNotNull { writer ->
                    // The check first: an overflow in `main`'s code leaves a serializer half built in Jackson's caches.
                    val now = answer { UnwrittenReads.problems("x", type, writer, WrittenModels()).map { it.what } }
                    val old = MainUnwrittenReads.Writer.valueOf(writer.name)
                    val main = answer { MainUnwrittenReads.problems("x", type, old).map { it.what } }
                    Difference(type, writer, main, now).takeIf { main != now }
                }
            }
        } finally {
            mappers.forEach { it.clearCaches() }
        }
        val rows = rows()
        val listed = differences.associateWith { difference ->
            rows.firstOrNull { (_, row) -> difference.listedBy(row) }?.first
        }
        val unlisted = differences.filter { listed[it] == null }
        report(differences, listed)
        val summary = "compared ${compared.size * UnwrittenReads.Writer.entries.size}, skipped ${skipped.size} " +
            "(${skipped.map { it.simpleName }}), differ ${differences.size}, unlisted ${unlisted.size}"
        println(summary)
        unlisted.forEach { println("UNLISTED $it") }
        skipped.size.assert().isEqualTo(SKIPPED.size)
        unlisted.map { it.toString() }.assert().describedAs(summary).isEmpty()
    }
}
