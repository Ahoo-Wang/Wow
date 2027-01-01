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

package me.ahoo.wow.runtime.cluster

import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.spi.id.DerivedIds

/**
 * The source commit this record's command is admitted with ([Command.sourceAppendId]), the one rule of the command topic
 * and of a forward: only a saga or a timer sends one, so a record that is not as either writes it loses it, and is
 * admitted as any other of its kind. Theirs has no caller and none relayed it, is sent under a request id only the
 * framework gives, which is its command's id too, and is derived: a saga's names its causation, a timer's says in its
 * headers which time of its schedule it is sent for. So no caller and no producer of plain commands chooses what its
 * command is compared with. A record that names no source is asked nothing else.
 */
internal fun CommandWire.admittedSource(): String? = sourceAppendId?.takeIf {
    it.isNotBlank() && caller == null && !relayed && id == requestId &&
        DerivedIds.isFrameworkRequestId(requestId) &&
        (causation != null || ScheduleContext.of(headers) != null)
}
