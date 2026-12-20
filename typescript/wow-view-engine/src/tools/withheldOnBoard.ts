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
import {
  shownOffBoard,
  withheldOnBoard,
  withheldPaths,
} from './shownConditions.js';
import { maskedGroupRefusal } from './shownMask.js';
import { formatBoundedList, toolError } from './text.js';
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
