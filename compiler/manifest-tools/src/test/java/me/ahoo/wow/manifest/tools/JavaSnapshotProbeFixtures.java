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

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Java fixtures exercising [StateSnapshotProbe] Java containers, arrays, constructors, and field filters. */
public final class JavaSnapshotProbeFixtures {
    private JavaSnapshotProbeFixtures() {
    }

    public static class PlainJavaValue {
        public String label = "v";
    }

    public static class JavaContainers {
        public static final String CONSTANT = "const";
        public final String fixed = "fixed";

        public String[] stringArray = new String[0];
        public List<Integer> intList = new ArrayList<>();
        public Collection<String> stringCollection = new ArrayList<>();
        @SuppressWarnings("rawtypes")
        public List rawList = new ArrayList();
        public List<Object> objectList = new ArrayList<>();
        public List<List<String>> nestedList = new ArrayList<>();
        public Set<String> stringSet = new LinkedHashSet<>();
        public Map<String, Integer> stringMap = new LinkedHashMap<>();
        public Map<Object, String> objectKeyMap = new LinkedHashMap<>();
        public Map<Integer, String> intKeyMap = new LinkedHashMap<>();
        @SuppressWarnings("rawtypes")
        public Map rawMap = new LinkedHashMap();
        public Optional<String> optString = Optional.empty();
    }

    public static class JavaIgnoredContainers {
        public String id = "i";

        @JsonIgnore
        public String[] ignoredArray = new String[0];

        @JsonIgnore
        public String[] ignoredSameLenArray = new String[]{"orig"};

        @JsonIgnore
        public Runnable[] interfaceArray = new Runnable[0];

        @JsonIgnore
        public Runnable[] nullInterfaceArray = null;

        @JsonIgnore
        public Iterable<String> iterableField = new ArrayList<>();

        @JsonIgnore
        public List<Runnable> interfaceList = new ArrayList<>();

        @JsonIgnore
        public List<?> wildcardList = new ArrayList<>();

        @JsonIgnore
        public List<List<List<List<List<List<String>>>>>> deepList = new ArrayList<>();

        @JsonIgnore
        public Map<Runnable, String> interfaceKeyMap = new LinkedHashMap<>();

        @JsonIgnore
        public PlainJavaValue plainBean = new PlainJavaValue();

        @JsonIgnore
        public PlainJavaValue nullPlainBean = null;
    }

    public static class JavaGenericBox<T> {
        public String label = "b";
        public T payload = null;
    }

    public static class JavaContentNullsState {
        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        public Map<String, String> labels = new LinkedHashMap<>();

        @JsonSetter(contentNulls = Nulls.SKIP)
        public List<String> items = new ArrayList<>();

        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        public String[] arrayItems = new String[0];

        @SuppressWarnings("rawtypes")
        @JsonSetter(contentNulls = Nulls.SKIP)
        public Iterable rawIterable = new ArrayList();

        @JsonSetter(contentNulls = Nulls.SKIP)
        public java.util.EnumSet<StateSnapshotProbeTest.Color> enumSet =
            java.util.EnumSet.noneOf(StateSnapshotProbeTest.Color.class);
    }

    public static class JavaSingleChoiceContainers {
        public String id = "i";

        @JsonIgnore
        public StateSnapshotProbeTest.SingleChoice[] choiceArray =
            new StateSnapshotProbeTest.SingleChoice[]{StateSnapshotProbeTest.SingleChoice.ONLY};

        @JsonIgnore
        public List<StateSnapshotProbeTest.SingleChoice> choiceList =
            Collections.singletonList(StateSnapshotProbeTest.SingleChoice.ONLY);

        @JsonIgnore
        public Map<String, StateSnapshotProbeTest.SingleChoice> choiceMap =
            Collections.singletonMap("__wow_probe__", StateSnapshotProbeTest.SingleChoice.ONLY);

        @JsonIgnore
        public Optional<StateSnapshotProbeTest.SingleChoice> choiceOpt =
            Optional.of(StateSnapshotProbeTest.SingleChoice.ONLY);
    }

    public static class PrivateNoArgWithCreator {
        private final String id;
        private String tag = "";

        private PrivateNoArgWithCreator() {
            this.id = "init";
        }

        @JsonCreator
        public PrivateNoArgWithCreator(@JsonProperty(value = "id", required = true) String id) {
            this.id = id;
        }

        public String getId() {
            return id;
        }

        public String getTag() {
            return tag;
        }

        public void setTag(String tag) {
            this.tag = tag;
        }
    }

    public static class UnpairedAnyGetterDirectName {
        public String id = "i";
        private Map<String, Object> extras = new LinkedHashMap<>();
        private int untouched = 0;

        @JsonAnyGetter
        public Map<String, Object> extras() {
            return extras;
        }

        public int untouchedOf() {
            return untouched;
        }
    }

    public static class SyntheticFieldHost {
        public class InnerJavaState {
            public int count = 0;
        }
    }
}
