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
 * What a tool may press on a board, and where a press it sets up may carry a
 * value off the board.
 */

import type { ToolJsonObject } from '../core/contract.js';
import type {
  AnalysisViewConfig,
  PanelClick,
} from '@ahoo-wang/wow-view-engine';
import { isRecordObject, toolError } from './text.js';
import type { DashboardSurfaceBinding } from './types.js';
import { withheldPaths } from './withheldConditions.js';
import { hidesFilter, withheldOnPanel } from './withheldBoard.js';

/** The groups of the analysis `panelId` shows, each with whether its field is withheld. */
function groupsOf(
  runtime: DashboardSurfaceBinding['runtime'],
  panelId: string,
): {
  readonly alias: string;
  readonly field?: string;
  readonly withheld: boolean;
}[] {
  const state = runtime
    .getSnapshot()
    .panels.find(entry => entry.id === panelId);
  if (state?.panel.kind !== 'view' || !state.runtime) return [];
  const config = state.runtime.getSnapshot().applied as unknown as
    Partial<AnalysisViewConfig> | undefined;
  if (config?.kind !== 'analysis') return [];
  const withholds = withheldPaths(state.runtime.definition);
  return (config.groups ?? []).map(group => ({
    alias: group.alias,
    ...(group.field === undefined ? {} : { field: group.field }),
    withheld: group.field !== undefined && withholds(group.field),
  }));
}

/**
 * Refuses a press or brush by a tool on a panel whose group wired to filter
 * `name` is withheld, whatever value the row gives: pressed again, the group
 * a filter holds clears it, so any value would be told whether it is held.
 */
export function maskedPressRefusal(
  runtime: DashboardSurfaceBinding['runtime'],
  panelId: string,
  name: string | undefined,
): ToolJsonObject | undefined {
  const state = runtime
    .getSnapshot()
    .panels.find(entry => entry.id === panelId);
  if (state?.panel.kind !== 'view') return undefined;
  const wired = new Set(
    state.panel.bindings
      .filter(binding => binding.dashboardField === name)
      .map(binding => binding.panelField),
  );
  const withheld = groupsOf(runtime, panelId)
    .filter(group => group.withheld && wired.has(group.field!))
    .map(group => group.alias);
  return withheld.length === 0
    ? undefined
    : toolError(
        'forbidden',
        `Panel "${panelId}" groups by a withheld field (${withheld.join(', ')}): a press by a tool would set or clear filter "${name ?? ''}" by a value it is not shown.`,
        {
          hint: 'Ask the user to press the group in the interface, or group by a field that is not withheld.',
        },
      );
}

/**
 * Refuses a press a tool sets up on panel `panelId` that would carry a
 * withheld value off the board: to another board, a filter or group named
 * whose value is withheld; to a view or a page, any group of a withheld field;
 * to a view or another board, the panel's scope where a withheld filter's
 * value is in it.
 */
export function withheldClickRefusal(
  { runtime, engine }: DashboardSurfaceBinding,
  action: string,
  args: ToolJsonObject,
): ToolJsonObject | undefined {
  const spec = isRecordObject(args.panelSpec) ? args.panelSpec : null;
  if (action !== 'update_panel' || typeof args.panelId !== 'string') {
    return undefined;
  }
  const click = (
    isRecordObject(spec?.click) ? spec.click : null
  ) as PanelClick | null;
  if (!click || click.kind === 'filter') return undefined;
  const groups = groupsOf(runtime, args.panelId);
  // A view or a board opened by a press takes the board's scope of the panel
  // with it, values of withheld filters included.
  const handed = runtime.handOver?.(args.panelId) ?? null;
  const scoped =
    (click.kind === 'view' || click.kind === 'dashboard') &&
    withheldOnPanel(
      runtime,
      engine,
      args.panelId,
      handed?.scopeFilter,
      handed?.filter,
    ).size > 0;
  const carried =
    scoped ||
    (click.kind === 'dashboard'
      ? Object.values(
          (isRecordObject(click.values) ? click.values : {}) as Record<
            string,
            unknown
          >,
        ).filter(
          (source): boolean =>
            isRecordObject(source) &&
            (typeof source.filter === 'string'
              ? hidesFilter(source.filter, runtime, engine)
              : typeof source.dimension === 'string' &&
                groups.some(
                  group =>
                    group.withheld &&
                    (group.alias === source.dimension ||
                      group.field === source.dimension),
                )),
        ).length > 0
      : groups.some(group => group.withheld));
  return carried
    ? toolError(
        'forbidden',
        `The press set up on panel "${args.panelId}" would carry a withheld value off the board.`,
        {
          hint: 'Map only filters and groups that are not withheld, or ask the user to set up the press in the interface.',
        },
      )
    : undefined;
}
