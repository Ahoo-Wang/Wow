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

package me.ahoo.wow.query

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.error.QueryBusyException
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryOutOfRangeException
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryAuditTrail
import me.ahoo.wow.query.observe.QueryLogObserver
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.observe.QueryObserverFailures
import me.ahoo.wow.query.observe.audits
import me.ahoo.wow.query.observe.isolated
import me.ahoo.wow.query.observe.started
import me.ahoo.wow.query.observe.trackedQueryObserver
import me.ahoo.wow.query.policy.ReadDeniedException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.state.InvalidStateReadException
import me.ahoo.wow.query.state.StateNotFoundException
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.redacted
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory

class QueryObserversTest {
    private val aggregate = AggregateType("context", "aggregate")
    private val ref = QueryModelRef.Snapshot(aggregate)

    @Test
    fun `a delegate that throws an Error does not stop the other delegates`() {
        val calls = mutableListOf<String>()
        val broken = object : QueryObserver {
            override val audits: Boolean = true
            override fun onComplete(ref: QueryModelRef, queryType: QueryType) = TODO()
            override fun onError(ref: QueryModelRef, queryType: QueryType, error: Throwable) = TODO()
            override fun onCancel(ref: QueryModelRef, queryType: QueryType) = TODO()
            override fun onAudit(audit: QueryAudit) = TODO()
        }
        val recording = object : QueryObserver {
            override val audits: Boolean = true
            override fun onComplete(ref: QueryModelRef, queryType: QueryType) {
                calls += "complete"
            }

            override fun onError(ref: QueryModelRef, queryType: QueryType, error: Throwable) {
                calls += "error"
            }

            override fun onCancel(ref: QueryModelRef, queryType: QueryType) {
                calls += "cancel"
            }

            override fun onAudit(audit: QueryAudit) {
                calls += "audit"
            }
        }
        val composite = QueryObserver.of(listOf(broken, recording))
        composite.audits.assert().isTrue()

        composite.onComplete(ref, QueryType.LIST)
        composite.onError(ref, QueryType.LIST, IllegalStateException())
        composite.onCancel(ref, QueryType.LIST)
        composite.onAudit(
            QueryAuditTrail(ref, QueryType.LIST, Unit, QueryCaller.IN_PROCESS).audit(QueryAudit.Outcome.COMPLETE)
        )

        calls.assert().containsExactly("complete", "error", "cancel", "audit")
    }

    @Test
    fun `only the delegates that audit see an audit`() {
        val audited = mutableListOf<String>()
        fun observer(name: String, audits: Boolean) = object : QueryObserver {
            override val audits: Boolean = audits
            override fun onAudit(audit: QueryAudit) {
                audited += name
            }
        }
        val composite = QueryObserver.of(listOf(observer("quiet", false), observer("auditing", true)))
        composite.onAudit(
            QueryAuditTrail(ref, QueryType.COUNT, Unit, QueryCaller.IN_PROCESS).audit(QueryAudit.Outcome.ERROR)
        )
        audited.assert().containsExactly("auditing")
        QueryObserver.of(listOf(observer("quiet", false), observer("other", false))).audits.assert().isFalse()
    }

    @Test
    fun `none and a single observer need no composite`() {
        QueryObserver.of(emptyList()).assert().isSameAs(QueryObserver.NONE)
        val single = QueryLogObserver()
        QueryObserver.of(listOf(single)).assert().isSameAs(single)
        QueryObserver.NONE.audits.assert().isFalse()
        QueryObserver.NONE.onComplete(ref, QueryType.LIST)
        QueryObserver.NONE.onError(ref, QueryType.LIST, IllegalStateException())
        QueryObserver.NONE.onCancel(ref, QueryType.LIST)
        QueryObserver.NONE.onAudit(
            QueryAuditTrail(ref, QueryType.LIST, Unit, QueryCaller.IN_PROCESS).audit(QueryAudit.Outcome.CANCEL)
        )
    }

