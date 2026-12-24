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
 * Which field of which panel a board filter narrows (D22 G): the fields a
 * filter can be wired to on a panel, wiring one by hand and auto-connecting
 * the rest — every other panel, on any tab and over any data, with a field
 * of the same name and the same type (user ruling: 同名同类型即接，跨定义也接)
 * — and what reaches each panel, so a panel a filter does not reach can say
 * so (「不受此筛选影响」).
 */

import {
  type DashboardPanel,
  type DashboardViewConfig,
  type FieldDefinition,
  type FieldOption,
  type FieldReference,
  type PanelBinding,
} from '../model/index.js';
import { sameEntityReference } from '../model/fieldMatch.js';
export { sameEntityReference } from '../model/fieldMatch.js';
import { filtersOf } from './filters.js';
import { bindingsOf, isViewPanel } from './panels.js';
import { autoField, type PanelFields, wireableFields } from './bind.js';

export {
  bindPanel,
  type DataPanelSource,
  type PanelFields,
  unbindPanels,
  wireableFields,
} from './bind.js';

/**
 * What one filter does to one data panel: wired, through which field, and
 * whether auto-connect made the wire; or not wired, and why — its view has
 * no field of the filter's type (「没有可接的字段」), or it has one nobody
 * chose (`unwired`).
 */
export type FilterReach =
  | { wired: true; field: string; auto: boolean }
  | { wired: false; why: 'no-field' | 'unwired' };

/**
 * What every filter of the board does to one panel, by filter name; an
 * empty record for a content panel. A panel whose fields are not known yet
 * (`fields` is `null`) is answered for its wires alone: an unwired filter
 * cannot be told apart from one with nothing to wire, so it is left out.
 */
export function filterReach(
  config: DashboardViewConfig,
  panel: DashboardPanel,
  fields: readonly FieldDefinition[] | null,
): Record<string, FilterReach> {
  const reach: Record<string, FilterReach> = {};
  if (!isViewPanel(panel)) return reach;
  const bindings = bindingsOf(panel);
  for (const field of filtersOf(config)) {
    const binding = bindings.find(entry => entry.dashboardField === field.name);
    if (binding)
      reach[field.name] = {
        wired: true,
        field: binding.panelField,
        auto: binding.auto === true,
      };
    else if (fields !== null)
      reach[field.name] = {
        wired: false,
        why: wireableFields(field, fields).length > 0 ? 'unwired' : 'no-field',
      };
  }
  return reach;
}

/**
 * The filters that reach at least one panel on a tab (`null`: a board
 * without tabs). A filter outside it narrows nothing the reader is looking
 * at, which the filter bar shows by dimming it.
 */
export function filtersOnTab(
  panels: readonly {
    tab: string | null;
    reach: Readonly<Record<string, FilterReach>>;
  }[],
  tab: string | null,
): Set<string> {
  const reaching = new Set<string>();
  for (const panel of panels)
    if (panel.tab === tab)
      for (const [name, reach] of Object.entries(panel.reach))
        if (reach.wired) reaching.add(name);
  return reaching;
}

/**
 * The fixed list the fields a filter is wired to offer, merged — what a
 * category filter picks from when it has no list of its own (「值从哪来：接上的字段」, as
 * Metabase's category filter does): every
 * option of every wired field that declares some (an `enum`'s), the same
 * code once, under the label it first comes with. A reader picks 「待出库」
 * and the filter holds `PENDING`, which is what the fields store.
 *
 * `null` when no wired field declares a list — then the values the data
 * holds are counted instead (`DashboardRuntime.valueCandidates`), or typed.
 * A wired field without a list beside ones with one is picked for from
 * the list: the list is the declared vocabulary of those values.
 */
export function wiredOptions(
  config: DashboardViewConfig,
  name: string,
  fieldsOf: PanelFields,
): FieldOption[] | null {
  const merged = new Map<string, FieldOption>();
  for (const panel of config.panels) {
    if (!isViewPanel(panel)) continue;
    const binding = bindingsOf(panel).find(
      entry => entry.dashboardField === name,
    );
    if (!binding) continue;
    const field = fieldsOf(panel)?.find(
      entry => entry.name === binding.panelField,
    );
    for (const option of field?.options ?? []) {
      const key = `${typeof option.value}:${String(option.value)}`;
      if (!merged.has(key))
        merged.set(key, { value: option.value, label: option.label });
    }
  }
  return merged.size > 0 ? [...merged.values()] : null;
}

/**
 * The wires auto-connect gives a panel about to be added (以后新加的 面板同样自动接): for
 * each filter it has no wire for, a field of its view
 * with the name the filter is already wired through elsewhere — the most
 * wired name first — or the filter's own name, and of the filter's type;
 * for a search filter, the view's search box (`autoField`).
 */
export function autoBindings(
  config: DashboardViewConfig,
  fields: readonly FieldDefinition[],
  given: readonly PanelBinding[] = [],
  fieldsOf?: PanelFields,
): PanelBinding[] {
  const bindings: PanelBinding[] = [];
  for (const filter of filtersOf(config)) {
    if (given.some(entry => entry.dashboardField === filter.name)) continue;
    const match = autoField(
      filter,
      fields,
      wiredNames(config, filter.name),
      fieldsOf ? wiredReferences(config, filter.name, fieldsOf) : [],
    );
    if (match)
      bindings.push({
        dashboardField: filter.name,
        panelField: match.name,
        auto: true,
      });
  }
  return bindings;
}

/** References held by fields already wired to `name` on the board. */
function wiredReferences(
  config: DashboardViewConfig,
  name: string,
  fieldsOf: PanelFields,
): FieldReference[] {
  const refs: FieldReference[] = [];
  for (const panel of config.panels) {
    if (!isViewPanel(panel)) continue;
    const binding = bindingsOf(panel).find(
      entry => entry.dashboardField === name,
    );
    if (!binding) continue;
    const field = fieldsOf(panel)?.find(
      entry => entry.name === binding.panelField,
    );
    if (
      field?.reference &&
      !refs.some(existing => sameEntityReference(existing, field.reference))
    ) {
      refs.push(field.reference);
    }
  }
  return refs;
}

/**
 * The names a filter is wired through on the board, the most used first,
 * then its own name.
 */
function wiredNames(config: DashboardViewConfig, name: string): string[] {
  const counts = new Map<string, number>();
  for (const panel of config.panels)
    if (isViewPanel(panel))
      for (const binding of bindingsOf(panel))
        if (binding.dashboardField === name)
          counts.set(
            binding.panelField,
            (counts.get(binding.panelField) ?? 0) + 1,
          );
  const names = [...counts.entries()]
    .sort((a, b) => b[1] - a[1])
    .map(([field]) => field);
  return names.includes(name) ? names : [...names, name];
}
