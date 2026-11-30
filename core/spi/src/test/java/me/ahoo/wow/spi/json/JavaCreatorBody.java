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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

/**
 * A Java body read through its constructor, whose property's field has another name and which has no setter: the
 * class reads the property as its constructor's parameter alone.
 */
public final class JavaCreatorBody {
    private final String code;

    @JsonCreator
    public JavaCreatorBody(@JsonProperty("sku") String sku) {
        this.code = sku;
    }

    public String getSku() {
        return code;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof JavaCreatorBody that && Objects.equals(code, that.code);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(code);
    }
}
