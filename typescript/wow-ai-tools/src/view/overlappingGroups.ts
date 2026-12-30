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

import type {
  AnalysisViewConfig,
  DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import { analysisScope } from '@ahoo-wang/wow-view-engine/spi';
import { isRecordObject } from './text.js';

/**
 * The aliases of `config`'s groups that overlap: those over a field holding a
 * list, which puts one record in as many groups as it has values, so that no
 * chart may add them up. It is what the engine's `overlappingOf` finds, and
 * what `fitCharts`, `splitBy` and `foldsSplit` take as `overlapping`.
 *
 * A group names a field of the innermost expanded element, else one of the
 * record: under `elements` a list either of them holds overlaps, and the
 * expanded element, counted once, does not. What a model wrote or a store
 * kept is read here before it was judged, so what is no group overlaps
 * nowhere.
 */
export function overlappingGroupsIn(
  definition: DataViewDefinition,
  config: Pick<AnalysisViewConfig, 'groups' | 'elements'>,
): ReadonlySet<string> {
  const found = new Set<string>();
  if (!definition.analysis || !Array.isArray(config.groups)) return found;
  const scope = analysisScope(definition, definition.analysis, config);
  for (const group of config.groups) {
    if (!isRecordObject(group)) continue;
    const field =
      scope.fields.get(group.field as string) ??
      scope.rootFields.find(({ name }) => name === group.field);
    if (field?.list === true) found.add(group.alias as string);
  }
  return found;
}
