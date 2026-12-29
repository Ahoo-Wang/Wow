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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.subscription.FailureDescription
import me.ahoo.wow.spi.subscription.FailureDescription.Companion.code
import me.ahoo.wow.spi.subscription.FailureDescription.Companion.name
import me.ahoo.wow.spi.subscription.FailureDescription.Companion.path
import me.ahoo.wow.spi.subscription.FailureDescription.Companion.phrase
import me.ahoo.wow.spi.subscription.FailureDescription.Companion.type
import me.ahoo.wow.spi.subscription.FailureDescription.PathSegment
import me.ahoo.wow.spi.truncateUtf16
import tools.jackson.core.JacksonException
import tools.jackson.core.exc.StreamReadException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.exc.UnrecognizedPropertyException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.ServiceLoader

/**
 * The reason a parked aggregate records for a failure (`ParkedAggregate.reason`), which an operator reads and which
 * leaves the service through the ops routes, the park webhook and the ops context: what failed, never a value it
 * failed on (#6588). The failure's stack trace stays in the node's log, naming the aggregate, the subscription and the
 * version it parked at, and its messages with it unless a describer knows any of it ([forLog]).
 *
 * A reason is the failure's class name, then, after `: `, what is known of it, then each of at most [MAX_CAUSES] of
 * its causes, `caused by` its class name and what is known of it, separated by `; `:
 *
 * ```text
 * me.ahoo.wow.kernel.UnreadableEventException: event 'shop.order.Placed' revision 1 not readable;
 *   caused by tools.jackson.databind.exc.MismatchedInputException: cannot read 'quantity' as int
 * ```
 *
 * What is known of a failure is:
 *
 * - the message of one whose message is written for a caller ([isForCallers]: a [WowProblemException], a command's
 *   rejection, a decide function's [RejectedException], a [HandlingRejectedException]), which the caller already reads,
 *   and so nothing it should not see;
 * - else the description the first of [describers] gives ([FailureDescriber], built from the failure's structured
 *   fields); a describer that throws anything but a fatal error, an [Error] or its own cancellation included,
 *   describes nothing and is logged ([ExtensionFailures]);
 * - else nothing: the class name alone.
 *
 * The class name comes first, so the type an operator groups the entries by is the text before the first `: `, as the
 * ops context's `errorType` and the console read it. A reason is at most [MAX_LENGTH] characters.
 */
@InternalWowApi
class FailureReasons(private val describers: List<FailureDescriber>) {
    private val extensions = ExtensionFailures("failure describer")

    /** The reason [failure] parks an aggregate with. */
    fun reasonOf(failure: Throwable): String {
        val links = generateSequence(failure) { it.cause }.take(1 + MAX_CAUSES).distinct().toList()
        val causes = links.drop(1).map { cause -> "caused by ${linkOf(cause)}" }
        val told = listOfNotNull(known(failure)) + causes
        val name = failure.javaClass.name
        return (if (told.isEmpty()) name else "$name: ${told.joinToString("; ")}").truncateUtf16(MAX_LENGTH)
    }

    /**
     * [failure] as the node's log takes it: a copy without its messages ([redacted]: the class names, the stack traces,
     * the causes and the suppressed throwables stay) when one of [describers] describes it, a cause of it or anything
     * suppressed in it, since the raw message of a store, a codec or a client may quote the value that failed, and one
     * that wraps it may quote it again; else [failure] itself, so a handler's own exception keeps its message. The line
     * that logs it names what a copy leaves out by its [reasonOf].
     *
     * What only names what it wraps decides nothing by itself ([namesItsCause]), nor does a failure whose message is
     * written for a caller ([isForCallers]): their causes and suppressed throwables do. A failure of more than
     * [MAX_LOGGED] throwables is logged as a copy, since not all of it was looked at.
     */
    fun forLog(failure: Throwable): Throwable = if (isDescribed(failure)) failure.redacted() else failure

