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

package me.ahoo.wow.spring.boot

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.aggregate
import kotlin.time.Duration.Companion.hours

const val VAULT = "vault"

/** The renter whose locker is labelled, an open command, rather than opened. */
const val LABELLED = "olga"

/** Rents a locker to [owner], who gives the PIN and the card the locker opens with: write-only, as a client sends them. */
data class RentLocker(
    val owner: String = "",
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String = "",
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val card: String = "",
)

/** Opens a locker with its [pin] and its [card], each write-only, the card sensitive too (`x-wow-sensitive`). */
data class OpenLocker(
    val note: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val card: String,
)

/**
 * Labels a locker with its [pin], write-only, and the labels a client gives beside them, any name: an open class
 * (`@JsonAnyGetter`, `@JsonAnySetter`), whose schema allows any other property.
 */
class LabelLocker(
    val note: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String,
) {
    private val labels = LinkedHashMap<String, Any?>()

    @JsonAnyGetter
    fun labels(): Map<String, Any?> = labels

    @JsonAnySetter
    fun label(name: String, value: Any?) {
        labels[name] = value
    }
}

data class LockerRented(val owner: String)

class LockerOpened

class Locker {
    var owner: String = ""
}

/**
 * The binding index of a module whose rental schedules a command that carries write-only values, written as the
 * compiler generates it: renting a locker schedules its opening an hour later, with the PIN and the card the renter
 * gave. Its fragment, `META-INF/wow/manifest/host-test-vault.json`, which publishes the locker's stream, and its service
 * entry are under `host-test-vault/` of the test resources, on no host's class path but a test's own
 * ([me.ahoo.wow.spring.boot.query.HostWriteOnlyScheduleTest]).
 */
class VaultModels : ModelProvider {
    override val context: String = VAULT
    override val binding: Int = ModelProvider.BINDING
    override val fragment: String = "META-INF/wow/manifest/host-test-vault.json"

    override fun models(dependencies: Dependencies): List<AggregateModel<*>> = listOf(
        aggregate<Locker>(VAULT, "locker") {
            initial { Locker() }
            lifecycle()
            decide<RentLocker>(Creation.REQUIRED) { _, body ->
                if (body.owner == LABELLED) {
                    val label = LabelLocker("rented by ${body.owner}", body.pin).apply { label("color", "red") }
                    schedule("label", ScheduleRule.after(1.hours), label)
                } else {
                    schedule(
                        "open",
                        ScheduleRule.after(1.hours),
                        OpenLocker("rented by ${body.owner}", body.pin, body.card)
                    )
                }
                Decision.events(LockerRented(body.owner))
            }
            decide<OpenLocker> { _, _ -> Decision.events(LockerOpened()) }
            decide<LabelLocker> { _, _ -> Decision.events(LockerOpened()) }
            evolve<LockerRented> { owner = it.owner }
            evolve<LockerOpened> { }
        },
    )
}
