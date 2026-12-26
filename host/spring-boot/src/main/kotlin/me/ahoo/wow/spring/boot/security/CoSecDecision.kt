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

package me.ahoo.wow.spring.boot.security

import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.core.env.Environment
import org.springframework.util.ClassUtils

/**
 * Whether CoSec decides the requests of this service's public port: at the CoSec gateway in front of it
 * ([IdentityRelaying.behindGateway]), or at the entrance of the service itself, by CoSec's pipeline and its filter. A
 * service that takes a forwarded identity has CoSec's identity gate, and does not count as deciding at its entrance.
 *
 * CoSec is the application's to add: its types are looked up by name, among the bean definitions alone, so that no
 * class of CoSec's is linked and no bean is built.
 */
internal object CoSecDecision {
    private const val PIPELINE_WEB_FILTER = "me.ahoo.cosec.webflux.PipelineWebFilter"
    private const val PIPELINE = "me.ahoo.cosec.runtime.Pipeline"
    private const val IDENTITY_GATE = "me.ahoo.cosec.runtime.identity.IdentityGate"

    fun decides(environment: Environment, beans: ListableBeanFactory): Boolean =
        IdentityRelaying.behindGateway(environment) || decidesHere(beans)

    private fun decidesHere(beans: ListableBeanFactory): Boolean =
        beans.has(PIPELINE_WEB_FILTER) && beans.has(PIPELINE) && !beans.has(IDENTITY_GATE)

    private fun ListableBeanFactory.has(className: String): Boolean {
        val loader = CoSecDecision::class.java.classLoader
        if (!ClassUtils.isPresent(className, loader)) return false
        val type = ClassUtils.resolveClassName(className, loader)
        return getBeanNamesForType(type, true, false).isNotEmpty()
    }
}
