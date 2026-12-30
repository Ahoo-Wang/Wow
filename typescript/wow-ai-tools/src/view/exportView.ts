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

import { toolTitleOf, type ToolTitleOptions } from '../core/approval.js';
import {
  visibleText,
  type ToolConfirmationLine,
  type ToolConfirmationPrompt,
  type ToolJsonObject,
  type ToolSchemaObject,
  type WowTool,
} from '../core/contract.js';
import {
  defineConfirmedTool,
  type ConfirmedPlanOutcome,
} from '../core/confirmedTool.js';
import {
  buildCsvExport,
  isBuiltExport,
  staleExportError,
} from './exploreExport.js';
import { isClosedKanbanEntry } from './inspectRecord.js';
import {
  deliverExport,
  exportPayloadOf,
  type BuiltExport,
} from './exportFile.js';
import type { ReadFreshness } from '@ahoo-wang/wow-view-engine';
import type { TextWords } from '@ahoo-wang/wow-view-engine/spi';
import { surfaceCallerOf } from './caller.js';
import { buildTextResolver } from './text.js';
import { type ToolLocale, VIEW_TOOL_TITLES } from './titles.js';
import type {
  ExportCsvHandler,
  ExportCsvPayload,
  ViewToolRegistry,
} from './types.js';
import { resolveSurfaceOrError } from './wait.js';

const VIEW_EXPORT_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  properties: {
    targetId: {
      type: 'string',
      description: 'Optional surface to export; defaults to the active one.',
    },
    panelId: {
      type: 'string',
      description: 'A data panel of a dashboard surface.',
    },
    scope: {
      type: 'string',
      enum: ['all', 'selected'],
      description:
        '"all" (default): every row the view matches, up to its export limit; "selected": the selected rows.',
    },
    filename: {
      type: 'string',
      maxLength: 120,
      description:
        'Suggested file name; path and hidden characters are removed and ".csv" is added.',
    },
  },
};

export interface ExportViewDeps extends ToolTitleOptions {
  readonly registry: ViewToolRegistry;
  readonly onExportCsv: ExportCsvHandler;
  readonly textWords?: TextWords;
}

/** The file the user was shown, and what the answer about it warns of. */
interface ShownExport {
  readonly payload: ExportCsvPayload;
  readonly warnings: readonly string[];
}

/** The export a call is about to hand over, as built from its arguments. */
async function buildFor(
  deps: ExportViewDeps,
  args: ToolJsonObject,
  signal: AbortSignal,
): Promise<BuiltExport | ToolJsonObject> {
  const targetId =
    typeof args.targetId === 'string' ? args.targetId : undefined;
  const resolved = resolveSurfaceOrError(deps.registry, targetId);
  if (!resolved.ok) return resolved.error;
  const { entry } = resolved;
  const resolver = buildTextResolver(
    entry.binding.textWords ?? deps.textWords,
    deps.registry.getHostContext().textWords,
    entry.binding.engine,
  );
  const panelId = typeof args.panelId === 'string' ? args.panelId : undefined;
  return buildCsvExport(
    entry,
    panelId,
    {
      ...(args.scope !== undefined ? { scope: args.scope } : {}),
      ...(args.filename !== undefined ? { filename: args.filename } : {}),
    },
    resolver,
    signal,
    deps.locale ?? 'en',
    'user',
  );
}

/** What the prompt says of rows the source did not confirm to be current. */
const FRESHNESS_SAID: Readonly<
  Record<
    ToolLocale,
    Readonly<Record<Exclude<ReadFreshness, 'current'>, string>>
  >
> = {
  en: {
    behind: 'behind recent changes; the latest updates may be missing',
    rebuilding:
      'being rebuilt; rows may be incomplete or out of date until it finishes',
    unknown: 'could not be confirmed; the latest updates may be missing',
  },
  'zh-CN': {
    behind: '落后于最新变更，可能缺少最近的更新',
    rebuilding: '正在重建，完成前可能不完整或不是最新的',
    unknown: '无法确认是否最新，可能缺少最近的更新',
  },
};

function linesOf(
  built: BuiltExport,
  locale: ToolLocale,
): ToolConfirmationLine[] {
  const zh = locale === 'zh-CN';
  const none = zh ? '无' : 'none';
  const rows = built.rows.length;
  const capped =
    built.truncated && built.maxExportRows !== undefined
      ? zh
        ? `（上限 ${built.maxExportRows} 行，还有更多记录符合条件）`
        : ` (capped at ${built.maxExportRows}; more rows match)`
      : built.truncated
        ? zh
          ? '（结果已截断）'
          : ' (the result is truncated)'
        : built.atLimit !== undefined
          ? zh
            ? `（已达到 ${built.atLimit} 个分组的上限，可能还有更多）`
            : ` (reached the limit of ${built.atLimit} groups; there may be more)`
          : '';
  const changed = built.changed
    ? zh
      ? '（导出过程中记录发生变化，可能缺少部分记录）'
      : ' (records changed while reading; some may be missing)'
    : '';
  const lines: ToolConfirmationLine[] = [
    { label: zh ? '视图' : 'View', value: visibleText(built.title) },
    {
      label: zh ? '筛选' : 'Filters',
      value:
        built.filters.length > 0 ? visibleText(built.filters.join('; ')) : none,
    },
  ];
  if (built.scopeFilters.length > 0) {
    lines.push({
      label: zh ? '应用设定的范围' : 'Scope set by the application',
      value: visibleText(built.scopeFilters.join('; ')),
    });
  }
  lines.push(
    {
      label: zh ? '行数' : 'Rows',
      value:
        built.scope === 'selected'
          ? zh
            ? `${rows}（已选中）`
            : `${rows} (selected)`
          : `${rows}${capped}${changed}`,
    },
    ...(built.hidesGroups
      ? [
          {
            label: zh ? '未包含' : 'Not in the file',
            value: zh
              ? '数据源隐去的、记录过少的分组'
              : 'groups with too few records, which the source leaves out',
          },
        ]
      : []),
    ...(built.freshness !== undefined && built.freshness !== 'current'
      ? [
          {
            label: zh ? '数据新鲜度' : 'Data freshness',
            value: FRESHNESS_SAID[locale][built.freshness],
          },
        ]
      : []),
    {
      label: zh
        ? `列（${built.header.length}）`
        : `Columns (${built.header.length})`,
      value: visibleText(built.header.join(', ')),
    },
    { label: zh ? '文件' : 'File', value: visibleText(built.filename) },
  );
  return lines;
}

