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
import type {
  AggregationFieldCapability,
  DefinitionNarrowing,
} from './definition.js';
import type { FieldDefinition } from './field.js';
import { isWithheldField } from './fieldSensitivity.js';

/**
 * Whether the scalar, non-fieldless field `name` may appear in a metric's own
 * condition, for both kernels that write one: an analysis
 * (`allowsMetricFilterField`) and the totals of a record view
 * (`summaryCurrency`).
 *
 * If the field has an `aggregation` entry, `inMetricFilter !== false` decides.
 * If `narrowDefinition` dropped that entry
 * (`capability.analysis.field-unavailable` in `narrowing.findings`), it is
 * refused (#9910) so narrowing cannot accidentally widen a field whose
 * `inMetricFilter: false` entry was removed. Otherwise, any non-sensitive
 * field is admitted, judged as `declared` says.
 */
export function admitsMetricFilter(
  narrowing: Pick<DefinitionNarrowing, 'findings'> | undefined,
  name: string,
  aggregation: Pick<AggregationFieldCapability, 'inMetricFilter'> | undefined,
  declared: Pick<FieldDefinition, 'sensitivity'> | undefined,
): boolean {
  if (aggregation !== undefined) return aggregation.inMetricFilter !== false;
  if (
    narrowing?.findings.some(
      finding =>
        finding.code === 'capability.analysis.field-unavailable' &&
        finding.params?.field === name,
    )
  )
    return false;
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
