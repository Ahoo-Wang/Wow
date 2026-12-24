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
 * Wiring and unwiring dashboard panels to board filters (`bindPanel` and
 * `unbindPanels`), kept separate from reach/options/auto-binding read helpers
 * in `wiring.ts` so `./spi` stays small.
 */

import {
  filterTypeOf,
  sameFilterType,
  type DashboardField,
  type DashboardViewConfig,
  type DashboardViewPanel,
  type FieldDefinition,
  type FieldReference,
  type OwnedView,
  type PanelBinding,
  overlaid,
  without,
} from '../model/index.js';
import { matchCompatibleField } from '../model/fieldMatch.js';
import { searchFieldOf } from '../filter/index.js';
import { FILTER_TYPE_OPERATOR, filtersOf } from './filters.js';
import { bindingsOf, clicksFilter, isViewPanel } from './panels.js';
import { isDateFilter } from './timeBindings.js';

/**
 * What of a data panel says which view it shows: the saved one it points
 * at, or the one it owns — all a panel being added has yet, before it has
 * an id or a place, and all that finding its fields reads.
 * @experimental
 */
export interface DataPanelSource {
  instanceId?: string;
  owned?: OwnedView;
  title?: string;
}

/**
 * The fields of the view a data panel shows that a board filter can be
 * wired to (`boardFieldsOf` in `boardFields.ts`), once it is known; `null` for a panel whose
 * view has not loaded, or cannot be — nothing is said about it.
 * @experimental
 */
export type PanelFields = (
  panel: DataPanelSource,
) => readonly FieldDefinition[] | null;

export function canWire(
  field: Pick<DashboardField, 'kind'>,
  candidate: FieldDefinition,
): boolean {
  if (!sameFilterType(field.kind, candidate.kind)) return false;
  const type = filterTypeOf(field.kind);
  if (type === null || candidate.operators === undefined) return true;
  return candidate.operators.includes(FILTER_TYPE_OPERATOR[type]);
}

/**
 * The fields of a panel a filter can be wired to: its view's fields of the
 * filter's type whose own operators admit the filter's operator, in the
 * definition's order. Empty for a filter of no type.
 */
export function wireableFields(
  field: Pick<DashboardField, 'kind'>,
  fields: readonly FieldDefinition[],
): FieldDefinition[] {
  return fields.filter(candidate => canWire(field, candidate));
}

/**
 * The board with one panel wired by hand to `panelField` for a filter, and
 * every other data panel not yet wired to it connected on its own where its
 * view has a field of that very name and of the filter's type — on any tab,
 * over any data. `connected` names the panels auto-connect wired,
 * for the reader to be told how many and to undo them (`unbindPanels`). A
 * search filter connects to every record panel's search box instead,
 * whatever it is called (`autoField`).
 *
 * An id filter with no candidate source of its own takes the one the field
 * wired by hand names. The same board when the filter or the panel is not
 * the board's, or the panel's view has no such field of that type.
 * @experimental
 */
export function bindPanel(
  config: DashboardViewConfig,
  name: string,
  panelId: string,
  panelField: string,
  fieldsOf: PanelFields,
): { config: DashboardViewConfig; connected: string[] } {
  const same = { config, connected: [] };
  const filter = filtersOf(config).find(field => field.name === name);
  const panel = viewPanel(config, panelId);
  const fields = panel ? fieldsOf(panel) : null;
  const target = fields?.find(field => field.name === panelField);
  if (!filter || !panel || !target) return same;
  if (!canWire(filter, target)) return same;

  const connected: string[] = [];
  const dated = isDateFilter(filter);
  const panels = config.panels.map(entry => {
    // Wired to a date filter by hand, a panel that read whole is timed again.
    if (entry === panel)
      return wire(
        dated ? (without(entry, 'ignoresTime') as DashboardViewPanel) : entry,
        name,
        panelField,
        false,
      );
    if (!isViewPanel(entry) || wiredTo(entry, name)) return entry;
    // A panel that reads whole is not wired to a date on its own.
    if (dated && entry.ignoresTime === true) return entry;
    const match = autoField(
      filter,
      fieldsOf(entry) ?? [],
      [panelField],
      target.reference ? [target.reference] : [],
    );
    if (!match) return entry;
    connected.push(entry.id);
    return wire(entry, name, match.name, true);
  });
  const remote =
    filter.remote === undefined && target.remote !== undefined
      ? target.remote
      : undefined;
  return {
    config: {
      ...config,
      fields:
        remote === undefined
          ? config.fields
          : config.fields.map(field =>
              field === filter ? { ...field, remote } : field,
            ),
      panels,
    },
    connected,
  };
}

