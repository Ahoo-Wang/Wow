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

package me.ahoo.wow.runtime.subscription

import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup

/**
 * The lease group a test names [name]: of no service, as a tool's own group is, so it prints as [name] alone
 * ([LeaseGroup.display]), as the views and messages a test reads name it.
 */
fun testLeaseGroup(name: String): LeaseGroup = LeaseGroup.of("", name)

/** The checkpoint group of the lease group [testLeaseGroup] names [name], under no incarnation. */
fun testGroup(name: String): CheckpointGroup = CheckpointGroup.of(testLeaseGroup(name))
