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

/** A Java bean body with a property its class reads through a setter and has no getter for. */
public class JavaSetterOnlyBody {
    private String sku;
    private String secret;

    public String getSku() {
        return sku;
    }

    public void setSku(String sku) {
        this.sku = sku;
    }

    public void setSecret(String secret) {
        this.secret = secret;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof JavaSetterOnlyBody that && Objects.equals(sku, that.sku)
            && Objects.equals(secret, that.secret);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sku, secret);
    }
}
