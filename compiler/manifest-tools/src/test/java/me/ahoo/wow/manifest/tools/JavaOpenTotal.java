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

package me.ahoo.wow.manifest.tools;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/** A read-only total a final field holds, beside a paired any-setter. */
public class JavaOpenTotal extends UsOpen {
    private final String sku;
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private final Long total;

    public JavaOpenTotal(String sku, Long total) {
        this.sku = sku;
        this.total = total;
    }

    @JsonCreator
    public static JavaOpenTotal of(@JsonProperty("sku") String sku) {
        return new JavaOpenTotal(sku, null);
    }

    public String getSku() {
        return sku;
    }

    public Long getTotal() {
        return total;
    }
}
