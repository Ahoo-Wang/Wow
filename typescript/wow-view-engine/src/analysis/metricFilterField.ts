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

import {
  SensitivityLevel,
  sensitivityLevelOf,
} from '@ahoo-wang/wow-client/dsl';
import { isWithheldField, type DataViewDefinition } from '../model/index.js';
import type { AnalysisScope } from './capability.js';

/**
 * Whether a scalar, non-fieldless field in `scope.fields` may appear in a
 * metric's own condition.
 *
 * If the field has an entry in `scope.aggregations`, `inMetricFilter !== false`
 * decides. If `narrowDefinition` dropped the field's aggregation entry
 * (`capability.analysis.field-unavailable` in `definition.narrowing.findings`),
 * it is refused (#9910) so narrowing cannot accidentally widen a field whose
 * `inMetricFilter: false` entry was removed. Otherwise, any non-sensitive
 * filterable scalar field in `scope.fields` is admitted.
 */
export function allowsMetricFilterField(
  definition: Pick<DataViewDefinition, 'narrowing'> | undefined,
  scope: Pick<AnalysisScope, 'aggregations' | 'fields'>,
  field: string,
): boolean {
  const entry = scope.aggregations.get(field);
  if (entry !== undefined) return entry.inMetricFilter !== false;
  if (
    definition?.narrowing?.findings.some(
      finding =>
        finding.code === 'capability.analysis.field-unavailable' &&
        finding.params?.field === field,
    )
  )
    return false;
  const declared = scope.fields.get(field);
  const sensitivity = declared?.sensitivity;
  if (sensitivity === undefined) return true;
  if (sensitivity.comparable !== true) return false;
  if (isWithheldField(declared)) {
    return (
      sensitivityLevelOf(sensitivity.level) === SensitivityLevel.DISPLAY &&
      (sensitivity.aggregationFilterable === true ||
        sensitivity.aggregatable === true)
    );
  }
  return sensitivity.aggregatable !== false;
}
