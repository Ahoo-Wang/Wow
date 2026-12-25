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
  DataViewDefinition,
  PanelClick,
} from '@ahoo-wang/wow-view-engine';
import { isViewPanel, panelsOf } from '@ahoo-wang/wow-view-engine/spi';
import { currentPath } from './definitionFields.js';
import { resolvePanelDefinition } from './lookupModes.js';
import { isRecordObject, toolError } from './text.js';
import type { DashboardSurfaceBinding } from './types.js';
import { questionsOf, withheldGroups } from './withheldConditions.js';
import { hidesFilter, withheldOnPanel } from './withheldBoard.js';

interface PanelGroup {
  readonly alias: string;
  readonly withheld: boolean;
  /** Whether it groups by the field at `path`, by its name now or as declared. */
  readonly reads: (path: string) => boolean;
}

function groupsIn(
  config: unknown,
  definition: DataViewDefinition,
): PanelGroup[] {
  const analysis = config as Partial<AnalysisViewConfig> | undefined;
  if (analysis?.kind !== 'analysis') return [];
  const groups = analysis.groups ?? [];
  const withheld = withheldGroups(definition, { groups });
  return groups.map(group => ({
    alias: group.alias,
    withheld: withheld.has(group.alias),
    reads: path =>
      group.field !== undefined &&
      currentPath(definition, group.field) === currentPath(definition, path),
  }));
}

/**
 * The groups of the analysis `panelId` shows, and of the one it asks for, each
 * with whether its field is withheld: a press reads the rows shown.
 */
function groupsOf(
  runtime: DashboardSurfaceBinding['runtime'],
  panelId: string,
): PanelGroup[] {
  const state = runtime
    .getSnapshot()
    .panels.find(entry => entry.id === panelId);
  if (state?.panel.kind !== 'view' || !state.runtime) return [];
  const { definition } = state.runtime;
  return questionsOf(state.runtime.getSnapshot()).flatMap(config =>
    groupsIn(config, definition),
  );
}

/**
 * The groups of the view panel `panelId` will show once given `instanceId`
 * (or keeps), or `null` where that view is not known: the running view, the
 * view the board owns, or a system view of a known definition.
 */
function groupsAfter(
  { runtime, engine }: DashboardSurfaceBinding,
  panelId: string,
  instanceId: string | undefined,
): PanelGroup[] | null {
  const panel = panelsOf(runtime.getSnapshot().draft).find(
    entry => entry.id === panelId,
  );
  if (!panel || !isViewPanel(panel)) return [];
  if (instanceId === undefined || instanceId === panel.instanceId) {
    const running = runtime.panelRuntime?.(panelId);
    if (running) return groupsOf(runtime, panelId);
    const definition = resolvePanelDefinition(panel, runtime, engine);
    if (definition && panel.owned !== undefined) {
      return groupsIn(panel.owned.config, definition);
    }
  }
  const shown = instanceId ?? panel.instanceId;
  if (shown === undefined) return null;
  const definition = resolvePanelDefinition(
    { ...panel, instanceId: shown, owned: undefined },
    runtime,
    engine,
  );
  const parts = shown.split(':');
  const view =
    definition && parts[0] === 'system' && parts[1] === definition.id
      ? definition.views?.find(entry => entry.id === parts[2])
      : undefined;
  return view && definition ? groupsIn(view.config, definition) : null;
}

/**
 * Refuses a press or brush by a tool on a panel whose group wired to filter
 * `name` is withheld, or on the panel whose press set a withheld value of
 * `name`, whatever value the row gives: pressed again, the group a filter
 * holds clears it, so any value would be told whether it is held.
 */
export function maskedPressRefusal(
  { runtime, engine }: DashboardSurfaceBinding,
  panelId: string,
  name: string | undefined,
): ToolJsonObject | undefined {
  // Pressed again, a group a press of this panel set clears the filter: the
  // answer would say whether its withheld value is that row's.
  if (
    name !== undefined &&
    runtime.getSnapshot().filters.from?.[name] === panelId &&
    hidesFilter(name, runtime, engine)
  ) {
    return toolError(
      'forbidden',
      `Filter "${name}" holds a withheld value a press on panel "${panelId}" set: a press by a tool there would say whether it is that row's.`,
      {
        hint: 'Ask the user to press the group in the interface, or clear the filter first.',
      },
    );
  }
  const state = runtime
    .getSnapshot()
    .panels.find(entry => entry.id === panelId);
  if (state?.panel.kind !== 'view') return undefined;
  const wired = state.panel.bindings
    .filter(binding => binding.dashboardField === name)
    .map(binding => binding.panelField);
  const withheld = groupsOf(runtime, panelId)
    .filter(group => group.withheld && wired.some(group.reads))
    .map(group => group.alias);
  return withheld.length === 0
    ? undefined
    : toolError(
        'forbidden',
        `Panel "${panelId}" groups by a withheld field (${[...new Set(withheld)].join(', ')}): a press by a tool would set or clear filter "${name ?? ''}" by a value it is not shown.`,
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
  binding: DashboardSurfaceBinding,
  action: string,
  args: ToolJsonObject,
): ToolJsonObject | undefined {
  const { runtime, engine } = binding;
  const spec = isRecordObject(args.panelSpec) ? args.panelSpec : null;
  if (action !== 'update_panel' || typeof args.panelId !== 'string') {
    return undefined;
  }
  const panelId = args.panelId;
  const instanceId =
    typeof spec?.instanceId === 'string' ? spec.instanceId : undefined;
  // The press in force after the edit: the one given, else the panel's own
  // where the edit gives it another view.
  const kept =
    spec?.click === undefined && instanceId !== undefined
      ? panelsOf(runtime.getSnapshot().draft).find(each => each.id === panelId)
      : undefined;
  const click = (
    isRecordObject(spec?.click)
      ? spec.click
      : kept && isViewPanel(kept)
        ? (kept.click ?? null)
        : null
  ) as PanelClick | null;
  if (!click || click.kind === 'filter') return undefined;
  const known = groupsAfter(binding, panelId, instanceId);
  if (known === null) {
    return toolError(
      'forbidden',
      `The press on panel "${panelId}" would be judged against a view that is not known yet.`,
      {
        hint: 'Read the board again with view_inspect once the panel has loaded, or ask the user to set up the press in the interface.',
      },
    );
  }
  const groups = known;
  // A view or a board opened by a press takes the board's scope of the panel
  // with it, values of withheld filters included.
  const handed = runtime.handOver?.(panelId) ?? null;
  const scoped =
    (click.kind === 'view' || click.kind === 'dashboard') &&
    withheldOnPanel(
      runtime,
      engine,
      panelId,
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
                      group.reads(source.dimension as string)),
                )),
        ).length > 0
      : groups.some(group => group.withheld));
  return carried
    ? toolError(
        'forbidden',
        `The press set up on panel "${panelId}" would carry a withheld value off the board.`,
        {
          hint: 'Map only filters and groups that are not withheld, or ask the user to set up the press in the interface.',
        },
      )
    : undefined;
}
