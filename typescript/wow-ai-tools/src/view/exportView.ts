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

import {
  visibleText,
  type ToolCallContext,
  type ToolConfirmationLine,
  type ToolConfirmationPrompt,
  type ToolJsonObject,
  type ToolSchemaObject,
  type WowTool,
} from '../core/contract.js';
import { buildCsvExport, isBuiltExport } from './exploreExport.js';
import { isClosedKanbanEntry } from './inspectRecord.js';
import {
  deliverExport,
  exportPayloadOf,
  type BuiltExport,
} from './exportFile.js';
import {
  ConfirmationSnapshotStore,
  optionalSnapshotKeyOf as snapshotKeyOf,
  stableFingerprint,
} from '../core/snapshots.js';
import type { TextWords } from '@ahoo-wang/wow-view-engine/spi';
import { buildTextResolver, toolError } from './text.js';
import type { ToolLocale } from './titles.js';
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

export interface ExportViewDeps {
  readonly registry: ViewToolRegistry;
  readonly onExportCsv: ExportCsvHandler;
  readonly locale: ToolLocale;
  readonly textWords?: TextWords;
}

interface ShownExport {
  readonly payload: ExportCsvPayload;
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
  );
}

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
          : `${rows}${capped}`,
    },
    {
      label: zh
        ? `列（${built.columns.length}）`
        : `Columns (${built.columns.length})`,
      value: visibleText(built.columns.map(col => col.label).join(', ')),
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

/** The key the shown export is kept under: the call, else the turn and arguments. */
function keyOf(args: ToolJsonObject, ctx: ToolCallContext): string {
  return (
    snapshotKeyOf(ctx) ??
    `${ctx.turnId ?? ''}#export#${stableFingerprint(args)}`
  );
}

/**
 * Creates `view_export`, which hands a view's rows to the host's
 * `onExportCsv` as a CSV file only after the user approved a prompt that
 * shows the view, its filters, the row count and limit, the columns and
 * the file name; it hands over exactly the file built for that prompt.
 */
export function createViewExportTool(deps: ExportViewDeps): WowTool {
  const shown = new ConfirmationSnapshotStore<ShownExport>();
  return {
    name: 'view_export',
    title: 'Export View Data',
    description:
      'Export the rows of a record or analysis view (or a dashboard data panel) as a CSV file handed to the application, after the user approves a prompt showing the view, filters, row count, columns and file name. Cells are formula-neutralized and sensitive fields redacted. Use view_explore(action: "export_csv") for a preview without a file.',
    domain: 'view',
    safety: 'write',
    risk: 'destructive',
    confirm: 'user',
    parameters: VIEW_EXPORT_SCHEMA,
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
      return { allowed: true };
    },
    confirmation: async (args, ctx) => {
      const built = await buildFor(deps, args, ctx.signal);
      if (!isBuiltExport(built)) {
        return unavailablePrompt(
          typeof built.message === 'string'
            ? built.message
            : 'Nothing to export.',
          deps.locale,
        );
      }
      shown.set(keyOf(args, ctx), { payload: exportPayloadOf(built) });
      return promptOf(built, deps.locale);
    },
    discardConfirmation: (args, ctx) => {
      shown.delete(keyOf(args, ctx));
    },
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'The export was aborted.');
      }
      const frozen = shown.take(keyOf(args, ctx));
      if (!frozen) {
        return toolError(
          'stale_confirmation',
          'This export was not shown to the user, or its approval has expired.',
          {
            hint: 'Call view_export again so the user sees and approves what is exported.',
          },
        );
      }
      return deliverExport(frozen.payload, deps.onExportCsv);
    },
  };
}
