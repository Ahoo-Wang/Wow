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
  sameFilterType,
  type DashboardViewConfig,
  type DashboardViewPanel,
  type FieldDefinition,
  type Issue,
  type IssuePath,
} from '../model/index.js';
import { filterFields, isPlainObject, issue } from '../filter/index.js';
import { boardCondition } from './merge.js';
import { shape } from './shape.js';

/**
 * Checks a data panel's wiring against the board's declared filter fields and
 * the panel view's reachable fields.
 */
export function validateBindings(
  panel: DashboardViewPanel,
  path: IssuePath,
  config: DashboardViewConfig,
  panelFields: readonly FieldDefinition[],
): { issues: Issue[] } {
  const issues: Issue[] = [];
  const globals = new Map(config.fields.map(field => [field.name, field]));
  const targets = new Map(panelFields.map(field => [field.name, field]));
  const bound = new Set<string>();

  if (!Array.isArray(panel.bindings))
    return { issues: [shape([...path, 'bindings'], 'array')] };
  panel.bindings.forEach((binding, index) => {
    const at: IssuePath = [...path, 'bindings', index];
    if (
      !isPlainObject(binding) ||
      typeof binding.dashboardField !== 'string' ||
      typeof binding.panelField !== 'string'
    ) {
      issues.push(shape(at, 'object'));
      return;
    }
    const global = globals.get(binding.dashboardField);
    const target = targets.get(binding.panelField);

    if (!global)
      issues.push(
        issue(
          'dashboard.binding.dashboard-field-unknown',
          [...at, 'dashboardField'],
          {
            field: binding.dashboardField,
          },
        ),
      );
    // One leaf can only become one condition: a global field mapped twice has
    // no defined boolean meaning.
    else if (bound.has(binding.dashboardField))
      issues.push(
        issue(
          'dashboard.binding.dashboard-field-duplicate',
          [...at, 'dashboardField'],
          {
            field: binding.dashboardField,
          },
        ),
      );
    if (global) bound.add(binding.dashboardField);

    // Said by the filter the reader sees on the board: the field it is wired
    // to is not one they could find anywhere (todo C).
    if (!target)
      issues.push(
        issue('dashboard.binding.panel-unknown', [...at, 'panelField'], {
          field: binding.panelField,
          filter: global?.label ?? binding.dashboardField,
        }),
      );

    if (binding.auto !== undefined && binding.auto !== true)
      issues.push(shape([...at, 'auto'], 'true'));
    if (binding.derived !== undefined && binding.derived !== true)
      issues.push(shape([...at, 'derived'], 'true'));

    // A filter reaches any field of its type (D22 F): a date one a `date`
    // or a `datetime`, a text one a `string` or an `enum`.
    if (global && target && !sameFilterType(global.kind, target.kind))
      issues.push(
        issue('dashboard.binding.kind-mismatch', at, {
          global: global.kind,
          panel: target.kind,
        }),
      );
  });

  // Partial mapping cannot preserve the tree's boolean meaning, so a panel
  // either carries the whole global filter or is reported as unbound.
  for (const field of filterFields(boardCondition(config)))
    if (!bound.has(field))
      issues.push(
        issue('dashboard.binding.missing', [...path, 'bindings'], { field }),
      );

  return { issues };
}
