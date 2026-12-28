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

package me.ahoo.wow.runtime.node

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The activation of a node started on standby ([ServiceNode.activate]): the [node], when it was activated ([at], epoch
 * milliseconds; null for a node that never was), [by] whom and why ([reason]). [activated] is false when the node was
 * not on standby, so the call changed nothing.
 */
@InternalWowApi
data class Activation(val node: String, val at: Long?, val by: String, val reason: String?, val activated: Boolean)
