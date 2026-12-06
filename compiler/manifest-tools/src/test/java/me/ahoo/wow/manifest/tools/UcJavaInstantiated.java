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
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.PropertyMetadata;
import tools.jackson.databind.PropertyName;
import tools.jackson.databind.annotation.JsonValueInstantiator;
import tools.jackson.databind.deser.CreatorProperty;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.ValueInstantiator;
import tools.jackson.databind.deser.jdk.StringDeserializer;

/** A class read by a value instantiator of its own, whose creator properties have no member. */
@JsonValueInstantiator(UcJavaInstantiated.Instantiator.class)
public class UcJavaInstantiated {
    private final String sku;
    private final String secret;

    @JsonCreator
    public UcJavaInstantiated(
            @JsonProperty("sku") String sku,
            @JsonProperty("extra") String extra,
            @JsonProperty(value = "secret", access = JsonProperty.Access.WRITE_ONLY) String secret) {
        this.sku = sku;
        this.secret = secret;
    }

    public String getSku() {
        return sku;
    }

    public String getSecret() {
        return secret;
    }

    /** Reads {@code sku}, {@code extra} and {@code secret} through creator properties it builds with no member. */
    public static class Instantiator extends ValueInstantiator.Base {
        public Instantiator() {
            super(UcJavaInstantiated.class);
        }

        @Override
        public boolean canCreateFromObjectWith() {
            return true;
        }

        @Override
        public SettableBeanProperty[] getFromObjectArguments(DeserializationConfig config) {
            JavaType string = config.constructType(String.class);
            String[] names = {"sku", "extra", "secret"};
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
            return new UcJavaInstantiated((String) arguments[0], (String) arguments[1], (String) arguments[2]);
        }
    }
}
