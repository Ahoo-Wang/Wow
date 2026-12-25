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

package me.ahoo.wow.kernel.schedule

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * A scheduled tick of the non-sharded job instance [ref] reached a node that does not declare [job] (#10420).
 *
 * Unlike a [me.ahoo.wow.api.schedule.JobScope.SHARDED] instance, whose state records its log partition and which the
 * next node that knows the job enables as it acquires that partition, a [me.ahoo.wow.api.schedule.JobScope.TENANT]
 * (or [me.ahoo.wow.api.schedule.JobScope.SYSTEM]) instance carries no partition in its state and would stay disabled
 * after a rollback or rolling upgrade if this node committed `JobDisabled`. Throwing this commits nothing, leaves the
 * instance enabled, and tells the timer runner to keep the slot pending without parking it and to report [job] in node
 * health.
 */
@InternalWowApi
class UnknownScheduleJobException(
    val ref: AggregateRef,
    val job: String,
) : IllegalStateException("No job $job in ${ref.type.context} for ${ref.id}.")
