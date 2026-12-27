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

import type { ToolJsonObject } from '../core/contract.js';
import { DASHBOARD_FILTER_TYPES } from '@ahoo-wang/wow-view-engine/spi';
import type {
  DashboardFilterType,
  FilterValue,
  PanelClick,
  PanelLayout,
  PanelPresentation,
} from '@ahoo-wang/wow-view-engine';
import type { ContentUrlRule } from './contentUrls.js';
import {
  addPanelMemberError,
  buildContentPatch,
  resolveAddPanelTabId,
  updatePanelMemberError,
  validateLayout,
  validateNewPanel,
  validatePanelSpecUrls,
} from './controlDashboardPanelValidation.js';
import { dateValueRefusal } from './filterMembers.js';
import { misplacedFilterRefusal } from './misplacedFilter.js';
import { isDateField } from './normalizeDateValue.js';
import {
  isRecordObject,
  summarizeIssues,
  toolError,
  toToolJsonObject,
} from './text.js';
import { readOwnedPanel } from './ownedPanelFilters.js';
import type { DashboardSurfaceBinding } from './types.js';
import { panelTitledByTool } from './withheldTitles.js';

const FILTER_TYPE_SET: ReadonlySet<string> = new Set(DASHBOARD_FILTER_TYPES);

function handlePanelDraftEdit(
  binding: DashboardSurfaceBinding,
  action: string,
  args: ToolJsonObject,
  urls: ContentUrlRule,
): ToolJsonObject | null {
  const runtime = binding.runtime;
  const draft = runtime.getSnapshot().draft;

  if (action === 'add_panel') {
    const spec = isRecordObject(args.panelSpec) ? args.panelSpec : null;
    if (!spec) {
      return toolError(
        'invalid_arguments',
        'action="add_panel" requires panelSpec.',
      );
    }
    const urlError = validatePanelSpecUrls(spec, urls, spec.kind);
    if (urlError) return toolError('invalid_arguments', urlError);
    const addMemberError = addPanelMemberError(spec);
    if (addMemberError) {
      return toolError('invalid_arguments', addMemberError.message, {
        hint: addMemberError.hint,
      });
    }
    const resolvedTab = resolveAddPanelTabId(args.tabId, spec.tabId);
    if (!resolvedTab.ok) {
      return toolError(
        'invalid_arguments',
        resolvedTab.message,
        resolvedTab.hint ? { hint: resolvedTab.hint } : undefined,
      );
    }
    const targetTabId = resolvedTab.tabId;
    const validated = validateNewPanel(spec);
    if (!validated.ok) {
      return toolError('invalid_arguments', validated.message);
    }
    const owned = isRecordObject(spec.owned) ? spec.owned : {};
    const misplaced = misplacedFilterRefusal(
      'dashboard_control(action: "add_panel")',
      'give the filter of a view the panel owns as panelSpec.owned.config.filter; a saved view (instanceId) keeps its own',
      [
        { name: '', given: args },
        { name: 'panelSpec', given: spec },
        { name: 'panelSpec.owned', given: owned },
      ],
      { name: 'panelSpec.owned.config', given: owned.config, isRead: true },
    );
    if (misplaced) return misplaced;
    const read = readOwnedPanel(binding.engine, validated.panel);
    if ('error' in read) return read.error;
    if (
      targetTabId !== undefined &&
      !draft.tabs.some(tab => tab.id === targetTabId)
    ) {
      return toolError(
        'not_found',
        `Tab "${targetTabId}" was not found on dashboard "${binding.targetId}".`,
      );
    }
    const placement =
      targetTabId !== undefined ? { tab: targetTabId } : undefined;
    const panelId = runtime.addPanel(read.panel, placement);
    if (!panelId)
      return toolError(
        'refused',
        'Could not add panel (dashboard may be at maximum panel capacity).',
      );
    panelTitledByTool(runtime, binding.engine, panelId);
    return toToolJsonObject({ ok: true, action, panelId });
  }

  if (action === 'update_panel') {
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    const spec = isRecordObject(args.panelSpec) ? args.panelSpec : null;
    if (!panelId || !spec) {
      return toolError(
        'invalid_arguments',
        'action="update_panel" requires panelId and panelSpec.',
      );
    }
    const existing = draft.panels.find(entry => entry?.id === panelId);
    if (!existing) {
      return toolError(
        'not_found',
        `Panel "${panelId}" was not found on dashboard "${binding.targetId}".`,
      );
    }
    const urlError = validatePanelSpecUrls(spec, urls, existing.kind);
    if (urlError) return toolError('invalid_arguments', urlError);
    const updateMemberError = updatePanelMemberError(existing, spec);
    if (updateMemberError) {
      return toolError('unsupported', updateMemberError.message, {
        hint: updateMemberError.hint,
      });
    }
    if (spec.tabId !== undefined) {
      if (typeof spec.tabId !== 'string' || spec.tabId.trim() === '') {
        return toolError(
          'invalid_arguments',
          'panelSpec.tabId must be a non-empty string.',
        );
      }
      if (!draft.tabs.some(tab => tab.id === spec.tabId)) {
        return toolError(
          'not_found',
          `Tab "${spec.tabId}" was not found on dashboard "${binding.targetId}".`,
        );
      }
    }
    let validatedLayout: PanelLayout | undefined;
    if (spec.layout !== undefined) {
      const checked = validateLayout(spec.layout);
      if (!checked.ok) {
        return toolError('invalid_arguments', checked.message);
      }
      validatedLayout = checked.layout;
    }
    const contentResult = buildContentPatch(existing, spec);
    if (!contentResult.ok) {
      return toolError(contentResult.code, contentResult.message);
    }

    const hasTitle = typeof spec.title === 'string';
    const hasTabId = typeof spec.tabId === 'string';
    const hasPresentation = spec.presentation !== undefined;
    const hasClick = spec.click !== undefined;
    const hasInstanceId = typeof spec.instanceId === 'string';
    if (
      !hasTitle &&
      !hasTabId &&
      validatedLayout === undefined &&
      !hasPresentation &&
      !hasClick &&
      !hasInstanceId &&
      !contentResult.hasContentChange
    ) {
      return toolError(
        'invalid_arguments',
        'panelSpec must include at least one updatable field (title, tabId, layout, presentation, click, instanceId, content, src, alt, fit, href, or items).',
      );
    }

    if (hasTitle) {
      runtime.renamePanel(panelId, spec.title as string);
      panelTitledByTool(runtime, binding.engine, panelId);
    }
    if (hasTabId) runtime.movePanelToTab(panelId, spec.tabId);
    if (validatedLayout !== undefined) runtime.place(panelId, validatedLayout);
    if (hasPresentation) {
      runtime.setPresentation(
        panelId,
        spec.presentation as unknown as PanelPresentation | null,
      );
    }
    if (hasClick) {
      runtime.setPanelClick(
        panelId,
        spec.click as unknown as PanelClick | null,
      );
    }
    if (hasInstanceId) {
      runtime.replacePanelView(panelId, spec.instanceId as string);
    }
    if (contentResult.hasContentChange) {
      runtime.editPanelContent(panelId, contentResult.patch);
    }
    return toToolJsonObject({ ok: true, action, panelId });
  }

  if (action === 'remove_panel') {
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    if (!panelId)
      return toolError(
        'invalid_arguments',
        'action="remove_panel" requires panelId.',
      );
    if (!draft.panels.some(entry => entry?.id === panelId)) {
      return toolError(
        'not_found',
        `Panel "${panelId}" was not found on dashboard "${binding.targetId}".`,
      );
    }
    runtime.removePanel(panelId);
    return toToolJsonObject({ ok: true, action, panelId });
  }

  if (action === 'duplicate_panel') {
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    if (!panelId)
      return toolError(
        'invalid_arguments',
        'action="duplicate_panel" requires panelId.',
      );
    const copyId = runtime.duplicatePanel(panelId);
    if (!copyId)
      return toolError('refused', `Could not duplicate panel "${panelId}".`);
    return toToolJsonObject({
      ok: true,
      action,
      panelId,
      duplicatedPanelId: copyId,
    });
  }

  return null;
}