    @Test
    fun `a cancellation or a virtual machine error escapes the isolation`() {
        val cancelling = object : QueryObserver {
            override fun onComplete(ref: QueryModelRef, queryType: QueryType) =
                throw CancellationException("cancelled")
        }
        assertThrows<CancellationException> { cancelling.isolated { onComplete(ref, QueryType.LIST) } }
        val exhausted = object : QueryObserver {
            override fun onComplete(ref: QueryModelRef, queryType: QueryType) =
                throw OutOfMemoryError("exhausted")
        }
        assertThrows<OutOfMemoryError> { exhausted.isolated { onComplete(ref, QueryType.LIST) } }

        val overflowing = object : QueryObserver {
            override fun start(ref: QueryModelRef, queryType: QueryType): Observation =
                throw StackOverflowError("deep")

            override fun onComplete(ref: QueryModelRef, queryType: QueryType) =
                throw StackOverflowError("deep")
        }
        overflowing.started(ref, QueryType.LIST).assert().isSameAs(Observation.NONE)
        overflowing.isolated { onComplete(ref, QueryType.LIST) }
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `trackedQueryObserver records start, observation, and callback failures including nested composites`() {
        val failures = QueryObserverFailures()
        failures.failures.assert().isEqualTo(0L)
        failures.lastFailure.assert().isNull()

        val failingStart = object : QueryObserver {
            override fun start(ref: QueryModelRef, queryType: QueryType): Observation =
                throw IllegalStateException("secret start boom")
        }
        val failingObservation = object : QueryObserver {
            override fun start(ref: QueryModelRef, queryType: QueryType): Observation = object : Observation {
                override fun outcome(outcome: ObservedOutcome) = throw IllegalArgumentException("secret outcome")
                override fun failed(error: Throwable) = throw UnsupportedOperationException("secret failed")
                override fun end() = throw ArithmeticException("secret end")
            }
        }
        val failingCallbacks = object : QueryObserver {
            override val audits: Boolean = true
            override fun onComplete(ref: QueryModelRef, queryType: QueryType) =
                throw IllegalStateException("secret complete")

            override fun onAudit(audit: QueryAudit) = throw IndexOutOfBoundsException("secret audit")
        }
        // Nested QueryObserver.of(...) and QueryObserver.NONE are flattened into the same failure counter.
        val nested = QueryObserver.of(listOf(failingStart, failingObservation))
        val tracked = trackedQueryObserver(listOf(QueryObserver.NONE, nested, failingCallbacks), failures)

        val observation = tracked.started(ref, QueryType.LIST)
        failures.failures.assert().isEqualTo(1L)
        failures.lastFailure.assert().isEqualTo(IllegalStateException::class.java.name)

        observation.outcome(ObservedOutcome.OK)
        observation.failed(RuntimeException("query failed"))
        observation.end()
        failures.failures.assert().isEqualTo(4L)
        failures.lastFailure.assert().isEqualTo(ArithmeticException::class.java.name)

        tracked.onComplete(ref, QueryType.LIST)
        tracked.onAudit(
            QueryAuditTrail(ref, QueryType.LIST, Unit, QueryCaller.IN_PROCESS).audit(QueryAudit.Outcome.COMPLETE),
        )
        failures.failures.assert().isEqualTo(6L)
        failures.lastFailure.assert().isEqualTo(IndexOutOfBoundsException::class.java.name)
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `trackedQueryObserver records failures from observers wrapped inside a delegated QueryObserver of composite`() {
        class Wrapped(delegate: QueryObserver) : QueryObserver by delegate

        val failures = QueryObserverFailures()
        val failingStart = object : QueryObserver {
            override fun start(ref: QueryModelRef, queryType: QueryType): Observation =
                throw IllegalStateException("wrapped start")
        }
        val failingEndAndAudit = object : QueryObserver {
            override val audits: Boolean = true
            override fun start(ref: QueryModelRef, queryType: QueryType): Observation = object : Observation {
                override fun end() = throw ArithmeticException("wrapped end")
            }

            override fun onAudit(audit: QueryAudit) = throw IndexOutOfBoundsException("wrapped audit")
        }
        val wrapped = Wrapped(QueryObserver.of(listOf(failingStart, failingEndAndAudit)))
        val tracked = trackedQueryObserver(listOf(wrapped), failures)

        val observation = tracked.started(ref, QueryType.LIST)
        failures.failures.assert().isEqualTo(1L)
        failures.lastFailure.assert().isEqualTo(IllegalStateException::class.java.name)

        // End runs outside start(), verifying GuardedObservation captured the engine's counter directly.
        observation.end()
        failures.failures.assert().isEqualTo(2L)
        failures.lastFailure.assert().isEqualTo(ArithmeticException::class.java.name)

        tracked.onAudit(
            QueryAuditTrail(ref, QueryType.LIST, Unit, QueryCaller.IN_PROCESS).audit(QueryAudit.Outcome.COMPLETE),
        )
        failures.failures.assert().isEqualTo(3L)
        failures.lastFailure.assert().isEqualTo(IndexOutOfBoundsException::class.java.name)
    }

    @Test
    fun `a missing scope rejection is logged below ERROR whatever rejects it`() {
        val forbidden = object : RuntimeException("principal tags required"), QueryError {
            override val errorCode: String = QueryErrors.FORBIDDEN
            override val message: String = "principal tags required"
        }
        val errors = captureErrors {
            QueryLogObserver().onError(ref, QueryType.LIST, forbidden)
            QueryLogObserver().onError(ref, QueryType.LIST, QueryViolation.InvalidCursor.rejection())
            QueryLogObserver().onError(
                ref,
                QueryType.LIST,
                QuerySchemaValidationException(QueryViolation.UnknownField(QueryField("missing"))),
            )
            // A state read the caller got wrong, or one answered as not found (review R4-Q, Q-4, Q-5).
            QueryLogObserver().onError(
                ref,
                QueryType.STATE,
                InvalidStateReadException("'version' is a whole number from 1: '0'.", "invalid-value", "version"),
            )
            QueryLogObserver().onError(
                QueryModelRef.Events(aggregate),
                QueryType.TRACE,
                StateNotFoundException(aggregate.ref("t", "a-1"), StateNotFoundException.Reason.HIDDEN),
            )
            // A computed value past a double's range: the caller narrows its operands (400 wow.query.out-of-range).
            QueryLogObserver().onError(ref, QueryType.LIST, QueryOutOfRangeException())
            // A read authorizer refusal with an application code is still a caller rejection, logged below ERROR.
            QueryLogObserver().onError(
                ref,
                QueryType.LIST,
                ReadDeniedException("shop.clerks-only", "Only clerks may read."),
            )
        }
        errors.assert().isEmpty()
    }

    @Test
    fun `a value out of range is the caller's to narrow, logged at debug by its message and never with its cause`() {
        // The store's own error can echo the operands, record values included.
        val store = IllegalStateException("value out of range: double precision, state.amount * 1e308")
        val events = capture(null) {
            QueryLogObserver().onError(ref, QueryType.LIST, QueryOutOfRangeException(store))
        }.filter { it.loggerName == QueryLogObserver::class.java.name }
        events.map { it.level }.assert().containsExactly(Level.DEBUG)
        events.single().formattedMessage.assert().isEqualTo(
            "Query [$ref/LIST] rejected: A computed value went beyond a double's range on this backend; narrow " +
                "the operands, or compute from stored fields.",
        )
        events.single().throwableProxy.assert().isNull()
    }

    @Test
    fun `a storage that cannot be reached is logged at WARN, an outage rather than a defect`() {
        val down = IllegalStateException("Connection refused: secret-host")
        val observer = QueryLogObserver()
        val errors = captureErrors {
            observer.onError(ref, QueryType.LIST, QueryStorageUnavailableException(down))
        }
        errors.assert().isEmpty()
        val warnings = capture(Level.WARN) {
            observer.onError(ref, QueryType.LIST, QueryStorageUnavailableException(down))
            observer.onError(ref, QueryType.LIST, QueryStorageUnavailableException())
        }
        warnings.map { it.formattedMessage }.assert()
            .containsExactly("Query storage is unavailable; retry later.", "Query storage is unavailable; retry later.")
        warnings.first().throwableProxy.message.assert().isEqualTo(IllegalStateException::class.java.name)
        warnings.last().throwableProxy.assert().isNull()
    }

    @Test
    fun `a refusal is logged at debug only, its burst being the bulkhead's, and a store failure each time`() {
        val observer = QueryLogObserver()
        val failed = QueryExecutionException("Query storage failed.", IllegalStateException("driver text"))
        val events = capture(null) {
            observer.onError(ref, QueryType.LIST, QueryBusyException("main", 4))
            observer.onError(ref, QueryType.LIST, failed)
            observer.onError(ref, QueryType.LIST, QueryBusyException("main", 4))
            observer.onError(ref, QueryType.LIST, failed)
        }.filter { it.loggerName == QueryLogObserver::class.java.name }
        events.filter { it.level == Level.DEBUG }.map { it.formattedMessage }.assert()
            .containsExactly(*Array(2) { "Query [$ref/LIST] refused: store [main] is at its limit." })
        events.filter { it.level == Level.ERROR }.map { it.formattedMessage }.assert()
            .containsExactly("Query storage failed.", "Query storage failed.")
        events.filter { it.level == Level.WARN || it.level == Level.INFO }.assert().isEmpty()
    }

    @Test
    fun `a refusal writes nothing when the query log is above debug level`() {
        val logger = LoggerFactory.getLogger(QueryLogObserver::class.java) as Logger
        val level = logger.level
        logger.level = Level.INFO
        try {
            capture(null) {
                QueryLogObserver().onError(ref, QueryType.LIST, QueryBusyException("main", 4))
                QueryLogObserver().onError(ref, QueryType.LIST, QueryViolation.InvalidCursor.rejection())
            }.filter { it.loggerName == QueryLogObserver::class.java.name }.assert().isEmpty()
        } finally {
            logger.level = level
        }
    }

    @Test
    fun `a server fault is logged at ERROR with every cause message redacted`() {
        val secret = IllegalStateException("driver echoed secret-value", IllegalArgumentException("nested secret"))
        val errors = captureErrors {
            QueryLogObserver().onError(
                ref,
                QueryType.LIST,
                QueryExecutionException("Query storage failed.", secret)
            )
            QueryLogObserver().onError(ref, QueryType.LIST, QueryExecutionException("Backend count failed."))
            QueryLogObserver().onError(ref, QueryType.LIST, IllegalStateException("MARKER-QUERY-SECRET"))
        }
        errors.map { it.formattedMessage }.assert()
            .containsExactly(
                "Query storage failed.",
                "Backend count failed.",
                "Query [$ref/LIST] failed with java.lang.IllegalStateException.",
            )
        val cause = errors.first().throwableProxy
        cause.message.assert().isEqualTo(IllegalStateException::class.java.name)
        cause.cause.message.assert().isEqualTo(IllegalArgumentException::class.java.name)
        errors.first().throwableProxy.stackTraceElementProxyArray.assert().isNotEmpty()
        errors[1].throwableProxy.assert().isNull()
        errors[2].throwableProxy.message.assert().isEqualTo(IllegalStateException::class.java.name)
        errors[2].throwableProxy.stackTraceElementProxyArray.assert().isNotEmpty()
        errors[2].formattedMessage.assert().doesNotContain("MARKER-QUERY-SECRET")
    }

    @Test
    fun `a redacted cause chain stops at a cycle and at its depth bound`() {
        val looping = IllegalStateException("loop")
        val self = object : RuntimeException("self") {
            override val cause: Throwable get() = this
        }
        self.redacted().cause.assert().isNull()
        var deep: Throwable = looping
        repeat(40) { deep = IllegalStateException("level $it", deep) }
        generateSequence(deep.redacted()) { it.cause }.count().assert().isEqualTo(17)
    }

    private fun captureErrors(block: () -> Unit): List<ILoggingEvent> = capture(Level.ERROR, block)

    /**
     * The events of [level] (of every level when null) logged while [block] runs. The root logger takes any thread's events, which may arrive
     * while they are read, so they are read under the appender's lock, which each append takes.
     */
    private fun capture(level: Level?, block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            block()
            synchronized(appender) { appender.list.toList() }.filter { level == null || it.level == level }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }
}
