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

package me.ahoo.wow.compiler.model.subscription

import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.Modifier
import me.ahoo.wow.api.annotation.Blocking
import me.ahoo.wow.api.annotation.OnCommitted
import me.ahoo.wow.api.annotation.OnEvent
import me.ahoo.wow.api.annotation.OnRejected
import me.ahoo.wow.api.annotation.OnSchedule
import me.ahoo.wow.api.annotation.Retry
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleTick
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.compiler.model.symbol.annotatedIn
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.blocking
import me.ahoo.wow.compiler.model.symbol.handlerName
import me.ahoo.wow.compiler.model.symbol.isHandler
import me.ahoo.wow.compiler.model.symbol.isKotlinProtected
import me.ahoo.wow.manifest.JobManifest
import java.time.DateTimeException
import java.time.ZoneId

/**
 * A saga's `@OnSchedule` handlers: each a job, compiled into a binding of the context's built-in job
 * aggregate and into the Manifest's subscription `job`. The handler:
 *
 * - is a `@Saga`'s and not private; it is not also `@OnRejected` or `@OnCommitted`, its own or the function's it
 *   overrides, nor `@OnEvent` written on it (an override that leaves `@OnEvent` out is taken as a job alone);
 * - takes a `ScheduleTick` and, optionally, the `SagaContext`, and returns what a saga's handler returns;
 * - names its job with letters, digits, `_` and `-`, gives six cron fields (or a macro, `@daily`) and a time zone Java
 *   knows; a processor's jobs of one name are declared alike. The cron fields
 *   themselves are checked when the binding is built, by the kernel's parser.
 */
internal object ScheduleJobResolver {
    val ON_SCHEDULE: String = OnSchedule::class.java.name

    private val ON_EVENT = OnEvent::class.java.name

    /** The receipts' annotations, each by its label: read through overrides, as the receipt handlers are. */
    private val RECEIPTS = listOf(OnRejected::class, OnCommitted::class)
        .associate { it.java.name to "@${it.simpleName}" }
    private val TICK = ScheduleTick::class.java.name
    private val SAGA_CONTEXT = SagaContext::class.java.name
    private val SAGA_CONTEXTS = contextsOf(SagaContext::class.java)
    private val BLOCKING = Blocking::class.java.name
    private val RETRY = Retry::class.java.name
    private const val CRON_FIELDS = 6
    private const val NAME = "name"
    private const val CRON = "cron"
    private const val TIME_ZONE = "timeZone"
    private const val SCOPE = "scope"
    private const val MISFIRE = "misfire"
    private const val SAGA = "SAGA"
    private val LABELS = mapOf("PROJECT" to "@Projection", "REACT" to "@Reactor")

    /**
     * The bindings of the `@OnSchedule` handlers [functions] of the processor class [className], named [processor],
     * of [kind] (`SAGA`, or another kind they are a problem for). A handler with problems is left out, its problems
     * added to [problems], and so is a job declared twice differently. What it returns is checked as a saga's handler's ([SubscriptionResolver.sagaReturnProblem]).
     */
    fun handlers(
        functions: List<KSFunctionDeclaration>,
        className: String,
        processor: String,
        kind: String?,
        reactorTypes: Set<String>,
        problems: MutableList<String>,
    ): List<HandlerBinding> {
        val handlers = functions.mapNotNull { handler(it, processor, kind, reactorTypes, problems) }
        handlers.mapNotNull { it.job }.groupBy { it.name }.filterValues { it.distinct().size > 1 }.keys.forEach {
            problems += "processor $className declares the job $it twice, differently: a job has one rule"
        }
        return handlers
    }