function handleTabDraftEdit(
  binding: DashboardSurfaceBinding,
  args: ToolJsonObject,
): ToolJsonObject {
  const runtime = binding.runtime;
  const draft = runtime.getSnapshot().draft;
  const tabSpec = isRecordObject(args.tabSpec) ? args.tabSpec : null;
  if (!tabSpec || typeof tabSpec.op !== 'string') {
    return toolError(
      'invalid_arguments',
      'action="manage_tab" requires tabSpec { op, ... }.',
    );
  }
  if (tabSpec.op === 'add') {
    const title = typeof tabSpec.title === 'string' ? tabSpec.title : '';
    const id = runtime.addTab(title, 'Overview');
    if (!id) return toolError('refused', 'Could not add dashboard tab.');
    return toToolJsonObject({
      ok: true,
      action: 'manage_tab',
      op: 'add',
      tabId: id,
    });
  }
  if (
    tabSpec.op !== 'rename' &&
    tabSpec.op !== 'move' &&
    tabSpec.op !== 'remove'
  ) {
    return toolError(
      'invalid_arguments',
      `Unsupported tabSpec.op "${tabSpec.op}". Expected one of: add, rename, move, remove.`,
    );
  }
  const tabId = typeof tabSpec.tabId === 'string' ? tabSpec.tabId : '';
  if (!tabId) {
    return toolError(
      'invalid_arguments',
      `tabSpec.op="${tabSpec.op}" requires tabId.`,
    );
  }
  if (!draft.tabs.some(tab => tab.id === tabId)) {
    return toolError(
      'not_found',
      `Tab "${tabId}" was not found on dashboard "${binding.targetId}".`,
    );
  }
  if (tabSpec.op === 'rename') {
    if (typeof tabSpec.title !== 'string' || tabSpec.title.trim() === '') {
      return toolError(
        'invalid_arguments',
        'tabSpec.op="rename" requires a non-empty string "title".',
      );
    }
    runtime.renameTab(tabId, tabSpec.title);
  } else if (tabSpec.op === 'move') {
    if (
      typeof tabSpec.toIndex !== 'number' ||
      !Number.isFinite(tabSpec.toIndex) ||
      tabSpec.toIndex < 0
    ) {
      return toolError(
        'invalid_arguments',
        'tabSpec.op="move" requires a non-negative integer "toIndex".',
      );
    }
    runtime.moveTab(tabId, Math.floor(tabSpec.toIndex));
  } else {
    if (draft.tabs.length <= 1) {
      return toolError(
        'refused',
        'Cannot remove the last remaining tab on a dashboard.',
      );
    }
    runtime.removeTab(tabId);
  }
  return toToolJsonObject({
    ok: true,
    action: 'manage_tab',
    op: tabSpec.op,
    tabId,
  });
}

