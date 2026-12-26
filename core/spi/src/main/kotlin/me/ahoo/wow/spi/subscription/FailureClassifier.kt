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

package me.ahoo.wow.spi.subscription

import me.ahoo.wow.api.annotation.WowSpi

/**
 * How a subscription answers a failure of its handler (9.x `RecoverableType`).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
enum class FailureClass {
    /**
     * The aggregate's own failure, which no retry changes (invalid data, a defect, a value refused for good): the
     * aggregate is parked at once, without a retry.
     */
    UNRECOVERABLE,

    /**
     * The aggregate's own failure, which a retry may get past (a conflict, a slow call): the handler is retried within
     * its budget (`@Retry`, `wow.subscription.retry.*`), then the aggregate is parked.
     */
    RECOVERABLE,

    /**
     * Not the aggregate's failure but its surroundings' (a store, a broker or a downstream service that is not
     * reachable): during a real outage every aggregate of the partition would fail the same way, so the subscription
     * pauses the whole partition and retries until it is back, spending no aggregate's budget and parking none. If
     * other aggregates keep resuming the partition while an entry keeps failing systemic, that entry parks once its
     * own attempts and capped pause share reach the in-place retry budget (`max-in-place-duration`).
     */
    SYSTEMIC,

    /**
     * What the handler called is up but overloaded and asked it to come back later: a node refusing a
     * command as busy (`wow.command.busy`), a wait that ran out (`wow.wait.timeout`), a query store's bulkhead
     * (`wow.query.busy`), any 429 with a `Retry-After`. Never systemic: the subscription retries the entry with
     * backoff and jitter (the `Retry-After` at least), throttles live handlings and parked retries apart until
     * handlings succeed again, and parks the aggregate once the backpressure attempt limit or the in-place retry
     * budget (`max-in-place-duration`) is spent; it never pauses the partition.
     */
    BACKPRESSURE,
}

/**
 * Classifies the failures of subscription handlers (9.x `RecoverableExceptionProvider`): the failures of what the
 * handlers call directly (a driver, a client of another system).
 *
 * Wow's own failures are classified first, before any handler list or classifier. Next comes the handler's own
 * `@Retry(recoverable, unrecoverable, systemic)`. Then the runtime and the test DSL ask, for the failure and each of
 * its causes in turn, every classifier in this order, and the first class one gives decides: the application's (the
 * host's beans); then the modules' found on the classpath (`ServiceLoader`, from a module's
 * `META-INF/services/me.ahoo.wow.spi.subscription.FailureClassifier`), each knowing the raw failures of its own
 * technology (`wow-postgres` a JDBC connection that failed, `wow-client` the JDK's network failures); then the built-in
 * rules for the SPI's typed failures the framework's stores, transports and queries throw
 * ([me.ahoo.wow.spi.StorageUnavailableException] and [me.ahoo.wow.spi.transport.TransportUnavailableException]
 * systemic, [me.ahoo.wow.spi.StorageBusyException] backpressure, [me.ahoo.wow.spi.StorageRefusedException] and
 * [me.ahoo.wow.spi.transport.TransportRefusedException] unrecoverable). A failure none classifies is
 * [FailureClass.RECOVERABLE].
 *
 * A classifier is called on the handler's path for each failed attempt: it decides from the exception alone, quickly
 * and without blocking.
 */
@WowSpi
fun interface FailureClassifier {
    /** The class of [failure], or null when this classifier does not know it. */
    fun classify(failure: Throwable): FailureClass?

    companion object {
        /** Classifies nothing. */
        @JvmField
        val NONE: FailureClassifier = FailureClassifier { null }
    }
}
