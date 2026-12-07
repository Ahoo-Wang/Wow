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

import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.PropertyMetadata;
import tools.jackson.databind.PropertyName;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonValueInstantiator;
import tools.jackson.databind.deser.CreatorProperty;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.ValueInstantiator;
import tools.jackson.databind.deser.jdk.StringDeserializer;

/**
 * A declared type whose own description reads {@code extra}, which no getter writes, by its builder's property, read
 * as {@link Impl}, whose own value instantiator reads it through a creator property with no member (as
 * {@link UcJavaInstantiatedHeld.Impl}'s does). Jackson never builds the type by its builder: it reads it as {@link Impl}.
 */
@JsonDeserialize(as = UcBuiltInstantiatedHeld.Impl.class, builder = UcBuiltInstantiatedHeld.Builder.class)
public abstract class UcBuiltInstantiatedHeld {
    private final String sku;
    private final boolean extra;

    protected UcBuiltInstantiatedHeld(String sku, String extra) {
        this.sku = sku;
        this.extra = extra != null;
    }

    public String getSku() {
        return sku;
    }

    public boolean hasExtra() {
        return extra;
    }

    /** The declared type's own builder, which reads {@code sku} and {@code extra}. */
    public static class Builder {
        private String sku;
        private String extra;

        public Builder withSku(String sku) {
            this.sku = sku;
            return this;
        }

        public Builder withExtra(String extra) {
            this.extra = extra;
            return this;
        }

        public UcBuiltInstantiatedHeld build() {
            return new Impl(sku, extra);
        }
    }

    /** The class the declared type is read as, by its own value instantiator and no builder. */
    @JsonDeserialize
    @JsonValueInstantiator(Impl.Instantiator.class)
    public static class Impl extends UcBuiltInstantiatedHeld {
        public Impl(String sku, String extra) {
            super(sku, extra);
        }

        /** Reads {@code sku} and {@code extra} through creator properties it builds with no member. */
        public static class Instantiator extends ValueInstantiator.Base {
            public Instantiator() {
                super(Impl.class);
            }

            @Override
            public boolean canCreateFromObjectWith() {
                return true;
            }

            @Override
            public SettableBeanProperty[] getFromObjectArguments(DeserializationConfig config) {
                JavaType string = config.constructType(String.class);
                String[] names = {"sku", "extra"};
                SettableBeanProperty[] properties = new SettableBeanProperty[names.length];
                for (int index = 0; index < names.length; index++) {
                    // With its deserializer: Jackson asks a property without one for a converter on its (null) member.
                    properties[index] = CreatorProperty.construct(PropertyName.construct(names[index]), string, null,
                            null, null, null, index, null, PropertyMetadata.STD_OPTIONAL)
                            .withValueDeserializer(StringDeserializer.instance);
                }
                return properties;
            }

            @Override
            public Object createFromObjectWith(DeserializationContext context, Object[] arguments) {
                return new Impl((String) arguments[0], (String) arguments[1]);
            }
        }
    }
}