function handleFilterDraftEdit(
  binding: DashboardSurfaceBinding,
  args: ToolJsonObject,
): ToolJsonObject {
  const runtime = binding.runtime;
  const draft = runtime.getSnapshot().draft;
  const spec = isRecordObject(args.filterSpec) ? args.filterSpec : null;
  if (!spec || typeof spec.op !== 'string') {
    return toolError(
      'invalid_arguments',
      'action="manage_filter" requires filterSpec { op, ... }.',
    );
  }
  if (spec.op === 'add') {
    if (
      spec.type !== undefined &&
      (typeof spec.type !== 'string' || !FILTER_TYPE_SET.has(spec.type))
    ) {
      return toolError(
        'invalid_arguments',
        `Invalid filterSpec.type "${typeof spec.type === 'string' ? spec.type : typeof spec.type}". Expected one of: ${DASHBOARD_FILTER_TYPES.join(', ')}.`,
      );
    }
    const unheld =
      spec.type === 'date' &&
      dateValueRefusal(spec.defaultValue, 'in filterSpec.defaultValue');
    if (unheld) return toolError('invalid_arguments', unheld);
    const labelText =
      typeof spec.label === 'string'
        ? spec.label
        : typeof spec.name === 'string'
          ? spec.name
          : 'Filter';
    const name = runtime.addFilter({
      label: labelText,
      type: (typeof spec.type === 'string'
        ? spec.type
        : 'text') as DashboardFilterType,
    });
    if (!name) return toolError('refused', 'Could not add dashboard filter.');
    if (typeof spec.multiple === 'boolean') {
      runtime.setFilterMultiple(name, spec.multiple);
    }
    if (spec.defaultValue !== undefined) {
      runtime.setFilterDefault(name, spec.defaultValue as FilterValue | null);
    }
    if (typeof spec.required === 'boolean') {
      runtime.setFilterRequired(name, spec.required);
    }
    return toToolJsonObject({
      ok: true,
      action: 'manage_filter',
      op: 'add',
      filterName: name,
    });
  }
  if (
    spec.op !== 'rename' &&
    spec.op !== 'retype' &&
    spec.op !== 'update' &&
    spec.op !== 'bind' &&
    spec.op !== 'unbind' &&
    spec.op !== 'remove'
  ) {
    return toolError(
      'invalid_arguments',
      `Unsupported filterSpec.op "${spec.op}". Expected one of: add, rename, retype, update, bind, unbind, remove.`,
    );
  }
  const name = typeof spec.name === 'string' ? spec.name : '';
  if (!name) {
    return toolError(
      'invalid_arguments',
      `filterSpec.op="${spec.op}" requires filterSpec.name.`,
    );
  }
  const field = draft.fields.find(entry => entry?.name === name);
  if (!field) {
    return toolError(
      'not_found',
      `Dashboard filter "${name}" was not found on dashboard "${binding.targetId}".`,
    );
  }
  if (spec.op === 'rename') {
    if (typeof spec.label !== 'string' || spec.label.trim() === '') {
      return toolError(
        'invalid_arguments',
        'filterSpec.op="rename" requires a non-empty string "label".',
      );
    }
    runtime.renameFilter(name, spec.label);
  } else if (spec.op === 'retype') {
    if (typeof spec.type !== 'string' || !FILTER_TYPE_SET.has(spec.type)) {
      return toolError(
        'invalid_arguments',
        `filterSpec.op="retype" requires a valid type (${DASHBOARD_FILTER_TYPES.join(', ')}).`,
      );
    }
    runtime.retypeFilter(name, spec.type as DashboardFilterType);
  } else if (spec.op === 'update') {
    const hasDefault = spec.defaultValue !== undefined;
    const hasRequired = typeof spec.required === 'boolean';
    const hasMultiple = typeof spec.multiple === 'boolean';
    if (!hasDefault && !hasRequired && !hasMultiple) {
      return toolError(
        'invalid_arguments',
        'filterSpec.op="update" requires at least one of defaultValue, required, or multiple.',
      );
    }
    const unheld =
      isDateField(field) &&
      dateValueRefusal(spec.defaultValue, 'in filterSpec.defaultValue');
    if (unheld) return toolError('invalid_arguments', unheld);
    if (hasMultiple) {
      runtime.setFilterMultiple(name, spec.multiple as boolean);
    }
    if (hasDefault) {
      runtime.setFilterDefault(name, spec.defaultValue as FilterValue | null);
    }
    if (hasRequired) {
      runtime.setFilterRequired(name, spec.required as boolean);
    }
  } else if (spec.op === 'bind') {
    if (
      typeof spec.panelId !== 'string' ||
      spec.panelId.trim() === '' ||
      typeof spec.panelField !== 'string' ||
      spec.panelField.trim() === ''
    ) {
      return toolError(
        'invalid_arguments',
        'filterSpec.op="bind" requires non-empty string "panelId" and "panelField".',
      );
    }
    const targetPanel = draft.panels.find(entry => entry?.id === spec.panelId);
    if (!targetPanel) {
      return toolError(
        'not_found',
        `Panel "${spec.panelId}" was not found on dashboard "${binding.targetId}".`,
      );
    }
    if (targetPanel.kind !== 'view') {
      return toolError(
        'unsupported',
        `Panel "${spec.panelId}" is a static content panel and cannot be bound to a filter.`,
      );
    }
    const connected = runtime.bindPanel(name, spec.panelId, spec.panelField);
    const boundPanel = runtime
      .getSnapshot()
      .draft.panels.find(entry => entry?.id === spec.panelId);
    const wired =
      boundPanel?.kind === 'view' &&
      (boundPanel.bindings ?? []).some(
        wire =>
          wire.dashboardField === name && wire.panelField === spec.panelField,
      );
    if (!wired) {
      return toolError(
        'refused',
        `Could not bind dashboard filter "${name}" to field "${spec.panelField}" on panel "${spec.panelId}".`,
        {
          hint: `Inspect the panel's fields and filter type compatibility via view_inspect(panelId: "${spec.panelId}") before binding.`,
        },
      );
    }
    return toToolJsonObject({
      ok: true,
      action: 'manage_filter',
      op: 'bind',
      filterName: name,
      connectedPanels: connected,
    });
  } else if (spec.op === 'unbind') {
    if (typeof spec.panelId !== 'string' || spec.panelId.trim() === '') {
      return toolError(
        'invalid_arguments',
        'filterSpec.op="unbind" requires a non-empty string "panelId".',
      );
    }
    if (!draft.panels.some(entry => entry?.id === spec.panelId)) {
      return toolError(
        'not_found',
        `Panel "${spec.panelId}" was not found on dashboard "${binding.targetId}".`,
      );
    }
    runtime.unbindPanels(name, [spec.panelId], { byHand: true });
  } else {
    runtime.removeFilter(name);
  }
  return toToolJsonObject({
    ok: true,
    action: 'manage_filter',
    op: spec.op,
    filterName: name,
  });
}

