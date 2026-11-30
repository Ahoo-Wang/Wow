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

package me.ahoo.wow.spi.json;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Objects;

/** A Java bean whose flag is read-only, its getter an {@code is} getter: its class does not read it. */
public class JavaFlagBody {
    private String sku;
    private boolean active;

    public String getSku() {
        return sku;
    }

    public void setSku(String sku) {
        this.sku = sku;
    }

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof JavaFlagBody that && Objects.equals(sku, that.sku) && active == that.active;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sku, active);
    }
}
