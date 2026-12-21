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

/**
 * The field a board's time filter reaches a panel at on its own, as the
 * engine reads it (`panelTime` in the view engine's `canonical.ts`), for the
 * tools that judge where a time filter's value goes.
 */

import type {
  DashboardRuntime,
  DashboardViewPanel,
  DataViewDefinition,
  FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import { isViewPanel } from '@ahoo-wang/wow-view-engine/spi';

/** Issues of a panel whose view the engine cannot open: it is timed by nothing. */
const UNOPENED: ReadonlySet<string> = new Set([
  'dashboard.panel.unavailable',
  'dashboard.panel.failed',
  'dashboard.panel.definition-unknown',
  'dashboard.panel.view-unknown',
  'dashboard.panel.view-undeclared',
]);

/**
 * What the view of `panel` over `definition` says of time: the system
 * view's own field where it names one (`null` for a view read whole), else
 * the definition's; `undefined` where it says nothing or the engine cannot
 * open the view (a malformed system id, a system view the definition does
 * not declare, or a panel the board reports as not opened), which the
 * engine wires to nothing.
 */
export function panelTimeField(
  runtime: DashboardRuntime,
): (
  panel: DashboardViewPanel,
  definition: DataViewDefinition | null,
) => FieldDefinition | null | undefined {
  return (panel, definition) => {
    if (!definition) return undefined;
    const state = (runtime.getSnapshot().panels ?? []).find(
      entry => entry.id === panel.id,
    );
    if (
      state &&
      isViewPanel(state.panel) &&
      state.panel.instanceId === panel.instanceId &&
      state.issues.some(found => UNOPENED.has(found.code))
    ) {
      return undefined;
    }
    const id = panel.owned === undefined ? (panel.instanceId ?? '') : '';
    const parts = id.split(':');
    // An id in the system namespace that names no definition and view is
    // one the engine opens nothing for.
    if (id.startsWith('system:') && parts.length !== 3) return undefined;
    const system = parts.length === 3 && parts[0] === 'system';
    const view = system
      ? parts[1] === definition.id
        ? definition.views?.find(entry => entry.id === parts[2])
        : undefined
      : undefined;
    if (system && !view) return undefined;
    const own = view?.timeField;
    const name = own === undefined ? definition.timeField : own;
    if (name === undefined) return undefined;
    if (name === null) return null;
    return definition.fields.find(field => field.name === name) ?? null;
  };
}
