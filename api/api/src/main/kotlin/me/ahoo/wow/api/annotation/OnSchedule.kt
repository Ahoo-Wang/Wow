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

package me.ahoo.wow.api.annotation

import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule

/**
 * A job of a [Saga] run by a cron rule: the handler takes a [me.ahoo.wow.api.schedule.ScheduleTick] and, optionally,
 * the `SagaContext` (or the `SubscriptionContext` it extends), and returns the commands it derives, as an `@OnEvent`
 * handler of a saga does. The compiler writes the job into the Manifest. Each job is kept by the built-in aggregate
 * `<context>.schedule`, whose id is the job's [name] in its tenant: each time the rule is due it commits
 * `JobTicked(slot)`, and its subscription, `processor.function`, hands the ticks of the job's instances, and of no
 * other job's, to the handler, retried and parked as any subscription's.
 *
 * @param name the job's name, unique in its context: letters, digits, `_` and `-`. The host configures the job under
 *   `wow.schedules.<name>.*`, and only there: its rule (`cron`, `time-zone`, `misfire`), whether it is `enabled`
 *   (`false` fails the start for a name only [JobScope.TENANT] jobs have: such a job is each tenant's to disable), and
 *   its subscription's `retry` and `parked` retries.
 * @param cron six fields, as Spring's `CronExpression` reads them (`0 0 3 * * *`: at 03:00 every day).
 * @param timeZone the time zone [cron] is read in, an IANA region such as `Asia/Shanghai` or an offset such as
 *   `+08:00`; UTC by default, never the server's own zone. Where the end of daylight saving repeats an hour, a rule that
 *   repeats within the day pauses for the second one ([ScheduleRule.Cron]): give such a rule UTC.
 * @param scope who the job runs for ([JobScope]): one instance for the service, one per tenant, or one per log
 *   partition.
 * @param misfire what a slot missed while no node ran the job does: by default only the latest runs, and the tick
 *   counts the others as skipped up to [me.ahoo.wow.api.schedule.ScheduleTick.MAX_SKIPPED] (which means at least that
 *   many).
 */
@Target(AnnotationTarget.FUNCTION)
@MustBeDocumented
annotation class OnSchedule(
    val name: String,
    val cron: String,
    val timeZone: String = ScheduleRule.UTC,
    val scope: JobScope = JobScope.SYSTEM,
    val misfire: Misfire = Misfire.COALESCE,
)