    private fun isDescribed(failure: Throwable): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val left = ArrayDeque<Throwable>()
        left += failure
        while (left.isNotEmpty()) {
            val next = left.removeFirst()
            if (seen.add(next)) {
                val decides = !namesItsCause(next) && !isForCallers(next)
                if (seen.size > MAX_LOGGED || decides && descriptionOf(next) != null) return true
                next.cause?.let { left += it }
                left += next.suppressed
            }
        }
        return false
    }

    /**
     * Whether [failure] is the kernel's own word that an event did not read or upgrade, whose message quotes no value:
     * what is behind it, a codec's failure or an application's `@Upgrade` that threw, is its cause.
     */
    private fun namesItsCause(failure: Throwable): Boolean =
        failure is UnreadableEventException || failure is PeerUpgradeException

    /** [failure]'s class name, then what is known of it. */
    private fun linkOf(failure: Throwable): String {
        val name = failure.javaClass.name
        return known(failure)?.let { "$name: $it" } ?: name
    }

    /** What is known of [failure]: its message when written for a caller, else its description; null for neither. */
    private fun known(failure: Throwable): String? =
        if (isForCallers(failure)) failure.message?.takeIf { it.isNotBlank() } else descriptionOf(failure)?.text

    /** The first description of [failure] a describer gives; one that throws describes nothing (#7537). */
    private fun descriptionOf(failure: Throwable): FailureDescription? = describers.firstNotNullOfOrNull { describer ->
        extensions.consulted(describer) { it.describe(failure) }
    }

    @InternalWowApi
    companion object {
        /** The causes a reason names at most, after the failure itself. */
        const val MAX_CAUSES: Int = 3

        /** The longest reason, in characters. */
        const val MAX_LENGTH: Int = 1000

        /** The throwables of a failure [forLog] looks at, itself, its causes and those suppressed. */
        private const val MAX_LOGGED = 64

        /**
         * The describers of the modules on the classpath (`ServiceLoader`, from a module's
         * `META-INF/services/me.ahoo.wow.spi.subscription.FailureDescriber`), in the order of their class names, as
         * [FailureClassification.MODULES] are found.
         */
        val MODULES: List<FailureDescriber> by lazy { modulesOf(FailureReasons::class.java.classLoader) }

        /** The modules' describers [classLoader] finds, as [MODULES] are found. */
        fun modulesOf(classLoader: ClassLoader): List<FailureDescriber> =
            ServiceLoader.load(FailureDescriber::class.java, classLoader).sortedBy { it.javaClass.name }

        /** The modules' describers, then the built-in ones: no application's. */
        val DEFAULT: FailureReasons by lazy { of() }

        /**
         * The [application]'s describers, then the [modules]', then the caller's [own] (the runtime's), then the
         * built-in ones ([KernelDescriptions], [JacksonDescriptions]): the first that describes a failure decides.
         */
        fun of(
            application: List<FailureDescriber> = emptyList(),
            own: List<FailureDescriber> = emptyList(),
            modules: List<FailureDescriber> = MODULES,
        ): FailureReasons = FailureReasons(application + modules + own + KernelDescriptions + JacksonDescriptions)

        /**
         * Whether [failure]'s message is written for a caller, who reads it anyway: an answer of a service
         * ([WowProblemException]), a command's rejection ([CommandRejectedException]), a decide function's
         * ([RejectedException]), and a handling that ended in one ([HandlingRejectedException]).
         */
        fun isForCallers(failure: Throwable): Boolean =
            failure is WowProblemException || failure is CommandRejectedException ||
                failure is RejectedException || failure is HandlingRejectedException
    }
}

/** The words of the kernel's descriptions. */
internal enum class KernelPhrase {
    EVENT,
    REVISION,
    NOT_READABLE,
    IS_NEWER_THAN_REVISION,
    THIS_MODEL_READS,
    IS_UNKNOWN_IN,
    TIMED_OUT_AFTER,
    MS,
    SCHEDULE,
    HISTORY_NOT_CONTIGUOUS_EXPECTED_VERSION,
    GOT,
    ITS_UPGRADE_FROM_REVISION,
    WHICH_THE_CLASS,
    CARRIES_THREW,
    FIX_IT_IN_THE_PRODUCERS_API_TAKE_IT_THEN_RETRY,
    THE_LOG_ENDS_AT_VERSION,
    BEFORE_ITS_SNAPSHOT_OF_VERSION,
}

/**
 * The kernel's own failures, described from their fields: an event the kernel cannot read ([UnreadableEventException],
 * by its name and revision; what it could not read is its cause's), an attempt past its timeout
 * ([HandlerTimeoutException]), a stored schedule's rule this node cannot step through
 * ([UnreadableScheduleRuleException], by its key and the part that fails, never the rule's text), and a log history
 * whose stream versions are not contiguous ([NonContiguousHistoryException], by its expected and actual versions), and
 * a log that ends before its aggregate's snapshot ([SnapshotPastLogException], by the version of each), and
 * an upgrade an event's class carries that threw on a published record ([PeerUpgradeException], by the event, the
 * revision and the class). A
 * name a description does not take (too long, or holding a character a name does not) is left out, the rest kept.
 */
