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
import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * An `@OnSchedule` job's cron is checked by the rule the runtime reads it with, `ScheduleRule.Cron.problem` (#9845):
 * one the runtime cannot read fails the host's start on `main`, and one that names no time that ever comes never
 * runs; both pass the build on `main`.
 */
@OptIn(ExperimentalCompilerApi::class)
class ScheduleRuleChecksTest {
    /** A case: the job's [cron] and [timeZone], and the problem the build reports, none for one that runs. */
    class Row(val name: String, val cron: String, val timeZone: String, val problem: String?) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a job's cron is checked as the runtime reads it`(row: Row) {
        val source = SourceFile.kotlin(
            "Sweeping.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.schedule.ScheduleTick

            @Saga
            object Sweeping {
                @OnSchedule(name = "sweep", cron = "${row.cron}", timeZone = "${row.timeZone}")
                fun sweep(tick: ScheduleTick) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", modelOptions("billing"), source)
        if (row.problem == null) {
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        } else {
            result.exitCode.assert().withFailMessage { result.messages }
                .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
            result.messages.assert().contains(
                "handler Sweeping.sweep runs by \"${row.cron}\" in ${row.timeZone}, which cannot run: ${row.problem}",
            )
        }
    }

    companion object {
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row("#9845 an hour out of range", "0 0 25 * * *", "UTC", "Cron expression \"0 0 25 * * *\""),
            Row("#9845 a macro the runtime has not", "@reboot", "UTC", "Cron expression \"@reboot\""),
            Row(
                "#9845 a day that never comes",
                "0 0 0 30 2 *",
                "UTC",
                "\"0 0 0 30 2 *\" in UTC names no time that ever comes.",
            ),
            Row("a time zone that is none", "0 0 3 * * *", "Mars/Olympus", "\"Mars/Olympus\" is not a time zone"),
            Row("a cron and a time zone the runtime reads", "0 0 3 * * *", "Asia/Shanghai", null),
        )
    }
}
