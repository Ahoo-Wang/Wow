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

package me.ahoo.wow.manifest.tools.codegen

import me.ahoo.wow.manifest.tools.ManifestTools

/**
 * A command the [subscription] (`context/processor.function`) derives, or [called] calls, that no context will take
 * ([ManifestTools.untakenCommands]): [command] by its full name, its system name or the binary name of its class, and
 * why ([kind]); [context] is the service's own context a call of [Kind.OWN] names.
 */
internal data class UntakenCommand(
    val subscription: String,
    val called: Boolean,
    val command: String,
    val kind: Kind,
    val context: String? = null,
) {
    /** Why no context takes the command as it is sent. */
    enum class Kind {
        /** No context of the service or of its peers decides it. */
        UNDECIDED,

        /** A system command, which no context's gateway takes. */
        SYSTEM,

        /** A command of the service's own context, which a call does not reach. */
        OWN,
    }

    override fun toString(): String = "$subscription ${if (called) "calls" else "derives"} $command" + when (kind) {
        Kind.UNDECIDED -> ""
        Kind.SYSTEM -> ", a system command"
        Kind.OWN -> ", a command of the service's own context $context"
    }
}
