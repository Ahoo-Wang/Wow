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

package me.ahoo.wow.architecture

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Guards Article 7 (`documentation/designs/principles.md`, line 93): no catch block across published main modules may
 * silently swallow a failure or only log it without recording it elsewhere or being explicitly allowlisted
 * ([LogOnlyCatchRules]).
 */
class LogOnlyCatchRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `published main sources should have no unlisted log-only or silent catches and no stale allowlist entries`() {
        val scan = LogOnlyCatchRules.scan(repositoryRoot)
        // Completeness floors: prove the scanner actually traverses the repository instead of passing vacuously.
        (scan.filesScanned >= 1500).assert()
            .describedAs("Expected >= 1500 main Kotlin files scanned, got ${scan.filesScanned}")
            .isTrue()
        (scan.catchesScanned >= 1000).assert()
            .describedAs("Expected >= 1000 catch clauses scanned, got ${scan.catchesScanned}")
            .isTrue()
        LogOnlyCatchRules.violations(repositoryRoot).assert()
            .describedAs("Record the failure in reply/ledger/health/metrics, or document where it is recorded instead.")
            .isEmpty()
    }

    @Test
    fun `negative control should flag empty, log-only, branch-log, conditional-throw, custom-logger, and fallback catches`(
        @TempDir root: File,
    ) {
        val project = WowProject("sample", "sample")
        val file = "sample/src/main/kotlin/me/ahoo/wow/sample/SilentCatches.kt"
        File(root, file).apply {
            parentFile.mkdirs()
            writeText(SYNTHETIC_CATCHES_SOURCE)
        }
        LogOnlyCatchRules.violations(root, listOf(project), emptyMap(), emptyMap()).assert().containsExactly(
            "$file (badBracelessIfLog): 1 log-only/silent catch(es), expected 0",
            "$file (badConditionalLogAndReturn): 1 log-only/silent catch(es), expected 0",
            "$file (badConditionalThrowThenLog): 1 log-only/silent catch(es), expected 0",
            "$file (badCustomLoggerAndVal): 1 log-only/silent catch(es), expected 0",
            "$file (badEmpty): 1 log-only/silent catch(es), expected 0",
            "$file (badIfElseLogEmptyList): 1 log-only/silent catch(es), expected 0",
            "$file (badLogAndEmptyFlow): 1 log-only/silent catch(es), expected 0",
            "$file (badLogAndNullFallback): 1 log-only/silent catch(es), expected 0",
            "$file (badLogOnly): 1 log-only/silent catch(es), expected 0",
            "$file (badLogWithFatalAndActive): 1 log-only/silent catch(es), expected 0",
            "$file (badThrottledDedupLog): 1 log-only/silent catch(es), expected 0",
            "$file (badWhenLogEmptyList): 1 log-only/silent catch(es), expected 0",
        )
    }

    @Test
    fun `negative control should judge braced when branches, vals computed for the log, and early returns before a throw`(
        @TempDir root: File,
    ) {
        flaggedFunctions(root, SYNTHETIC_BRANCHES_SOURCE).assert().containsExactly(
            "badBracedWhen",
            "badBracedWhenNestedSubject",
            "badBranchValueBesideRecordedOne",
            "badBroadTypeFilterBeforeThrow",
            "badEarlyReturnBeforeThrow",
            "badLogOnceFlag",
            "badMixedRecordAndLogOnlyBranch",
            "badMultiLineReasonVal",
            "badReasonVal",
            "badScopeCallLog",
            "badUnrelatedMapRemove",
        )
    }

    @Test
    fun `negative control should flag guards without a log and silent neutral fallbacks of broad types`(
        @TempDir root: File,
    ) {
        flaggedFunctions(root, SYNTHETIC_SILENT_SOURCE).assert().containsExactly(
            "badCancellationGuardAlone",
            "badFatalGuardAlone",
            "badFatalValGuardAlone",
            "badFlagFilterAlone",
            "badMixedGuardAlone",
            "badRecordsFatalAlone",
            "badSilentEmptyList",
            "badSilentFalseOfTimeout",
            "badSilentNull",
            "badSilentNullAfterGuards",
            "badSilentTypedEmptyMap",
        )
    }

    @Test
    fun `broad types should cover roots, clients' roots, timeouts, and unavailability, and no parser's exception`() {
        listOf(
            "Exception", "Throwable", "RuntimeException", "SQLException", "MongoException", "IOException",
            "ElasticsearchException", "ExecutionException", "TimeoutException", "TimeoutCancellationException",
            "StorageUnavailableException", "TransportUnavailableException",
        ).filterNot(LogOnlyCatchRules::isBroad).assert().isEmpty()
        listOf("NumberFormatException", "DateTimeParseException", "IllegalArgumentException", "JacksonException")
            .filter(LogOnlyCatchRules::isBroad).assert().isEmpty()
    }

    /** The functions of [source] with a flagged catch, each once, in the order of their names. */
    private fun flaggedFunctions(root: File, source: String): List<String> {
        File(root, "sample/src/main/kotlin/me/ahoo/wow/sample/Catches.kt").apply {
            parentFile.mkdirs()
            writeText(source)
        }
        val flagged = LogOnlyCatchRules.scan(root, listOf(WowProject("sample", "sample"))).flaggedCounts
        flagged.values.filter { it != 1 }.assert().isEmpty()
        return flagged.keys.map { it.second }.sorted()
    }

    @Test
    fun `stale entries, blank justifications, overlapping entries, and untracked defects should fail`(
        @TempDir root: File,
    ) {
        val project = WowProject("sample", "sample")
        val file = "sample/src/main/kotlin/me/ahoo/wow/sample/AllowlistChecks.kt"
        File(root, file).apply {
            parentFile.mkdirs()
            writeText("package me.ahoo.wow.sample\nfun one() { try { work() } catch (_: Exception) { } }\n")
        }
        LogOnlyCatchRules.violations(
            root,
            listOf(project),
            allowed = mapOf(
                (file to "one") to LogOnlyCatchRules.AllowedSite(1, LogOnlyCatchRules.RecordedIn.HEALTH, "   "),
                (file to "gone") to LogOnlyCatchRules.AllowedSite(1, LogOnlyCatchRules.RecordedIn.HEALTH, "node health"),
            ),
            tracked = mapOf(
                (file to "one") to LogOnlyCatchRules.TrackedDefect(1, "missing issue link"),
            ),
        ).assert().containsExactly(
            "$file (gone): 0 log-only/silent catch(es), stale allowlist expects 1",
            "$file (one): allowlist entry must name where the failure is recorded",
            "$file (one): listed in both ALLOWED_CATCHES and TRACKED_DEFECTS",
            "$file (one): tracked defect entry must reference a GitHub issue (#N)",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"

        val SYNTHETIC_CATCHES_SOURCE = """
            package me.ahoo.wow.sample

            private val workerLogger = KotlinLogging.logger {}

            class SilentCatches {
                // catch (e: Exception) { logger.warn(e) { "ignored comment" } }
                val doc = "catch (e: Exception) { logger.error(e) { \"ignored template ${'$'}{"inner"}\" } }"

                fun badEmpty() {
                    try { work() } catch (_: Exception) {
                        // comment only
                    }
                }

                fun badLogOnly() {
                    try { work() } catch (e: Exception) {
                        logger.warn(e) { "failed" }
                    }
                }

                fun badLogWithFatalAndActive() {
                    try { work() } catch (e: Throwable) {
                        Fatals.fatalIn(e)?.let { throw it }
                        currentCoroutineContext().ensureActive()
                        log.error(e) { "still log only" }
                    }
                }

                fun badConditionalLogAndReturn() {
                    try { work() } catch (e: Exception) {
                        if (logger.isDebugEnabled()) {
                            logger.debug(e) { "only logged" }
                        }
                        return
                    }
                }

                fun badThrottledDedupLog() {
                    try { work() } catch (e: Exception) {
                        val key = Pair("op", e.javaClass.name)
                        if (loggedFailures.add(key)) {
                            logger.warn(e) { "throttled warn" }
                        }
                    }
                }

                fun badIfElseLogEmptyList(warn: Boolean): List<String> = try {
                    work()
                } catch (e: Exception) {
                    if (warn) {
                        logger.warn(e) { "warn" }
                    } else {
                        logger.info(e) { "info" }
                    }
                    return emptyList()
                }

                fun badWhenLogEmptyList(flag: Boolean): List<String> = try {
                    work()
                } catch (e: Exception) {
                    when {
                        flag -> logger.warn(e) { "a" }
                        else -> logger.debug(e) { "b" }
                    }
                    return emptyList()
                }

                fun badBracelessIfLog(flag: Boolean) {
                    try { work() } catch (e: Exception) {
                        if (flag) logger.warn(e) { "braceless" }
                    }
                }

                fun badConditionalThrowThenLog(throwOnFailure: Boolean) {
                    try { work() } catch (e: Exception) {
                        if (throwOnFailure) throw e
                        logger.warn(e) { "fallthrough log only" }
                    }
                }

                fun badCustomLoggerAndVal() {
                    try { work() } catch (e: Exception) {
                        val detail = e.javaClass.simpleName
                        workerLogger.warn { detail }
                    }
                }

                fun badLogAndNullFallback(): Any? = try {
                    parse()
                } catch (e: Exception) {
                    this.logger.debug(e) { "falling back" }
                    null
                }

                fun badLogAndEmptyFlow(): Any {
                    try {
                        parse()
                    } catch (_: IllegalStateException) {
                        logger.warn { "falling back to empty flow" }
                        return emptyFlow()
                    }
                    return Unit
                }

                fun goodRethrow() {
                    try { work() } catch (e: Exception) {
                        logger.warn(e) { "rethrowing" }
                        throw IllegalStateException("failed", e)
                    }
                }

                fun goodFilteredRethrowNoLog() {
                    try { work() } catch (e: MongoException) {
                        if (!e.isDuplicateKey()) throw e
                    }
                }

                fun goodRecordHealth() {
                    try { work() } catch (e: Exception) {
                        logger.warn(e) { "recording" }
                        health.recordFailure(e)
                    }
                }

                fun goodReturnProblem(): Any {
                    return try { work() } catch (e: Exception) {
                        logger.warn(e) { "answering problem" }
                        Problem("wow.failed")
                    }
                }

                fun goodReturnStringMessage(): String = try {
                    parse()
                } catch (e: Exception) {
                    "invalid body: ${'$'}{e.message}"
                }
            }
        """.trimIndent()

        /** Ways through a body: branches in braces, vals only the log reads, and answers given from within a branch. */
        val SYNTHETIC_BRANCHES_SOURCE = """
            package me.ahoo.wow.sample

            class Branches {
                fun badBracedWhen() {
                    try { work() } catch (e: Exception) {
                        when (e) {
                            is IllegalStateException -> { logger.warn(e) { "a" } }
                            else -> { logger.error(e) { "b" } }
                        }
                    }
                }

                fun badBracedWhenNestedSubject() {
                    try { work() } catch (e: Exception) {
                        when (rootOf(e.cause ?: e)) {
                            is IllegalStateException -> {
                                logger.warn(e) { "a" }
                            }
                            else -> {
                                logger.error(e) { "b" }
                            }
                        }
                    }
                }

                fun badReasonVal() {
                    try { work() } catch (e: Exception) {
                        val reason = failureReason(e); val types = setOf(addressOf(e))
                        logger.warn(e) { "${'$'}reason ${'$'}types" }
                    }
                }

                fun badMultiLineReasonVal() {
                    try { work() } catch (e: Exception) {
                        val reason =
                            failureReason(e)
                                ?.trim()
                                ?: "unknown"
                        logger.warn(e) { reason }
                    }
                }

                fun badEarlyReturnBeforeThrow(skipDenied: Boolean): Pair<Int, Long>? = try {
                    work()
                } catch (failure: SQLException) {
                    if (skipDenied && failure.sqlState == DENIED) {
                        log.warn("Skipped {}.", failure.message)
                        return null
                    }
                    throw IllegalStateException("unreadable", failure)
                }

                fun badBranchValueBesideRecordedOne(retries: Boolean): Any? = try {
                    work()
                } catch (e: Exception) {
                    if (retries) {
                        logger.warn(e) { "again later" }
                        null
                    } else {
                        Problem(e)
                    }
                }

                fun badScopeCallLog() {
                    try { work() } catch (e: Exception) {
                        e.message?.let { text -> logger.warn { text } }
                    }
                }

                fun badLogOnceFlag(): Any? = try {
                    work()
                } catch (e: MongoException) {
                    if (unwatched) {
                        logger.debug(e) { "again" }
                    } else {
                        unwatched = true
                        logger.warn(e) { "first" }
                    }
                    null
                }

                fun badUnrelatedMapRemove(peer: String) {
                    try { work() } catch (e: Exception) {
                        seenPeers.remove(peer)
                        logger.warn(e) { "greet failed" }
                    }
                }

                fun badMixedRecordAndLogOnlyBranch(flag: Boolean) {
                    try { work() } catch (e: Exception) {
                        if (flag) health.recordFailure(e) else logger.warn(e) { "only logged" }
                    }
                }

                fun badBroadTypeFilterBeforeThrow(): Any? = try {
                    work()
                } catch (e: Exception) {
                    if (e is StorageUnavailableException) return null
                    throw e
                }

                fun goodStateAssignmentWithLog() {
                    try { work() } catch (e: Exception) {
                        degraded = "unreachable"
                        logger.warn(e) { "degraded" }
                    }
                }

                fun goodNonNullScopeCallRecording(): Any = try {
                    work()
                } catch (e: Exception) {
                    logger.debug(e) { "retrying" }
                    attempt.run { id -> entries.park(id) }
                }

                fun goodEarlyReturnThatRecords(): Any? = try {
                    work()
                } catch (e: Exception) {
                    if (e.isDenied()) {
                        logger.warn(e) { "denied" }
                        health.recordFailure(e)
                        return null
                    }
                    throw e
                }

                fun goodEarlyReturnOfProblem(): Any? = try {
                    work()
                } catch (e: Exception) {
                    if (e.isDenied()) {
                        logger.warn(e) { "denied" }
                        return "denied: ${'$'}{e.message}"
                    }
                    throw e
                }

                fun goodWhenThatRecords() {
                    try { work() } catch (e: Exception) {
                        when (rootOf(e)) {
                            is IllegalStateException -> { ledger.park(e) }
                            else -> { health.recordFailure(e) }
                        }
                    }
                }

                fun goodValThatRecords() {
                    try { work() } catch (e: Exception) {
                        val entry =
                            ledger.park(e)
                        logger.warn(e) { "parked as ${'$'}entry" }
                    }
                }
            }
        """.trimIndent()

        /** Catches without a log: a guard alone, or a neutral answer, with the narrow and filtered ones that may. */
        val SYNTHETIC_SILENT_SOURCE = """
            package me.ahoo.wow.sample

            class Silent {
                fun badFatalGuardAlone() {
                    try { work() } catch (e: Throwable) { if (Fatals.isFatal(e)) throw e }
                }

                fun badCancellationGuardAlone() {
                    try { work() } catch (e: Exception) { if (e is CancellationException) throw e }
                }

                fun badMixedGuardAlone() {
                    try { work() } catch (e: Throwable) {
                        if (e is CancellationException || Fatals.fatalIn(e) != null) {
                            throw e
                        }
                        currentCoroutineContext().ensureActive()
                    }
                }

                fun badFatalValGuardAlone() {
                    try { work() } catch (e: Throwable) {
                        val fatal = Fatals.fatalIn(e)
                        if (fatal != null) throw fatal
                    }
                }

                fun badRecordsFatalAlone() {
                    try { work() } catch (e: Throwable) {
                        NodeFatals.recordIfFatal(coroutineContext, e)
                        rethrowIfFatal(e)
                    }
                }

                fun badFlagFilterAlone(throwOnFailure: Boolean) {
                    try { work() } catch (e: Exception) { if (throwOnFailure) throw e }
                }

                fun badSilentNull(): Any? = try { work() } catch (_: Exception) { null }

                fun badSilentEmptyList(): List<Any> = try { work() } catch (_: MongoException) { emptyList() }

                fun badSilentTypedEmptyMap(): Map<String, Int> = try {
                    work()
                } catch (_: java.sql.SQLException) {
                    return emptyMap<String, Int>()
                }

                fun badSilentFalseOfTimeout(): Boolean = try {
                    work()
                } catch (_: StorageTimeoutException) {
                    false
                }

                fun badSilentNullAfterGuards(): Any? = try {
                    work()
                } catch (
                    @Suppress("TooGenericExceptionCaught") // Whatever it is.
                    failure: Throwable,
                ) {
                    Fatals.fatalIn(failure)?.let { throw it }
                    null
                }

                fun goodNarrowParse(text: String): Int? = try { text.toInt() } catch (_: NumberFormatException) { null }

                fun goodStoreFilter() {
                    try { work() } catch (e: MongoException) { if (!e.isAlreadyExists()) throw e }
                }

                fun goodStoreFilterByCode(): Any? = try {
                    work()
                } catch (e: MongoException) {
                    val code = e.code
                    if (Fatals.isFatal(e)) throw e
                    if (code != NAMESPACE_EXISTS) throw e
                    null
                }

                fun goodStoreFilterReturningFirst(): Any? = try {
                    work()
                } catch (e: SQLException) {
                    if (e.sqlState == UNDEFINED_TABLE) return null
                    throw e
                }
            }
        """.trimIndent()
    }
}
