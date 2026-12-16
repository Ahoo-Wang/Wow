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
import type {
  DashboardFilterType,
  FilterValue,
  PanelClick,
  PanelLayout,
  PanelPresentation,
} from '../model/index.js';
import type { NewPanel } from '../dashboard/index.js';
import type { DashboardSurfaceBinding } from './types.js';
import { isRecordObject, toolError, toToolJsonObject } from './text.js';

const MARKDOWN_LINK_RE = /\]\(\s*(?:<([^>]+)>|([^)\s]+))/g;
const MARKDOWN_REF_DEF_RE = /^\s*\[[^\]]+\]:\s*(?:<([^>]+)>|(\S+))/gm;
const MARKDOWN_AUTOLINK_RE = /<([a-zA-Z][a-zA-Z0-9+.-]*:[^>]+)>/g;
const HTML_URL_ATTR_RE =
  /\b(?:href|src)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/gi;

/**
 * Validates that a dashboard content-panel URL uses only `http:`, `https:`,
 * a relative path, or a hash fragment — rejecting `javascript:`, `vbscript:`,
 * `data:text/html`, `data:image/svg+xml`, and all other non-HTTP schemes.
 */
export function isSafePanelUrl(raw: string): boolean {
  // Strip ASCII control characters & trim whitespace so obfuscations like
  // "java\tscript:..." or " javascript:..." cannot bypass scheme checks.
  // eslint-disable-next-line no-control-regex
  const cleaned = raw.replace(/[\u0000-\u001f\u007f]/g, '').trim();
  if (cleaned === '') return false;
  if (cleaned.startsWith('#')) return true;
  if (/^[/\\]{2}/.test(cleaned) || cleaned.startsWith('\\')) return false;
  if (
    cleaned.startsWith('/') ||
    cleaned.startsWith('./') ||
    cleaned.startsWith('../')
  ) {
    return true;
  }
  const schemeMatch = /^([a-zA-Z][a-zA-Z0-9+.-]*):/.exec(cleaned);
  if (schemeMatch) {
    const scheme = schemeMatch[1].toLowerCase();
    return scheme === 'http' || scheme === 'https';
  }
  // Reject colon before first path/query/hash delimiter (malformed scheme).
  const firstDelimiter = cleaned.search(/[/?#]/);
  const head =
    firstDelimiter === -1 ? cleaned : cleaned.slice(0, firstDelimiter);
  return !head.includes(':');
}

function findUnsafeMarkdownUrl(content: string): string | null {
  for (const regex of [
    MARKDOWN_LINK_RE,
    MARKDOWN_REF_DEF_RE,
    MARKDOWN_AUTOLINK_RE,
    HTML_URL_ATTR_RE,
  ]) {
    regex.lastIndex = 0;
    let match: RegExpExecArray | null;
    while ((match = regex.exec(content)) !== null) {
      const candidate = match[1] ?? match[2] ?? match[3] ?? '';
      if (!isSafePanelUrl(candidate)) {
        return candidate;
      }
    }
  }
  return null;
}

function validatePanelSpecUrls(
  spec: Readonly<Record<string, unknown>>,
): string | null {
  if (typeof spec.src === 'string' && !isSafePanelUrl(spec.src)) {
    return `Unsafe panel image src URL rejected: "${spec.src}". Only http:, https:, relative, or hash URLs are allowed.`;
  }
  if (typeof spec.href === 'string' && !isSafePanelUrl(spec.href)) {
    return `Unsafe panel href URL rejected: "${spec.href}". Only http:, https:, relative, or hash URLs are allowed.`;
  }
  if (Array.isArray(spec.items)) {
    for (const item of spec.items) {
      if (
        isRecordObject(item) &&
        typeof item.href === 'string' &&
        !isSafePanelUrl(item.href)
      ) {
        return `Unsafe link panel item href URL rejected: "${item.href}". Only http:, https:, relative, or hash URLs are allowed.`;
      }
    }
  }
  if (
    isRecordObject(spec.click) &&
    typeof spec.click.url === 'string' &&
    !isSafePanelUrl(spec.click.url)
  ) {
    return `Unsafe panel click url rejected: "${spec.click.url}". Only http:, https:, relative, or hash URLs are allowed.`;
  }
  if (typeof spec.content === 'string') {
    const bad = findUnsafeMarkdownUrl(spec.content);
    if (bad !== null) {
      return `Unsafe URL in markdown content rejected: "${bad}". Only http:, https:, relative, or hash URLs are allowed.`;
    }
  }
  return null;
}

function handlePanelDraftEdit(
  binding: DashboardSurfaceBinding,
  action: string,
  args: ToolJsonObject,
): ToolJsonObject | null {
  const runtime = binding.runtime;
  if (action === 'add_panel') {
    const spec = isRecordObject(args.panelSpec) ? args.panelSpec : null;
    if (!spec) {
      return toolError(
        'invalid_arguments',
        'action="add_panel" requires panelSpec.',
      );
    }
    const urlError = validatePanelSpecUrls(spec);
    if (urlError) {
      return toolError('invalid_arguments', urlError);
    }
    const placement =
      typeof args.tabId === 'string' ? { tab: args.tabId } : undefined;
    const panelId = runtime.addPanel(spec as unknown as NewPanel, placement);
    if (!panelId) {
      return toolError(
        'refused',
        'Could not add panel (dashboard may be at maximum panel capacity).',
      );
    }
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
    const urlError = validatePanelSpecUrls(spec);
    if (urlError) {
      return toolError('invalid_arguments', urlError);
    }
    if (typeof spec.title === 'string')
      runtime.renamePanel(panelId, spec.title);
    if (typeof spec.tabId === 'string') {
      runtime.movePanelToTab(panelId, spec.tabId);
    }
    if (isRecordObject(spec.layout)) {
      runtime.place(panelId, spec.layout as unknown as PanelLayout);
    }
    if (spec.presentation !== undefined) {
      runtime.setPresentation(
        panelId,
        spec.presentation as unknown as PanelPresentation | null,
      );
    }
    if (spec.click !== undefined) {
      runtime.setPanelClick(
        panelId,
        spec.click as unknown as PanelClick | null,
      );
    }
    if (typeof spec.instanceId === 'string') {
      runtime.replacePanelView(panelId, spec.instanceId);
    }
    if (
      typeof spec.content === 'string' ||
      typeof spec.src === 'string' ||
      Array.isArray(spec.items)
    ) {
      runtime.editPanelContent(panelId, spec);
    }
    return toToolJsonObject({ ok: true, action, panelId });
  }

  if (action === 'remove_panel') {
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    if (!panelId) {
      return toolError(
        'invalid_arguments',
        'action="remove_panel" requires panelId.',
      );
    }
    runtime.removePanel(panelId);
    return toToolJsonObject({ ok: true, action, panelId });
  }

  if (action === 'duplicate_panel') {
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    if (!panelId) {
      return toolError(
        'invalid_arguments',
        'action="duplicate_panel" requires panelId.',
      );
    }
    const copyId = runtime.duplicatePanel(panelId);
    if (!copyId) {
      return toolError('refused', `Could not duplicate panel "${panelId}".`);
    }
    return toToolJsonObject({
      ok: true,
      action,
      panelId,
      duplicatedPanelId: copyId,
    });
  }

  return null;
}

function handleTabOrFilterDraftEdit(
  binding: DashboardSurfaceBinding,
  action: string,
  args: ToolJsonObject,
): ToolJsonObject {
  const runtime = binding.runtime;
  if (action === 'manage_tab') {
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
      return toToolJsonObject({ ok: true, action, op: 'add', tabId: id });
    }
    const tabId = typeof tabSpec.tabId === 'string' ? tabSpec.tabId : '';
    if (!tabId) {
      return toolError(
        'invalid_arguments',
        `tabSpec.op="${tabSpec.op}" requires tabId.`,
      );
    }
    if (tabSpec.op === 'rename' && typeof tabSpec.title === 'string') {
      runtime.renameTab(tabId, tabSpec.title);
    } else if (tabSpec.op === 'move' && typeof tabSpec.toIndex === 'number') {
      runtime.moveTab(tabId, Math.floor(tabSpec.toIndex));
    } else if (tabSpec.op === 'remove') {
      runtime.removeTab(tabId);
    }
    return toToolJsonObject({ ok: true, action, op: tabSpec.op, tabId });
  }

  if (action === 'manage_filter') {
    const spec = isRecordObject(args.filterSpec) ? args.filterSpec : null;
    if (!spec || typeof spec.op !== 'string') {
      return toolError(
        'invalid_arguments',
        'action="manage_filter" requires filterSpec { op, ... }.',
      );
    }
    if (spec.op === 'add') {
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
      return toToolJsonObject({
        ok: true,
        action,
        op: 'add',
        filterName: name,
      });
    }
    const name = typeof spec.name === 'string' ? spec.name : '';
    if (!name) {
      return toolError(
        'invalid_arguments',
        `filterSpec.op="${spec.op}" requires filterSpec.name.`,
      );
    }
    if (spec.op === 'rename' && typeof spec.label === 'string') {
      runtime.renameFilter(name, spec.label);
    } else if (spec.op === 'retype' && typeof spec.type === 'string') {
      runtime.retypeFilter(name, spec.type as DashboardFilterType);
    } else if (spec.op === 'update') {
      if (spec.defaultValue !== undefined) {
        runtime.setFilterDefault(name, spec.defaultValue as FilterValue | null);
      }
      if (typeof spec.required === 'boolean') {
        runtime.setFilterRequired(name, spec.required);
      }
      if (typeof spec.multiple === 'boolean') {
        runtime.setFilterMultiple(name, spec.multiple);
      }
    } else if (
      spec.op === 'bind' &&
      typeof spec.panelId === 'string' &&
      typeof spec.panelField === 'string'
    ) {
      const connected = runtime.bindPanel(name, spec.panelId, spec.panelField);
      return toToolJsonObject({
        ok: true,
        action,
        op: 'bind',
        filterName: name,
        connectedPanels: connected,
      });
    } else if (spec.op === 'unbind' && typeof spec.panelId === 'string') {
      runtime.unbindPanels(name, [spec.panelId], { byHand: true });
    } else if (spec.op === 'remove') {
      runtime.removeFilter(name);
    }
    return toToolJsonObject({
      ok: true,
      action,
      op: spec.op,
      filterName: name,
    });
  }

  return toolError('invalid_arguments', `Unsupported edit action "${action}".`);
}

/** Handles in-memory draft editing commands for `dashboard_control`. */
export function handleDraftEdit(
  binding: DashboardSurfaceBinding,
  action: string,
  args: ToolJsonObject,
): ToolJsonObject {
  const runtime = binding.runtime;
  if (action === 'enter_edit') {
    runtime.setBuilding(true);
    return toToolJsonObject({ ok: true, action, building: true });
  }
  if (action === 'exit_edit') {
    runtime.setBuilding(false);
    return toToolJsonObject({ ok: true, action, building: false });
  }
  if (action === 'revert') {
    runtime.revert();
    return toToolJsonObject({
      ok: true,
      action,
      dirty: runtime.getSnapshot().dirty,
    });
  }
  if (action === 'undo') {
    const step = runtime.undo();
    return toToolJsonObject({
      ok: true,
      action,
      undone: step !== null,
      history: runtime.getSnapshot().history,
    });
  }
  if (action === 'redo') {
    const step = runtime.redo();
    return toToolJsonObject({
      ok: true,
      action,
      redone: step !== null,
      history: runtime.getSnapshot().history,
    });
  }

  if (!runtime.getSnapshot().building) {
    runtime.setBuilding(true);
  }

  if (action === 'set_width') {
    if (args.width !== 'fixed' && args.width !== 'full') {
      return toolError(
        'invalid_arguments',
        'action="set_width" requires width="fixed" or "full".',
      );
    }
    runtime.setWidth(args.width);
    return toToolJsonObject({ ok: true, action, width: args.width });
  }

  return (
    handlePanelDraftEdit(binding, action, args) ??
    handleTabOrFilterDraftEdit(binding, action, args)
  );
}
