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

package me.ahoo.wow.compiler.model

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.JobTicked
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.compiler.model.source.ModelProviderSource
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.contextOf
import me.ahoo.wow.kernel.schedule.JobState
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.jobStateOf
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionSource
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.URLClassLoader

/**
 * A saga's `@OnSchedule` handlers (decision D198): the generated binding runs each job's ticks through the handler,
 * the Manifest's subscription records the job, and a handler or job that cannot run fails the compilation.
 */
@OptIn(ExperimentalCompilerApi::class)
class ScheduleJobBindingTest {
    private val options = mapOf(
        ModelSymbolProcessorProvider.CONTEXT_OPTION to "billing",
        ModelSymbolProcessorProvider.MODULE_OPTION to "billing-domain",
    )

    private val billing = SourceFile.kotlin(
        "Billing.kt",
        """
        package sample.billing

        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.OnSchedule
        import me.ahoo.wow.api.annotation.Retry
        import me.ahoo.wow.api.annotation.Saga
        import me.ahoo.wow.api.aggregate.AggregateType
        import me.ahoo.wow.api.client.CommandRequest
        import me.ahoo.wow.api.decide.Command
        import me.ahoo.wow.api.schedule.JobScope
        import me.ahoo.wow.api.schedule.Misfire
        import me.ahoo.wow.api.schedule.ScheduleTick
        import me.ahoo.wow.api.subscribe.SagaContext
        import me.ahoo.wow.api.subscribe.StateEvent

        data class IssueInvoices(val tenantId: String, val slot: Long)

        @Saga
        class BillingSaga {
            @OnSchedule(name = "invoice", cron = "0 0 0 1 * *", timeZone = "Asia/Shanghai", scope = JobScope.TENANT)
            @Retry(maxAttempts = 2)
            fun invoice(tick: ScheduleTick, context: SagaContext): CommandRequest<IssueInvoices> =
                CommandRequest.to(AggregateType("billing", "account").ref(tick.tenantId, "all"), IssueInvoices(tick.tenantId, tick.slot))

            @OnSchedule(name = "sweep", cron = "0 */5 * * * *", scope = JobScope.SHARDED, misfire = Misfire.CATCH_UP)
            suspend fun sweep(tick: ScheduleTick): List<CommandRequest<IssueInvoices>> = emptyList()

            @OnEvent
            fun onEvent(event: StateEvent<*>): List<CommandRequest<IssueInvoices>> = emptyList()
        }

        @Saga
        object Nightly {
            @OnSchedule(name = "nightly", cron = "@daily")
            fun nightly(tick: ScheduleTick): List<CommandRequest<IssueInvoices>> = emptyList()
        }
        """.trimIndent(),
    )

    private fun tick(ref: AggregateRef, job: String, slot: Long): StateEvent<JobState> = StateEvent(
        ref = ref,
        version = 1,
        commandId = "c-1",
        requestId = "r-1",
        commandType = ScheduleJobs.TICK_JOB,
        commitTime = 0,
        events = listOf(JobTicked("$ref#tick@1", slot, 0, 0)),
        state = jobStateOf(job),
    )

