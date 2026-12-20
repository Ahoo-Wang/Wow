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

/** A Java class whose creator's parameter is marked read-only, the mark on the parameter alone (#10026). */
public class JavaReadOnlyParameter {
    private final String sku;
    private Long total;

    @JsonCreator
    public JavaReadOnlyParameter(
        @JsonProperty("sku") String sku,
        @JsonProperty(value = "total", access = JsonProperty.Access.READ_ONLY) Long total
    ) {
        this.sku = sku;
        this.total = total;
    }

    public String getSku() {
        return sku;
    }

    public Long getTotal() {
        return total;
    }

    public void total(Long total) {
        this.total = total;
    }
}
