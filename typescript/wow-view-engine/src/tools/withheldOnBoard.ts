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
 * What `dashboard_control` asks of a board's withheld filters before it acts:
 * whether one's value may be answered, whether a press names a group, and
 * whether a panel opened on its own would show what the board withholds.
 */

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '../model/index.js';
import { withheldWires } from './lookupModes.js';
import {
  leavesIn,
  shownOffBoard,
  withheldOnBoard,
  withheldPaths,
} from './shownConditions.js';
import { maskedGroupRefusal } from './shownMask.js';
import { formatBoundedList, isRecordObject, toolError } from './text.js';
import type { DashboardSurfaceBinding } from './types.js';

/** Whether the filter `name` is one whose value is not shown. */
export function hidesFilter(
  name: string,
  runtime: DashboardSurfaceBinding['runtime'],
  engine: DashboardSurfaceBinding['engine'],
): boolean {
  const field = runtime.fields.find(entry => entry.name === name);
  return field !== undefined && withheldOnBoard(runtime, engine)(field);
}

/**
 * The refusal of a press on a group that is masked: the one of the panel's
 * groups whose field the filter `name` is wired to there.
 */
export function maskedPressRefusal(
  runtime: DashboardSurfaceBinding['runtime'],
  panelId: string,
  name: string | undefined,
  ...rows: readonly RecordData[]
): ToolJsonObject | undefined {
  const state = runtime
    .getSnapshot()
    .panels.find(entry => entry.id === panelId);
  const ran = state?.runtime?.getSnapshot().result?.config;
  if (state?.panel.kind !== 'view' || ran?.kind !== 'analysis')
    return undefined;
  const withholds = withheldPaths(state.runtime!.definition);
  const wired = new Set(
    state.panel.bindings
      .filter(binding => binding.dashboardField === name)
      .map(binding => binding.panelField),
  );
  return maskedGroupRefusal(
    ran.groups
      .filter(
        group =>
          group.field !== undefined &&
          wired.has(group.field) &&
          withholds(group.field),
      )
      .map(group => group.alias),
    ...rows,
  );
}

/**
 * The refusal to open a panel on its own where a withheld filter is wired to a
 * field its view shows: opened, its conditions are that view's.
 */
export function openedPanelRefusal(
  { runtime, engine }: DashboardSurfaceBinding,
  panelId: string,
): ToolJsonObject | undefined {
  const handed = runtime.handOver(panelId);
  const shown = shownOffBoard(
    runtime,
    engine,
    panelId,
    handed?.scopeFilter,
    handed?.filter,
    // One not in front keeps the scope it last ran under.
    runtime.panelRuntime(panelId)?.scopeFilter,
  );
  return shown.length === 0
    ? undefined
    : toolError(
        'forbidden',
        `Panel "${panelId}" runs under a withheld dashboard filter on ${formatBoundedList(shown)}, whose value the opened view of "${runtime.panelDefinition(panelId)?.id ?? ''}" would show.`,
        {
          hint: 'Ask the user to open the panel in the interface, or clear the filter first.',
        },
      );
}

/** The filter and the panel whose wires an edit takes off, if it takes any. */
function unwiring(
  action: string,
  args: ToolJsonObject,
): { readonly panelId: string; readonly name?: string } | undefined {
  if (action === 'manage_filter' && isRecordObject(args.filterSpec)) {
    const { op, name, panelId } = args.filterSpec;
    return (op === 'unbind' || op === 'bind') &&
      typeof name === 'string' &&
      typeof panelId === 'string'
      ? { panelId, name }
      : undefined;
  }
  const replaces =
    action === 'remove_panel' ||
    (action === 'update_panel' &&
      isRecordObject(args.panelSpec) &&
      args.panelSpec.instanceId !== undefined);
  return replaces && typeof args.panelId === 'string'
    ? { panelId: args.panelId }
    : undefined;
}

/**
 * The refusal of an edit that takes the last wire to a withheld field off a
 * filter whose value is stored with the board, as its default or in the fixed
 * scope: saved so, nothing of the board would say any more that it is one.
 */
export function lastWireRefusal(
  { runtime }: DashboardSurfaceBinding,
  action: string,
  args: ToolJsonObject,
): ToolJsonObject | undefined {
  const edit = unwiring(action, args);
  if (!edit) return undefined;
  const { draft } = runtime.getSnapshot();
  const found = draft.fields.find(({ name, default: stored }) => {
    if (edit.name !== undefined && edit.name !== name) return false;
    const wires = withheldWires(name, runtime);
    return (
      wires.length > 0 &&
      wires.every(panelId => panelId === edit.panelId) &&
      ((stored !== undefined && stored !== null) ||
        leavesIn(draft.fixed, field => field === name).length > 0)
    );
  });
  return found
    ? toolError(
        'forbidden',
        `Dashboard filter "${found.name}" stores a value with the dashboard, and panel "${edit.panelId}" holds its last wire to a withheld field: without it the value would be shown.`,
        {
          hint: `Clear the filter's default first (manage_filter update with defaultValue: null), or ask the user to make this change in the interface.`,
        },
      )
    : undefined;
}