/**
 * The board with these panels no longer wired to a filter. Taken off a date
 * filter by hand, a panel reads whole from then on (`ignoresTime`): the
 * board's time filter would otherwise wire it again on its own — now, or
 * once the board is down to that one date filter (D1). A change the author
 * did not make by hand — a filter retyped (`retypeFilter`) — says `byHand:
 * false`, and leaves that alone.
 * @experimental
 */
export function unbindPanels(
  config: DashboardViewConfig,
  name: string,
  panelIds: readonly string[],
  { byHand = true }: { byHand?: boolean } = {},
): DashboardViewConfig {
  let changed = false;
  const time =
    byHand &&
    isDateFilter(filtersOf(config).find(field => field.name === name));
  const panels = config.panels.map(panel => {
    if (!isViewPanel(panel) || !panelIds.includes(panel.id)) return panel;
    if (!wiredTo(panel, name)) return panel;
    changed = true;
    // A press that set this filter has no value for it any more (D22 I):
    // the panel goes back to the follow-up menu.
    const rest = clicksFilter(panel, name)
      ? (without(panel, 'click') as DashboardViewPanel)
      : panel;
    return {
      ...rest,
      bindings: bindingsOf(panel).filter(
        entry => entry.dashboardField !== name,
      ),
      ...(time ? { ignoresTime: true as const } : {}),
    };
  });
  return changed ? { ...config, panels } : config;
}

/**
 * The field auto-connect wires a filter through on a panel: prioritizes a
 * field sharing a matching `FieldReference` (`contextName.aggregateName` for
 * cross-entity wiring), disambiguating multiple fields of the same reference by
 * `names` and leaving ambiguous multi-reference panels unwired, then falls
 * back to the first of `names` the view has a field of the filter's type by. A
 * search filter is the exception: a search field's name is a handle, not a
 * path, so it wires to the view's search box.
 */
export function autoField(
  filter: DashboardField,
  fields: readonly FieldDefinition[],
  names: readonly string[],
  references: readonly FieldReference[] = [],
): FieldDefinition | undefined {
  if (filterTypeOf(filter.kind) === 'search') {
    const search = searchFieldOf(fields);
    return search && canWire(filter, search) ? search : undefined;
  }
  return matchCompatibleField(wireableFields(filter, fields), names, references)
    ?.field;
}

/** One panel wired to a filter through `panelField`, any old wire replaced. */
function wire(
  panel: DashboardViewPanel,
  name: string,
  panelField: string,
  auto: boolean,
): DashboardViewPanel {
  const existing = bindingsOf(panel).find(
    entry => entry.dashboardField === name,
  );
  const binding: PanelBinding = overlaid(
    existing ?? { dashboardField: name, panelField },
    {
      dashboardField: name,
      panelField,
      auto: auto ? true : undefined,
    },
  );
  return {
    ...panel,
    bindings: [
      ...bindingsOf(panel).filter(entry => entry.dashboardField !== name),
      binding,
    ],
  };
}

function wiredTo(panel: DashboardViewPanel, name: string): boolean {
  return bindingsOf(panel).some(entry => entry.dashboardField === name);
}

function viewPanel(
  config: DashboardViewConfig,
  id: string,
): DashboardViewPanel | undefined {
  return config.panels.find(
    (panel): panel is DashboardViewPanel =>
      isViewPanel(panel) && panel.id === id,
  );
}
