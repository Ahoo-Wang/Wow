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

package me.ahoo.wow.query.mask

/**
 * What one of the host's checks at the node's start met (#7725), each compile of what it names: the read side's
 * refusals ([PayloadSchemaCompiler.reasonOf]), each said as `<what>: <reason>`, and the first failure that is no refusal.
 * [complete] fails with every refusal listed under [heading], or with the failure as itself, its cause kept and the
 * refusals met besides it listed, so that a defect does not hide them.
 */
internal class StartRefusals(private val heading: String) {
    private val refusals = mutableListOf<String>()
    private var defect: IllegalStateException? = null

    /** [failure] of the compile of [what]: a refusal, or the defect the check fails with when it is the first. */
    fun failed(what: String, failure: RuntimeException) {
        val reason = PayloadSchemaCompiler.reasonOf(failure)
        if (reason != null) {
            refusals += "$what: ${reason.removeSuffix(".")}"
        } else if (defect == null) {
            defect = IllegalStateException("The read side failed on $what: $failure", failure)
        }
    }

    /** Fails with what was met; nothing when every compile passed. */
    fun complete() {
        val listed = "$heading\n" + refusals.joinToString("\n") { "- $it" }
        defect?.let { failed ->
            throw IllegalStateException(
                failed.message + if (refusals.isEmpty()) "" else "\n$listed",
                failed.cause,
            )
        }
        check(refusals.isEmpty()) { listed }
    }
}