    private fun handler(
        function: KSFunctionDeclaration,
        processor: String,
        kind: String?,
        reactorTypes: Set<String>,
        problems: MutableList<String>,
    ): HandlerBinding? {
        val callee = function.simpleName.asString()
        val where = "handler $processor.$callee"
        val count = problems.size
        val name = function.handlerName(where, problems)
        problems += signatureProblems(where, function, kind)
        val returned = function.returnType?.resolve()
        val reactor = returned?.declaration?.qualifiedName?.asString() in reactorTypes
        if (returned != null) {
            SubscriptionResolver.sagaReturnProblem(returned, reactor)?.let { problems += "$where $it" }
        }
        val sends = SendsResolver.resolve(function, where, kind == SAGA, null, returned, reactor, problems)
        // Null, with its problem, when an argument of the @OnSchedule has no value.
        val job = function.annotatedIn(ON_SCHEDULE)!!.argumentsOf(OnSchedule::class, problems)?.let {
            JobBinding(
                name = it.string(NAME),
                cron = it.string(CRON),
                timeZone = it.string(TIME_ZONE),
                scope = it.enumName(SCOPE),
                misfire = it.enumName(MISFIRE),
            )
        }
        job?.let { problems += jobProblems(where, it) }
        val retry = RetryResolver.read(function.annotatedIn(RETRY) ?: function, where, problems)
        if (problems.size > count) {
            return null
        }
        return HandlerBinding(
            function = name,
            subscription = "$processor.$name",
            callee = callee,
            state = null,
            nullableState = false,
            context = function.parameters.size > 1,
            suspending = Modifier.SUSPEND in function.modifiers,
            reactor = reactor,
            blocking = function.isHandler(BLOCKING),
            retry = retry,
            job = job,
            sends = sends,
        )
    }

    /** What is wrong with [function]'s processor kind, annotations, visibility and parameters. */
    private fun signatureProblems(where: String, function: KSFunctionDeclaration, kind: String?): List<String> =
        buildList {
            if (kind != null && kind != SAGA) {
                add("$where is an @OnSchedule job of a ${LABELS[kind]}: only a @Saga runs jobs")
            }
            val others = listOfNotNull("@OnEvent".takeIf { function.hasAnnotation(ON_EVENT) }) +
                RECEIPTS.filterKeys { function.isHandler(it) }.values
            others.forEach { add("$where is both @OnSchedule and $it: a job's handler takes its ticks only") }
            if (function.isPrivate()) {
                add("$where is private: the generated subscription calls it")
            }
            if (function.isKotlinProtected()) {
                add(
                    "$where is protected: the generated subscription calls it from outside the class, so it is " +
                        "public or internal",
                )
            }
            val parameters = function.parameters.map { it.type.resolve().declaration.qualifiedName?.asString() }
            val first = parameters.firstOrNull()
            if (first != TICK) {
                add("$where must take a $TICK first, not ${first ?: "nothing"}: a job's handler receives its tick")
            }
            val context = parameters.getOrNull(1)
            if (context != null && context !in SAGA_CONTEXTS) {
                add(
                    "$where takes $context: a job's handler takes a $SAGA_CONTEXT, or a context it extends, after " +
                        "the tick, if anything",
                )
            }
            if (parameters.size > 2) {
                add("$where takes ${parameters.size} parameters: a job's handler takes (ScheduleTick[, SagaContext])")
            }
        }

    /** What is wrong with [job]: its name, its fields or its time zone. */
    private fun jobProblems(where: String, job: JobBinding): List<String> = buildList {
        if (!ScheduleJobs.isJobName(job.name)) {
            add("$where names its job \"${job.name}\": a job's name has letters, digits, '_' and '-' only")
        }
        val fields = job.cron.trim().split(Regex("\\s+"))
        if (!job.cron.trim().startsWith("@") && fields.size != CRON_FIELDS) {
            add(
                "$where runs by \"${job.cron}\", of ${fields.size} fields: a cron expression has six, second minute " +
                    "hour day-of-month month day-of-week",
            )
        }
        try {
            ZoneId.of(job.timeZone)
        } catch (_: DateTimeException) {
            add("$where runs in the time zone \"${job.timeZone}\", which is not one")
        }
    }

    private fun KSAnnotated.hasAnnotation(qualifiedName: String): Boolean =
        annotations.any { it.annotationType.resolve().declaration.qualifiedName?.asString() == qualifiedName }
}

/** The job of an `@OnSchedule` handler, as its annotation declares it. */
internal data class JobBinding(
    val name: String,
    val cron: String,
    val timeZone: String,
    val scope: String,
    val misfire: String,
) {
    /** The job as the Manifest lists it, its scope and misfire the annotation's constants. */
    fun manifest(): JobManifest = JobManifest(name, cron, timeZone, JobScope.valueOf(scope), Misfire.valueOf(misfire))
}
