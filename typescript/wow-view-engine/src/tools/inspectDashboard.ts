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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import {
  boardWidth,
  filterTypeOf,
  type DataViewConfig,
  type TextResolver,
} from '../model/index.js';
import { describeFilter } from '../filter/index.js';
import type { ViewRuntime } from '../runtime/index.js';
import type { DashboardSurfaceBinding } from './types.js';
import type {
  DashboardInspectOutput,
  ViewInspectBase,
} from './inspectTypes.js';
import {
  resolveJsonText,
  toToolJson,
  toToolJsonObject,
  truncateText,
} from './text.js';

export interface BuildDashboardInspectOptions {
  readonly base: ViewInspectBase;
  readonly binding: DashboardSurfaceBinding;
  readonly include: ReadonlySet<string>;
  readonly panelId?: string;
  readonly rowLimit: number;
  readonly resolver: TextResolver;
  readonly inspectPanelRuntime: (
    panelId: string,
    runtime: ViewRuntime<DataViewConfig>,
    rowLimit: number,
  ) => ToolJsonObject;
}

/** Builds a polymorphic `DashboardInspectOutput` snapshot for a `DashboardRuntime`. */
export function buildDashboardInspect({
  base,
  binding,
  include,
  panelId,
  rowLimit,
  resolver,
  inspectPanelRuntime,
}: BuildDashboardInspectOptions): DashboardInspectOutput {
  const runtime = binding.runtime;
  const snap = runtime.getSnapshot();
  const draft = snap.draft;
  const activeTabId = snap.tab;

  const tabs = draft.tabs.map(tab => ({
    id: tab.id,
    title: tab.title,
    active: tab.id === activeTabId,
    panelCount: snap.panels.filter(panel => panel.tab === tab.id).length,
  }));

  const timeGrouping = draft.timeGrouping
    ? {
        units: [...draft.timeGrouping.units],
        currentUnit: snap.filters.unit ?? draft.timeGrouping.default ?? null,
      }
    : null;

  const filters = draft.fields.map(field => {
    const type = filterTypeOf(field.kind) ?? 'text';
    const value = snap.filters.values[field.name] ?? null;
    const fromPanel = snap.filters.from?.[field.name] ?? null;
    const wired = runtime.wiredOptions(field.name);
    const options = field.options ?? wired ?? undefined;
    return toToolJsonObject({
      name: field.name,
      label: field.label,
      type,
      value: toToolJson(value),
      required: field.required === true,
      multiple: field.multiple === true,
      lockedByHost: false,
      crossFilteredFromPanelId: fromPanel,
      options: options?.map(option => ({
        value: option.value,
        label: option.label,
      })),
      searchable: field.remote !== undefined,
    });
  });

  const fixedScopeSummary = describeFilter(
    runtime.fields,
    draft.fixed,
    runtime.kinds,
  ).map(item => item.text);

  const panels = include.has('panels')
    ? snap.panels.map(panelState => {
        const panel = panelState.panel;
        if (panel.kind !== 'view') {
          const preview =
            panel.kind === 'heading' || panel.kind === 'markdown'
              ? truncateText(panel.content, 120)
              : panel.kind === 'image'
                ? (panel.alt ?? panel.src)
                : `${panel.items.length} links`;
          return toToolJsonObject({
            id: panel.id,
            kind: panel.kind,
            title: panel.title ?? panel.id,
            tabId: panelState.tab,
            layout: {
              x: panel.layout.x,
              y: panel.layout.y,
              w: panel.layout.w,
              h: panel.layout.h,
            },
            status: 'static',
            grouping: null,
            clickKind: 'follow_up',
            contentPreview: preview,
          });
        }

        const childSnap = panelState.runtime?.getSnapshot();
        const status = panelState.waiting
          ? 'waiting_inactive_tab'
          : panelState.issues.some(found => found.severity === 'error') ||
              childSnap?.query.status === 'error'
            ? 'error'
            : childSnap?.query.status === 'loading'
              ? 'loading'
              : 'ready';
        const mode = 'owned' in panel && panel.owned ? 'owned' : 'saved';
        const definitionId =
          'owned' in panel && panel.owned
            ? panel.owned.definitionId
            : panelState.runtime?.definition.id;
        const instanceId = 'instanceId' in panel ? panel.instanceId : undefined;
        const viewKind =
          panelState.runtime?.kind ??
          ('owned' in panel && panel.owned
            ? panel.owned.config.kind
            : undefined);
        return toToolJsonObject({
          id: panel.id,
          kind: 'view',
          title: panel.title ?? childSnap?.title ?? panel.id,
          tabId: panelState.tab,
          layout: {
            x: panel.layout.x,
            y: panel.layout.y,
            w: panel.layout.w,
            h: panel.layout.h,
          },
          source: {
            mode,
            definitionId,
            instanceId,
            viewKind,
          },
          status,
          grouping:
            panelState.grouping === 'taken'
              ? 'taken'
              : panelState.grouping === 'kept'
                ? 'kept'
                : null,
          clickKind: panelState.click?.kind ?? 'follow_up',
          bindings: panel.bindings.map(bindingEntry => ({
            dashboardField: bindingEntry.dashboardField,
            panelField: bindingEntry.panelField,
          })),
        });
      })
    : undefined;

  let panelDetail: ToolJsonObject | undefined;
  if (panelId) {
    const targetPanel = snap.panels.find(entry => entry.id === panelId);
    if (!targetPanel) {
      panelDetail = toToolJsonObject({
        ok: false,
        code: 'not_found',
        message: `Panel "${panelId}" was not found on dashboard "${binding.targetId}".`,
      });
    } else if (targetPanel.waiting) {
      panelDetail = toToolJsonObject({
        ok: false,
        code: 'waiting_inactive_tab',
        panelId,
        tabId: targetPanel.tab,
        message: `Panel "${panelId}" sits on an inactive tab and has not loaded yet. Switch to its tab with dashboard_control(action="show_tab") first.`,
      });
    } else if (!targetPanel.runtime) {
      panelDetail = toToolJsonObject({
        ok: false,
        code: 'unsupported',
        panelId,
        message: `Panel "${panelId}" does not have an active data runtime.`,
      });
    } else {
      panelDetail = inspectPanelRuntime(panelId, targetPanel.runtime, rowLimit);
    }
  }

  const output: DashboardInspectOutput = {
    ...base,
    kind: 'dashboard',
    editable: binding.editable !== false,
    building: snap.building,
    width: boardWidth(draft),
    history: {
      canUndo: snap.history.undo !== null,
      canRedo: snap.history.redo !== null,
    },
    tabs,
    activeTabId,
    timeGrouping,
    filters,
    fixedScopeSummary,
    ...(panels ? { panels } : {}),
    ...(panelDetail ? { panelDetail } : {}),
  };

  return resolveJsonText(
    output as unknown as ToolJsonObject,
    resolver,
  ) as unknown as DashboardInspectOutput;
}