/**
 * Handles in-memory draft editing commands for `dashboard_control`; every
 * URL a panel is given is held to `urls`.
 */
export function handleDraftEdit(
  binding: DashboardSurfaceBinding,
  action: string,
  args: ToolJsonObject,
  urls: ContentUrlRule,
): ToolJsonObject {
  const runtime = binding.runtime;
  if (action === 'enter_edit' || action === 'exit_edit') {
    const building = action === 'enter_edit';
    runtime.setBuilding(building);
    return toToolJsonObject({ ok: true, action, building });
  }
  let result: ToolJsonObject;
  if (action === 'revert') {
    runtime.revert();
    result = toToolJsonObject({
      ok: true,
      action,
      dirty: runtime.getSnapshot().dirty,
    });
  } else if (action === 'undo' || action === 'redo') {
    const step = action === 'undo' ? runtime.undo() : runtime.redo();
    result = toToolJsonObject({
      ok: true,
      action,
      [action === 'undo' ? 'undone' : 'redone']: step !== null,
      history: runtime.getSnapshot().history,
    });
  } else {
    if (!runtime.getSnapshot().building) runtime.setBuilding(true);
    if (action === 'set_width') {
      if (args.width !== 'fixed' && args.width !== 'full') {
        return toolError(
          'invalid_arguments',
          'action="set_width" requires width="fixed" or "full".',
        );
      }
      runtime.setWidth(args.width);
      result = toToolJsonObject({ ok: true, action, width: args.width });
    } else if (action === 'manage_tab') {
      result = handleTabDraftEdit(binding, args);
    } else if (action === 'manage_filter') {
      result = handleFilterDraftEdit(binding, args);
    } else {
      result =
        handlePanelDraftEdit(binding, action, args, urls) ??
        toolError('invalid_arguments', `Unsupported edit action "${action}".`);
    }
  }
  if (result.ok !== true) return result;
  const issues = summarizeIssues(
    runtime.getSnapshot().issues.filter(found => found.severity === 'error'),
  );
  return issues.length > 0 ? { ...result, issues } : result;
}