    @Test
    fun `the binding should run the job's ticks through the handler, and the Manifest record the job`(): Unit =
        runBlocking {
            val (compilation, result) = compileModel("generate", options, billing)
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
            val services = compilation.workingDir.walkTopDown()
                .first { it.isFile && it.name == ModelProviderSource.MODEL_PROVIDER }
            val loader = URLClassLoader(
                arrayOf(services.parentFile.parentFile.parentFile.toURI().toURL()),
                result.classLoader,
            )
            val bindings = ModelProvider.load(loader).single().processors(Dependencies.NONE).associateBy { it.name }
            val invoice = bindings.getValue("BillingSaga.invoice")
            invoice.job.assert().isEqualTo(
                ScheduleJob("invoice", ScheduleRule.Cron("0 0 0 1 * *", "Asia/Shanghai"), JobScope.TENANT),
            )
            invoice.kind.assert().isEqualTo(FunctionKind.SAGA)
            invoice.retry.assert().isEqualTo(HandlerRetry(maxAttempts = 2))
            // The context the job runs in, as the compiler knew it, for the test DSL's schedule specification.
            invoice.context.assert().isEqualTo("billing")
            // Every handler is bound in the module's context, an @OnEvent handler too.
            bindings.getValue("BillingSaga.onEvent").context.assert().isEqualTo("billing")
            bindings.getValue("BillingSaga.sweep").job.assert().isEqualTo(
                ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *", misfire = Misfire.CATCH_UP), JobScope.SHARDED),
            )
            bindings.getValue("Nightly.nightly").job?.rule?.expression.assert().isEqualTo("@daily")
            bindings.getValue("BillingSaga.onEvent").job.assert().isNull()

            val ref = ScheduleJobs.typeOf("billing").ref("acme", "invoice")
            val event = tick(ref, "invoice", 3)
            val derived = invoice.invoke(
                event,
                contextOf(FunctionKind.SAGA, event.ref.type.context, invoice.name, event)
            )
            derived.single().body.toString().assert().isEqualTo("IssueInvoices(tenantId=acme, slot=3)")
            val sweep = bindings.getValue("BillingSaga.sweep")
            val shard = tick(ref, "sweep", 1)
            sweep.invoke(
                shard,
                contextOf(FunctionKind.SAGA, shard.ref.type.context, sweep.name, shard)
            ).assert().isEmpty()

            val fragment = compilation.workingDir.walkTopDown()
                .first { it.isFile && it.parentFile.invariantSeparatorsPath.endsWith(Manifest.FRAGMENT_DIRECTORY) }
            val subscriptions = ManifestTree.read(
                jacksonObjectMapper().readValue(fragment, Map::class.java),
                ManifestTree.REFUSE
            )
                .contexts.single().subscriptions.associateBy { it.name }
            val manifest = subscriptions.getValue("BillingSaga.invoice")
            manifest.kind.assert().isEqualTo(SubscriptionKind.SAGA)
            manifest.source.assert().isEqualTo(SubscriptionSource("billing", listOf(ScheduleJobs.AGGREGATE)))
            manifest.job.assert().isEqualTo(JobManifest("invoice", "0 0 0 1 * *", "Asia/Shanghai", JobScope.TENANT))
            subscriptions.getValue("BillingSaga.sweep").job.assert()
                .isEqualTo(JobManifest("sweep", "0 */5 * * * *", scope = JobScope.SHARDED, misfire = Misfire.CATCH_UP))
            subscriptions.getValue("BillingSaga.onEvent").job.assert().isNull()
        }

    private val broken = SourceFile.kotlin(
        "Broken.kt",
        """
        package sample.billing

        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.OnSchedule
        import me.ahoo.wow.api.annotation.Reactor
        import me.ahoo.wow.api.annotation.Saga
        import me.ahoo.wow.api.client.CommandRequest
        import me.ahoo.wow.api.decide.Command
        import me.ahoo.wow.api.schedule.JobScope
        import me.ahoo.wow.api.schedule.ScheduleTick
        import me.ahoo.wow.api.subscribe.StateEvent

        @Reactor
        object Watcher {
            @OnSchedule(name = "watch", cron = "0 0 * * * *")
            fun watch(tick: ScheduleTick) = Unit
        }

        @Saga
        object Wrong {
            @OnSchedule(name = "bad name", cron = "0 0 *", timeZone = "Mars/Olympus", scope = JobScope.TENANT)
            fun misnamed(tick: ScheduleTick) = Unit

            @OnSchedule(name = "twice", cron = "0 0 3 * * *")
            @OnEvent
            fun both(tick: ScheduleTick) = Unit

            @OnSchedule(name = "params", cron = "0 0 3 * * *")
            fun params(event: StateEvent<*>, context: String, extra: String) = Unit

            @OnSchedule(name = "returns", cron = "0 0 3 * * *")
            fun returns(tick: ScheduleTick): String = ""

            @OnSchedule(name = "same", cron = "0 0 3 * * *")
            fun first(tick: ScheduleTick) = Unit

            @OnSchedule(name = "same", cron = "0 0 4 * * *")
            fun second(tick: ScheduleTick) = Unit

            @OnSchedule(name = "hidden", cron = "0 0 3 * * *")
            private fun hidden(tick: ScheduleTick) = Unit
        }
        """.trimIndent(),
    )

