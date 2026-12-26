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

package me.ahoo.wow.runtime.health

import kotlin.time.Duration.Companion.milliseconds

/** A loop is named from its second failed round on: the first alone may be a blip, which a loop goes on past. */
private val TWO_ROUNDS = HealthOptions(storeDownAfter = 1.milliseconds)

/** The loops the `loops` health of this node names now, in order. */
fun NodeFatals.failingLoopNames(): List<String> = LoopsHealth.of(this, TWO_ROUNDS).components.map { it.name }
