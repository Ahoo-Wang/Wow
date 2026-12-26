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

package me.ahoo.wow.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdLimits
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WaitHeader
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.api.wire.WowStreamEvents
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.query.QueryStreams
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.spi.json.JsonReadFailure
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Locale

/**
 * The HTTP API reference (`documentation/docs/{en,zh}/reference/http.md`) stays held to the routes, headers,
 * wait grammar, SSE end reasons, problem shape, aggregate id limits and framework error codes this module serves:
 * a renamed header, path, error code, status or limit fails here instead of drifting silently.
 */
class HttpReferenceTest {
    private val root: File = generateSequence(File("").canonicalFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").isFile }

    private val pages: Map<String, String> = LOCALES.associateWith { locale ->
        File(root, "documentation/docs/$locale/reference/http.md").readText()
    }

    @Test
    fun `both locales document every public, lifecycle, schedule, read, service and ops route`() {
        val lifecycleSegments = listOf(
            Lifecycle.RESTORE_AGGREGATE,
            Lifecycle.TRANSFER_OWNER,
            Lifecycle.TRANSFER_SPACE,
        ).map(CommandRoutes::segment)
        val schedulePrefix = "${CommandRoutes.SYSTEM_SEGMENT_PREFIX}${ScheduleJobs.COMPONENT}."
        val scheduleSegments = listOf(
            ScheduleJobs.ENABLE_JOB,
            ScheduleJobs.RESCHEDULE_JOB,
            ScheduleJobs.DISABLE_JOB,
        ).map { CommandRoutes.segment(it).removePrefix(schedulePrefix) }
        val rebuildSegment = CommandRoutes.segment(SnapshotRebuilds.REBUILD_SNAPSHOT)

        val expectedSnippets = listOf(
            "POST /<context>/<aggregate>/${CommandRoutes.ID}/<command>",
            "POST /<context>/<aggregate>/<command>",
            "${CommandRoutes.DELETE} /<context>/<aggregate>/${CommandRoutes.ID}",
            "${CommandRoutes.DELETE} /<context>/<aggregate>",
            "POST /<context>/<aggregate>/$rebuildSegment",
            "POST /<context>/${ScheduleJobs.AGGREGATE}/${CommandRoutes.ID}/wow.schedule.<command>",
            "GET /<context>/<aggregate>/${CommandRoutes.ID}/${WowPaths.STATE}",
            "?${WowPaths.VERSION}=",
            "?${WowPaths.AT}=",
            "?${WowPaths.MIN_VERSION}=",
            "GET /<context>/<aggregate>/${CommandRoutes.ID}/${WowPaths.STATE}/${WowPaths.TRACE}",
            "?${WowPaths.FROM}=",
            "?${WowPaths.TO}=",
            "?${WowPaths.LIMIT}=",
            "POST /<context>/<aggregate>/snapshot/query",
            "POST /<context>/<aggregate>/events/query",
            "POST ${WowPaths.DATASETS}/<context>/<dataset>/query",
            "GET ${WowPaths.DATASETS}",
            "GET ${WowPaths.MANIFEST}",
            "GET ${WowPaths.OPENAPI}",
            OpsPaths.PARKED,
            "GET ${OpsPaths.SUBSCRIPTIONS}",
            "POST ${OpsPaths.QUERY_INDEXES}/drop-unplanned",
            OpsPaths.SCHEDULES,
            "run-job",
            "fire-timer",
        ) + lifecycleSegments.map { "POST /<context>/<aggregate>/${CommandRoutes.ID}/$it" } + scheduleSegments

        val missing = pages.flatMap { (locale, text) ->
            expectedSnippets.filter { it !in text }.map { "$locale: missing route or parameter '$it'" }
        }
        missing.assert().describedAs(missing.joinToString("\n")).isEmpty()
    }

    @Test
    fun `both locales document every Wow header and list no unknown Wow header`() {
        val internalHeaders = setOf(WowHeaders.CALL, WowHeaders.REVEAL, WowHeaders.SERVICE)
        val responseHeaders = setOf(WowHeaders.ETAG, WowHeaders.REBUILDING, "Cache-Control", "Retry-After")
        val standardRequestHeaders = setOf(
            WowHeaders.IF_MATCH,
            "If-None-Match",
            "Accept: text/event-stream",
            "Last-Event-ID",
            "traceparent",
            "tracestate",
            "baggage",
        )
        val expectedHeaders = PublicRequests.KNOWN + internalHeaders + responseHeaders + standardRequestHeaders
        val validWowHeaders = (PublicRequests.KNOWN + internalHeaders + WowHeaders.REBUILDING).toSet() +
            listOf(
                DevelopmentHeaders.USER,
                DevelopmentHeaders.OWNER,
                DevelopmentHeaders.ROLES,
                DevelopmentHeaders.TENANT,
                DevelopmentHeaders.APP,
            )

        val problems = pages.flatMap { (locale, text) ->
            val missing = expectedHeaders
                .filter { "`$it`" !in text }
                .map { "$locale: missing header `$it`" }
            val unknown = WOW_HEADER_SPAN.findAll(text)
                .map { it.groupValues[1] }
                .distinct()
                .filter { it !in validWowHeaders && it !in EXAMPLE_TYPO_HEADERS }
                .map { "$locale: unknown Wow-* header `$it`" }
                .toList()
            missing + unknown
        }
        problems.assert().describedAs(problems.joinToString("\n")).isEmpty()
    }

    @Test
    fun `wait grammar, SSE events, problem members, JSON failure codes and aggregate id limits agree with code`() {
        val hops = listOf("accepted", "committed", "snapshot", "queryable", "handled(sub)")
        // Verify every documented hop actually parses with WaitHeader.
        hops.forEach { hop -> WaitHeader.parse(hop).hops.assert().hasSize(1) }

        val sseTokens = listOf(
            WowStreamEvents.ROW,
            WowStreamEvents.ERROR,
            QueryStreams.END,
            QueryStreams.COMPLETE,
            QueryStreams.HOLD_EXPIRED,
            QueryStreams.NODE_STOPPING,
            QueryStreams.PERMIT_RECLAIMED,
            ": keep-alive",
        )
        val problemMembers = listOf(
            "type",
            "code",
            "status",
            "title",
            "detail",
            "violations",
            Problem.RETRY,
            "result",
            Problem.VERSION,
        )
        val reservedAndKept = listOf("instance", "requestId", "traceId", "errors")
        // Verify every documented reserved/kept extension name is stripped by Problem.domainExtensions.
        Problem.domainExtensions(reservedAndKept.associateWith { "v" }).assert().isEmpty()

        val retryValues = RetryAdvice.entries.map { it.name.lowercase(Locale.ROOT).replace('_', '-') }
        val jsonReasonCodes = JsonReadFailure.Reason.entries.map { it.code }
        val limits = listOf(
            formatNumber(WaitHeader.MAX_LENGTH),
            WaitHeader.MAX_HOPS.toString(),
            AggregateIdLimits.MAX_LENGTH.toString(),
            AggregateIdLimits.MAX_BYTES.toString(),
            formatNumber(AggregateIdLimits.MAX_PATH_LENGTH),
            AggregateIdLimits.MAX_ROUTE_REST.toString(),
        )

        val expectedSpans = hops + sseTokens + problemMembers + reservedAndKept +
            listOf(Problem.ABOUT_BLANK) + retryValues + jsonReasonCodes
        val problems = pages.flatMap { (locale, text) ->
            val missingSpans = expectedSpans
                .filter { "`$it`" !in text }
                .map { "$locale: missing code span `$it`" }
            val missingPrefix = if (Problem.TYPE_PREFIX !in text) {
                listOf("$locale: missing Problem.TYPE_PREFIX '${Problem.TYPE_PREFIX}'")
            } else {
                emptyList()
            }
            val missingLimits = limits
                .filter { it !in text }
                .map { "$locale: missing documented limit '$it'" }
            missingSpans + missingPrefix + missingLimits
        }
        problems.assert().describedAs(problems.joinToString("\n")).isEmpty()
    }

    @Test
    fun `every framework error code and paired HTTP status in http md agrees with FrameworkErrors`() {
        val problems = pages.flatMap { (locale, text) ->
            val unknownCodes = ERROR_CODE_SPAN.findAll(text)
                .map { it.groupValues[1] }
                .filter(::isErrorCode)
                .distinct()
                .filter { it !in FrameworkErrors.BY_CODE }
                .map { "$locale: unknown framework error code `$it`" }
                .toList()
            val wrongStatuses = STATUS_AND_CODE.findAll(text).mapNotNull { match ->
                val status = match.groupValues[1].toInt()
                val code = match.groupValues[2]
                if (!isErrorCode(code)) return@mapNotNull null
                val error = FrameworkErrors.BY_CODE[code] ?: return@mapNotNull "$locale: unknown code $code"
                val allowed = setOf(error.status) + (EXTRA_ALLOWED_STATUSES[code] ?: emptySet())
                if (status in allowed) {
                    null
                } else {
                    "$locale: `$status $code` disagrees with FrameworkErrors status ${error.status}"
                }
            }.toList()
            unknownCodes + wrongStatuses
        }
        problems.assert().describedAs(problems.joinToString("\n")).isEmpty()
    }

    @Test
    fun `English and Chinese http md have matching tables, Wow headers and framework error codes`() {
        val en = pages.getValue("en")
        val zh = pages.getValue("zh")
        tableRowCounts(zh).assert().isEqualTo(tableRowCounts(en))
        wowHeadersOf(zh).assert().isEqualTo(wowHeadersOf(en))
        errorCodesOf(zh).assert().isEqualTo(errorCodesOf(en))
    }

    private fun wowHeadersOf(text: String): Set<String> =
        WOW_HEADER_SPAN.findAll(text).map { it.groupValues[1] }.toSet()

    private fun errorCodesOf(text: String): Set<String> =
        ERROR_CODE_SPAN.findAll(text).map { it.groupValues[1] }.filter(::isErrorCode).toSet()

    private fun tableRowCounts(text: String): List<Int> {
        val counts = mutableListOf<Int>()
        var current = 0
        for (line in text.lineSequence()) {
            if (line.startsWith("| ")) {
                current++
            } else if (current > 0) {
                counts += current
                current = 0
            }
        }
        if (current > 0) counts += current
        return counts
    }

    private fun isErrorCode(candidate: String): Boolean {
        if (NON_ERROR_PREFIXES.any { candidate.startsWith(it) }) return false
        return candidate.count { it == '.' } == 2
    }

    private fun formatNumber(value: Int): String = String.format(Locale.ROOT, "%,d", value)

    private companion object {
        val LOCALES = listOf("en", "zh")
        val WOW_HEADER_SPAN = Regex("`(Wow-[A-Za-z][A-Za-z-]*)`")
        val EXAMPLE_TYPO_HEADERS = setOf("Wow-Wiat")
        val ERROR_CODE_SPAN = Regex("`(?:\\d{3}\\s+)?(wow\\.[a-z][a-z0-9-]*(?:\\.[a-z][a-z0-9-]*)+)`")
        val STATUS_AND_CODE = Regex("(\\d{3})\\s+`?(wow\\.[a-z][a-z0-9-]*\\.[a-z][a-z0-9-]*)`?")
        val NON_ERROR_PREFIXES = listOf(
            "wow.http.",
            "wow.wait.default-",
            "wow.wait.max-",
            "wow.wait.unknown-",
            "wow.query.allow-",
            "wow.query.stream.",
            "wow.cosec.",
            "wow.lifecycle.",
            "wow.snapshot.",
            "wow.schedule.",
        )

        /** `If-Match` answers `wow.aggregate.version-mismatch` with 412 instead of its default 409. */
        val EXTRA_ALLOWED_STATUSES = mapOf(
            "wow.aggregate.version-mismatch" to setOf(412),
        )
    }
}