    @Test
    fun `a job handler or a job that cannot run should fail the compilation`() {
        val (_, result) = compileModel("generate", options, broken)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains("handler Watcher.watch is an @OnSchedule job of a @Reactor: only a @Saga runs jobs")
            .contains("handler Wrong.misnamed names its job \"bad name\"")
            .contains("handler Wrong.misnamed runs by \"0 0 *\", of 3 fields")
            .contains("handler Wrong.misnamed runs in the time zone \"Mars/Olympus\", which is not one")
            .contains("handler Wrong.both is both @OnSchedule and @OnEvent: a job's handler takes its ticks only")
            .contains("handler Wrong.params must take a me.ahoo.wow.api.schedule.ScheduleTick first")
            .contains("handler Wrong.params takes kotlin.String")
            .contains("handler Wrong.params takes 3 parameters")
            .contains("handler Wrong.returns returns kotlin.String")
            .contains("processor Wrong declares the job same twice, differently")
            .contains("handler Wrong.hidden is private")
    }

    @Test
    fun `a job handler that is a handler of another kind too should fail, naming both annotations`() {
        // Each other kind takes something else first, so its own check of the first parameter refused it too (#7520).
        val clashing = SourceFile.kotlin(
            "Clashing.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnCommitted
            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.OnRejected
            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.schedule.ScheduleTick

            @Saga
            object Clashing {
                @OnSchedule(name = "event", cron = "@daily")
                @OnEvent
                fun event(tick: ScheduleTick) = Unit

                @OnSchedule(name = "rejected", cron = "@daily")
                @OnRejected
                fun rejected(tick: ScheduleTick) = Unit

                @OnSchedule(name = "committed", cron = "@daily")
                @OnCommitted
                fun committed(tick: ScheduleTick) = Unit
            }

            abstract class Scheduled {
                @OnSchedule(name = "inherited", cron = "@daily")
                @OnCommitted
                open fun inherited(tick: ScheduleTick) = Unit
            }

            // An override that leaves the annotations out is still a receipt handler, and refused as both.
            @Saga
            class Overriding : Scheduled() {
                override fun inherited(tick: ScheduleTick) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, clashing)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(
            "handler Clashing.event is both @OnSchedule and @OnEvent: a job's handler takes its ticks only",
            "handler Clashing.rejected is both @OnSchedule and @OnRejected: a job's handler takes its ticks only",
            "handler Clashing.committed is both @OnSchedule and @OnCommitted: a job's handler takes its ticks only",
            "handler Overriding.inherited is both @OnSchedule and @OnCommitted: a job's handler takes its ticks only",
        )
    }

    @Test
    fun `a job handler that reaches @OnEvent through an override should fail, as the declared pair does`() {
        // Read where it is written, @OnEvent on the function overridden was bound to nothing: a job alone ran (#7749).
        val overriding = SourceFile.kotlin(
            "Overriding.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnEvent
            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.schedule.ScheduleTick

            abstract class Declared {
                @OnSchedule(name = "declared", cron = "@daily")
                @OnEvent
                abstract fun declared(tick: ScheduleTick)
            }

            // The override leaves out both annotations of the function it overrides.
            @Saga
            class Inheriting : Declared() {
                override fun declared(tick: ScheduleTick) = Unit
            }

            abstract class Handling {
                @OnEvent
                abstract fun handled(tick: ScheduleTick)
            }

            // The override adds @OnSchedule to a function whose @OnEvent it leaves out.
            @Saga
            class Scheduling : Handling() {
                @OnSchedule(name = "handled", cron = "@daily")
                override fun handled(tick: ScheduleTick) = Unit
            }

            abstract class Ticking {
                @OnSchedule(name = "ticked", cron = "@daily")
                abstract fun ticked(tick: ScheduleTick)
            }

            // The other way round was refused already: @OnEvent written on the override of a job.
            @Saga
            class Handled : Ticking() {
                @OnEvent
                override fun ticked(tick: ScheduleTick) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, overriding)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(
            "handler Inheriting.declared is both @OnSchedule and @OnEvent: a job's handler takes its ticks only",
            "handler Scheduling.handled is both @OnSchedule and @OnEvent: a job's handler takes its ticks only",
            "handler Handled.ticked is both @OnSchedule and @OnEvent: a job's handler takes its ticks only",
        )
    }

    @Test
    fun `@Sends on a function that is no handler should fail, and on an override of a job should not`() {
        // A handler's kinds are read through overrides here as well (ProcessorHandler.of): an override is a handler.
        val sends = SourceFile.kotlin(
            "Sending.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.annotation.Sends
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.schedule.ScheduleTick

            data class Sweep(val slot: Long)

            abstract class Sweeping {
                @OnSchedule(name = "sweep", cron = "@daily")
                abstract fun sweep(tick: ScheduleTick): List<CommandRequest<*>>
            }

            @Saga
            class Sending : Sweeping() {
                @Sends(derives = [Sweep::class])
                override fun sweep(tick: ScheduleTick): List<CommandRequest<*>> = emptyList()

                @Sends(derives = [Sweep::class])
                fun helper(): List<CommandRequest<*>> = emptyList()
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, sends)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert()
            .contains(
                "processor Sending's function helper declares @Sends but is no handler: @Sends goes on a saga's " +
                    "@OnEvent, @OnRejected, @OnCommitted or @OnSchedule handler",
            )
            .doesNotContain("function sweep declares @Sends")
    }

    @Test
    fun `a job in a class of no processor kind should fail the compilation, naming it`() {
        // Found by its @OnSchedule job, as a class of @OnEvent handlers is by them (#6832): never dropped in silence.
        val kindless = SourceFile.kotlin(
            "Nightly.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.schedule.ScheduleTick

            object Nightly {
                @OnSchedule(name = "sweep", cron = "@daily")
                fun sweep(tick: ScheduleTick) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, kindless)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains("processor Nightly is none of @Projection, @Reactor, @Saga")
    }

    @Test
    fun `a saga of jobs only needs no @OnEvent handler`() {
        val jobsOnly = SourceFile.kotlin(
            "Jobs.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.annotation.Sends
            import me.ahoo.wow.api.client.CommandRequest
            import me.ahoo.wow.api.decide.Command
            import me.ahoo.wow.api.schedule.ScheduleTick
            import reactor.core.publisher.Flux

            data class Sweep(val slot: Long)

            @Saga
            object Jobs {
                @OnSchedule(name = "reactive", cron = "0 0 3 * * *")
                @Sends(derives = [Sweep::class])
                fun reactive(tick: ScheduleTick): Flux<CommandRequest<*>> = Flux.empty()
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, jobsOnly)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
    }

    @Test
    fun `a job cron expression containing a line break should be refused in KSP without broken generated code`() {
        val multiline = SourceFile.kotlin(
            "MultilineCron.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.schedule.ScheduleTick

            @Saga
            object MultilineCron {
                @OnSchedule(name = "leading-lf", cron = "\n0 0 3 * * *")
                fun leadingLf(tick: ScheduleTick) = Unit

                @OnSchedule(name = "embedded-lf", cron = "0 0 3\n* * *")
                fun embeddedLf(tick: ScheduleTick) = Unit

                @OnSchedule(name = "trailing-crlf", cron = "0 0 3 * * *\r\n")
                fun trailingCrLf(tick: ScheduleTick) = Unit

                @OnSchedule(name = "macro-cr", cron = "\r@daily")
                fun macroCr(tick: ScheduleTick) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", options, multiline)
        result.exitCode.assert().isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.lines().filter { "/ksp/sources/kotlin/" in it }.toList().assert().withFailMessage {
            result.messages
        }.isEmpty()
        listOf("leadingLf", "embeddedLf", "trailingCrLf", "macroCr").forEach { handler ->
            result.messages.assert().contains(
                "handler MultilineCron.$handler runs by a cron expression containing a line break: " +
                    "its fields are separated by spaces",
            )
        }
    }
}
