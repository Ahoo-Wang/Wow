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

import com.fasterxml.jackson.annotation.JsonProperty;

/** Java states whose PIN is write-only, marked on its field or on its setter. */
public final class JavaWriteOnlySites {
    private JavaWriteOnlySites() {
    }

    /** A PIN marked write-only on its field. */
    public static final class OnField {
        private String sku;

        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        private String pin;

        public String getSku() {
            return sku;
        }

        public void setSku(String sku) {
            this.sku = sku;
        }

        public String getPin() {
            return pin;
        }

        public void setPin(String pin) {
            this.pin = pin;
        }
    }

    /** A PIN marked write-only on its setter. */
    public static final class OnSetter {
        private String sku;
        private String pin;

        public String getSku() {
            return sku;
        }

        public void setSku(String sku) {
            this.sku = sku;
        }

        public String getPin() {
            return pin;
        }

        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        public void setPin(String pin) {
            this.pin = pin;
        }
    }
}
