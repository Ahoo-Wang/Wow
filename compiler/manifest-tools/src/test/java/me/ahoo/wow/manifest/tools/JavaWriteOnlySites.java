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

/** Java classes holding a sku and a PIN whose {@code @JsonProperty(access = …)} stands where the class's name says. */
public final class JavaWriteOnlySites {
    private JavaWriteOnlySites() {
    }

    /** A sku and a PIN with a getter and a setter each, unmarked. */
    public static class Plain {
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

        public void setPin(String pin) {
            this.pin = pin;
        }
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

    /** A PIN marked write-only on its getter. */
    public static final class OnGetter {
        private String sku;
        private String pin;

        public String getSku() {
            return sku;
        }

        public void setSku(String sku) {
            this.sku = sku;
        }

        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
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

    /** A PIN marked write-only on a setter that overrides its superclass's, which declares the field. */
    public static final class OnOverridingSetter extends Plain {
        @Override
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        public void setPin(String pin) {
            super.setPin(pin);
        }
    }

    /** A PIN marked write-only on its creator's parameter. */
    public static final class OnCreator {
        private final String sku;
        private final String pin;

        @JsonCreator
        public OnCreator(
            @JsonProperty("sku") String sku,
            @JsonProperty(value = "pin", access = JsonProperty.Access.WRITE_ONLY) String pin
        ) {
            this.sku = sku;
            this.pin = pin;
        }

        public String getSku() {
            return sku;
        }

        public String getPin() {
            return pin;
        }
    }

    /** A PIN its factory reads by a write-only parameter, written by its {@code READ_WRITE} field. */
    public static final class OnFactory {
        private final String sku;

        @JsonProperty(access = JsonProperty.Access.READ_WRITE)
        private final String pin;

        private OnFactory(String sku, String pin) {
            this.sku = sku;
            this.pin = pin;
        }

        /** Reads a sku and a PIN. */
        @JsonCreator
        public static OnFactory of(
            @JsonProperty("sku") String sku,
            @JsonProperty(value = "pin", access = JsonProperty.Access.WRITE_ONLY) String pin
        ) {
            return new OnFactory(sku, pin);
        }

        public String getSku() {
            return sku;
        }

        public String getPin() {
            return pin;
        }
    }

    /** {@code READ_WRITE} on the getter, {@code WRITE_ONLY} on the field. */
    public static final class ReadWriteGetter {
        private String sku;

        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        private String pin;

        public String getSku() {
            return sku;
        }

        public void setSku(String sku) {
            this.sku = sku;
        }

        @JsonProperty(access = JsonProperty.Access.READ_WRITE)
        public String getPin() {
            return pin;
        }

        public void setPin(String pin) {
            this.pin = pin;
        }
    }

    /** An interface whose PIN's getter is write-only. */
    public interface PinVault {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        String getPin();
    }

    /** A PIN overriding an interface's write-only getter. */
    public static final class InterfaceGetter extends Plain implements PinVault {
    }

    /** An abstract class whose PIN's getter is write-only, the getter abstract. */
    public abstract static class PinShelf {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        public abstract String getPin();
    }

    /** A PIN overriding an abstract superclass's write-only getter. */
    public static final class SuperclassGetter extends PinShelf {
        private String sku;
        private String pin;

        public String getSku() {
            return sku;
        }

        public void setSku(String sku) {
            this.sku = sku;
        }

        @Override
        public String getPin() {
            return pin;
        }

        public void setPin(String pin) {
            this.pin = pin;
        }
    }

    /** A PIN with a setter and no getter: Jackson reads it and has nothing to write it by. */
    public static final class SetterOnly {
        private String sku;
        private String pin;

        public String getSku() {
            return sku;
        }

        public void setSku(String sku) {
            this.sku = sku;
        }

        public void setPin(String pin) {
            this.pin = pin;
        }

        @Override
        public String toString() {
            return sku + ":" + (pin == null ? 0 : pin.length());
        }
    }

    /** A superclass declaring the PIN, unmarked, with a getter. */
    public abstract static class Located {
        private final String pin;

        protected Located(String pin) {
            this.pin = pin;
        }

        public String getPin() {
            return pin;
        }
    }

    /** A PIN inherited, marked write-only on the class's own creator's parameter. */
    public static final class OwnCreator extends Located {
        private final String sku;

        @JsonCreator
        public OwnCreator(
            @JsonProperty("sku") String sku,
            @JsonProperty(value = "pin", access = JsonProperty.Access.WRITE_ONLY) String pin
        ) {
            super(pin);
            this.sku = sku;
        }

        public String getSku() {
            return sku;
        }
    }

    /** A superclass declaring the PIN, marked write-only on its own creator's parameter. */
    public abstract static class Placed {
        private final String pin;

        @JsonCreator
        protected Placed(@JsonProperty(value = "pin", access = JsonProperty.Access.WRITE_ONLY) String pin) {
            this.pin = pin;
        }

        public String getPin() {
            return pin;
        }
    }

    /** A PIN inherited, marked write-only on the declaring class's creator's parameter, not the class's creator. */
    public static final class DeclaringCreator extends Placed {
        private final String sku;

        @JsonCreator
        public DeclaringCreator(@JsonProperty("sku") String sku, @JsonProperty("pin") String pin) {
            super(pin);
            this.sku = sku;
        }

        public String getSku() {
            return sku;
        }
    }
}