function promptOf(
  built: BuiltExport,
  locale: ToolLocale,
): ToolConfirmationPrompt {
  const zh = locale === 'zh-CN';
  return {
    title: zh ? '导出数据' : 'Export data',
    lines: linesOf(built, locale),
    note: zh
      ? '这些行会作为 CSV 文件交给应用保存或发送，数据将离开此视图。'
      : 'These rows are handed to the application as a CSV file to save or send: the data leaves this view.',
    tone: 'default',
    risk: 'destructive',
    allowLabel: zh ? '导出' : 'Export',
  };
}

function unavailablePrompt(
  reason: string,
  locale: ToolLocale,
): ToolConfirmationPrompt {
  return {
    title: locale === 'zh-CN' ? '导出数据' : 'Export data',
    lines: [{ value: visibleText(reason) }],
    tone: 'danger',
    risk: 'destructive',
  };
}

/**
 * Creates `view_export`, which hands a view's rows to the host's
 * `onExportCsv` as a CSV file only after the user approved a prompt that
 * shows the view, its filters, the row count and limit, the columns and
 * the file name; it hands over exactly the file built for that prompt.
 */
export function createViewExportTool(deps: ExportViewDeps): WowTool {
  const locale: ToolLocale = deps.locale ?? 'en';
  return defineConfirmedTool<ToolJsonObject, BuiltExport, ShownExport>({
    name: 'view_export',
    title: toolTitleOf(VIEW_TOOL_TITLES, 'view_export', deps),
    description:
      'Export the rows of a record or analysis view (or a dashboard data panel) as a CSV file handed to the application, after the user approves a prompt showing the view, filters, row count, columns and file name. Cells are formula-neutralized and sensitive fields redacted. Use view_explore(action: "export_csv") for a preview without a file.',
    domain: 'view',
    risk: 'destructive',
    parameters: VIEW_EXPORT_SCHEMA,
    requireConfirmedAt: false,
    replanOnExecute: false,
    abortedMessage: 'The export was aborted.',
    staleMissingMessage:
      'This export was not shown to the user, or its approval has expired.',
    staleChangedMessage:
      'The signed-in caller changed after this export was shown to the user.',
    staleHint:
      'Call view_export again so the user sees and approves what is exported.',
    precheck: args => {
      const targetId =
        typeof args.targetId === 'string' ? args.targetId : undefined;
      const resolved = resolveSurfaceOrError(deps.registry, targetId);
      if (!resolved.ok) {
        return {
          allowed: false,
          reason:
            typeof resolved.error.message === 'string'
              ? resolved.error.message
              : 'No view to export.',
        };
      }
      if (
        isClosedKanbanEntry(
          resolved.entry,
          typeof args.panelId === 'string' ? args.panelId : undefined,
        )
      ) {
        return {
          allowed: false,
          reason:
            'This record view is a kanban over a sensitive lane field; its rows are not exported by the tools.',
        };
      }
      if (
        args.scope !== undefined &&
        args.scope !== 'all' &&
        args.scope !== 'selected'
      ) {
        return { allowed: false, reason: 'scope must be "all" or "selected".' };
      }
      const stale = staleExportError(
        resolved.entry,
        typeof args.panelId === 'string' ? args.panelId : undefined,
        args.scope === 'selected' ? 'selected' : 'all',
      );
      if (stale) {
        return { allowed: false, reason: String(stale.message) };
      }
      return { allowed: true };
    },
    plan: async (args, ctx): Promise<ConfirmedPlanOutcome<BuiltExport>> => {
      const built = await buildFor(deps, args, ctx.signal);
      if (!isBuiltExport(built)) {
        return {
          ok: false,
          code: 'failed',
          message:
            typeof built.message === 'string'
              ? built.message
              : 'Nothing to export.',
        };
      }
      return { ok: true, plan: built };
    },
    freeze: built => ({
      payload: exportPayloadOf(built),
      warnings: built.warnings,
    }),
    callerOf: args => surfaceCallerOf(deps.registry, args.targetId),
    prompt: built => promptOf(built, locale),
    unavailablePrompt: reason => unavailablePrompt(reason, locale),
    execute: (_args, _ctx, _plan, frozen) =>
      deliverExport(frozen.payload, frozen.warnings, deps.onExportCsv),
  });
}
