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

package me.ahoo.wow.spi.call

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * What a [CommandCaller] throws when the target of a call answers that it holds the call's request from another source
 * commit than the one the command names ([me.ahoo.wow.api.decide.Command.sourceAppendId]): nothing of the call ran, and
 * no retry changes that. [stored] is the commit the target holds it from, null when it records none. It names no
 * command: the runtime, which made the call, throws the conflict its own kernel does in its place.
 */
@InternalWowApi
class SourceConflictCallException(val stored: String?) :
    RuntimeException(
        "The target holds the call's request " +
            (stored?.let { "from source commit $it." } ?: "with no source commit stored."),
    )