internal object KernelDescriptions : FailureDescriber {
    override fun describe(failure: Throwable): FailureDescription? = when (failure) {
        is UnreadableEventException -> described(
            phrase(KernelPhrase.EVENT),
            runCatching { name(failure.name) }.getOrNull(),
            phrase(KernelPhrase.REVISION),
            code(failure.revision.toLong()),
            phrase(KernelPhrase.NOT_READABLE),
        )

        is EventRevisionException -> described(
            phrase(KernelPhrase.EVENT),
            runCatching { name(failure.name) }.getOrNull(),
            phrase(KernelPhrase.REVISION),
            code(failure.found.toLong()),
            phrase(KernelPhrase.IS_NEWER_THAN_REVISION),
            code(failure.known.toLong()),
            phrase(KernelPhrase.THIS_MODEL_READS),
        )

        is UnknownEventException -> described(
            phrase(KernelPhrase.EVENT),
            runCatching { name(failure.name) }.getOrNull(),
            phrase(KernelPhrase.IS_UNKNOWN_IN),
            runCatching { name(failure.aggregate.toString()) }.getOrNull(),
        )

        is HandlerTimeoutException -> FailureDescription.of(
            phrase(KernelPhrase.TIMED_OUT_AFTER),
            code(failure.timeout.inWholeMilliseconds),
            phrase(KernelPhrase.MS),
        )

        is UnreadableScheduleRuleException -> described(
            phrase(KernelPhrase.SCHEDULE),
            runCatching { name(failure.key) }.getOrNull(),
            phrase(failure.part),
            phrase(KernelPhrase.NOT_READABLE),
        )

        is PeerUpgradeException -> described(
            phrase(KernelPhrase.EVENT),
            runCatching { name(failure.name) }.getOrNull(),
            phrase(KernelPhrase.ITS_UPGRADE_FROM_REVISION),
            code(failure.from.toLong()),
            phrase(KernelPhrase.WHICH_THE_CLASS),
            runCatching { name(failure.type.simpleName) }.getOrNull(),
            phrase(KernelPhrase.CARRIES_THREW),
            phrase(KernelPhrase.FIX_IT_IN_THE_PRODUCERS_API_TAKE_IT_THEN_RETRY),
        )

        is NonContiguousHistoryException -> FailureDescription.of(
            phrase(KernelPhrase.HISTORY_NOT_CONTIGUOUS_EXPECTED_VERSION),
            code(failure.expected.toLong()),
            phrase(KernelPhrase.GOT),
            code(failure.actual.toLong()),
        )

        is SnapshotPastLogException -> FailureDescription.of(
            phrase(KernelPhrase.THE_LOG_ENDS_AT_VERSION),
            code(failure.head.toLong()),
            phrase(KernelPhrase.BEFORE_ITS_SNAPSHOT_OF_VERSION),
            code(failure.version.toLong()),
        )

        else -> null
    }

    /** The description of [parts] without the names it does not take, each null. */
    private fun described(vararg parts: FailureDescription.Part?): FailureDescription =
        FailureDescription.of(*parts.filterNotNull().toTypedArray())
}

/** The words of Jackson's descriptions. */
internal enum class JacksonPhrase {
    CANNOT_READ,
    AS,
    UNKNOWN_PROPERTY,
    MALFORMED_JSON_AT_LINE,
    COLUMN,
    UNREADABLE,
}

/**
 * Jackson's failures, which a codec reading a body, an event or a state throws: where in the document it failed (its
 * path: property names, array indices, a map's entry as `{key}`) and the type it read as, or the line and column of
 * text that does not parse; never the value, which the message quotes.
 */
internal object JacksonDescriptions : FailureDescriber {
    override fun describe(failure: Throwable): FailureDescription? {
        if (failure !is JacksonException) return null
        val at = pathOf(failure)?.let(::path)
        val parts = when (failure) {
            is UnrecognizedPropertyException -> listOfNotNull(phrase(JacksonPhrase.UNKNOWN_PROPERTY), at)
            is MismatchedInputException -> listOfNotNull(phrase(JacksonPhrase.CANNOT_READ), at) +
                failure.targetType?.let { listOf(phrase(JacksonPhrase.AS), type(it)) }.orEmpty()

            // A location without a line (`-1`) is none.
            is StreamReadException -> failure.location?.takeIf { it.lineNr > 0 }?.let {
                listOf(
                    phrase(JacksonPhrase.MALFORMED_JSON_AT_LINE),
                    code(it.lineNr.toLong()),
                    phrase(JacksonPhrase.COLUMN),
                    code(it.columnNr.toLong()),
                )
            } ?: listOf(phrase(JacksonPhrase.UNREADABLE))

            else -> listOfNotNull(phrase(JacksonPhrase.UNREADABLE), at)
        }
        return FailureDescription.of(*parts.toTypedArray())
    }

    /** Where [failure] is in its document; null for its root. */
    private fun pathOf(failure: JacksonException): List<PathSegment>? = failure.path.map { reference ->
        val property = reference.propertyName
        when {
            property == null -> PathSegment.index(reference.index.coerceAtLeast(0))
            isData(reference.from()) -> PathSegment.KEY
            else -> runCatching { PathSegment.property(property) }.getOrDefault(PathSegment.KEY)
        }
    }.takeIf { it.isNotEmpty() }

    /** Whether the keys of [from], the object a reference is in, are data: a map's, or a JSON object's. */
    private fun isData(from: Any?): Boolean = when (from) {
        null, is Map<*, *>, is JsonNode -> true
        is Class<*> -> Map::class.java.isAssignableFrom(from) || JsonNode::class.java.isAssignableFrom(from)
        else -> false
    }
}
