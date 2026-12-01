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

import java.util.Objects;

/** A Java bean body whose property's field has another name: it reads the property through its setter. */
public class JavaRenamedFieldBody {
    private Integer count;

    public Integer getQuantity() {
        return count;
    }

    public void setQuantity(Integer quantity) {
        this.count = quantity;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof JavaRenamedFieldBody that && Objects.equals(count, that.count);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(count);
    }
}
