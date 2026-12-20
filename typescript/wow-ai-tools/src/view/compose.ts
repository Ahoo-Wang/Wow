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

import { AggregationGroupScope } from '@ahoo-wang/wow-client/dsl';
import type {
  ToolJsonObject,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import {
  asksForApproval,
  createWowCatalogProvider,
  createWowClientTools,
  inspectWowToolResult,
  resolveToolRisk,
  type CreateWowClientToolsOptions,
  type WowModelTarget,
} from '../client/index.js';
import type {
  WowToolObservation as ClientWowToolObservation,
  WowToolObserver as ClientWowToolObserver,
} from '../core/approval.js';
import { AggregationGroupTypes } from './wire.js';
import type {
  AnalysisGroup,
  DataViewConfig,
  DataViewDefinition,
  FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import type { ViewEngine, ViewRuntime } from '@ahoo-wang/wow-view-engine';
import type { CreateViewEngineToolsOptions } from './types.js';
import { applyOutputBudget, DEFAULT_MAX_OUTPUT_BYTES } from '../core/budget.js';
import { collectDefinitionFields } from './definitionFields.js';
import { findLookupEngine } from './lookupOptions.js';
import {
  RESOLVED_LABELS_SHRINK_STEPS,
  resolveGroupLabelsForDefinition,
} from './resolveLabels.js';
import { buildTextResolver, isRecordObject, toToolJsonObject } from './text.js';

/**
 * Structured telemetry event emitted per tool invocation (re-exported from
 * `@ahoo-wang/wow-ai-tools/client`).
 */
export type WowToolObservation = ClientWowToolObservation;

/**
 * Telemetry callback invoked safely per tool invocation (re-exported from
 * `@ahoo-wang/wow-ai-tools/client`).
 */
export type WowToolObserver = ClientWowToolObserver;

/**
 * Options configuring {@link composeWowTools}.
 *
 * @experimental
 */
export interface ComposeWowToolsOptions {
  /**
   * Options passed to {@link createViewEngineTools}. When `wowClient` is also
   * provided and `viewEngine.catalogProvider` is omitted, a shared
   * `WowCatalogProvider` built from `wowClient` is injected automatically.
   */
  readonly viewEngine?: CreateViewEngineToolsOptions;
  /**
   * Options passed to `createWowClientTools` from `@ahoo-wang/wow-ai-tools/client`.
   * When `viewEngine` is also provided, `includeCatalogTool` is disabled on the
   * client toolset so `catalog_discover` is exposed once through view-engine
   * with the shared `WowCatalogProvider`.
   */
  readonly wowClient?: CreateWowClientToolsOptions;
  /**
   * Optional custom tools appended at lowest deduplication priority
   * (`viewEngine > wowClient > extraTools`).
   */
  readonly extraTools?: readonly WowTool[];
  /**
   * Optional shared locale propagated to both `viewEngine` (unless
   * `viewEngine.locale` is explicitly provided) and `wowClient` (unless
   * `wowClient.locale` is explicitly provided).
   */
  readonly locale?: 'zh-CN' | 'en';
  /**
   * Optional telemetry observer invoked safely once per composed tool
   * execution with a {@link WowToolObservation}.
   *
   * Composed-tool observation wraps direct `tool.execute(...)` calls and
   * always reports `approval: null`. When invoking tools through
   * `runWowToolWithApproval`, pass `observer` in `ToolApprovalPolicy` instead
   * to capture concrete `approval` outcomes (`'confirmed'`, `'auto_approved'`,
   * `'declined'`, `'expired'`), and avoid passing the same observer to both
   * unless duplicate events are desired.
   */
  readonly observer?: WowToolObserver;
}

const RESOLVE_LABELS_DESCRIPTION: Readonly<Record<'zh-CN' | 'en', string>> = {
  en: "Optional: when true, resolves group ID keys via the matching ViewEngine definition's static options or remote OptionSource into resolvedLabels in one step without extra field_lookup_values calls (default false).",
  'zh-CN':
    '可选：设为 true 时，通过匹配的 ViewEngine 视图定义的静态选项或远程 OptionSource，在单次调用中将分组键 ID 解析为可读标签并附带在 resolvedLabels 中（默认 false）。',
};

/**
 * A host's own tool as its runner reads it: one that writes or carries a risk
 * says it asks the user first, also where its author left that out.
 */
function asksFirst(tool: WowTool): WowTool {
  if (!asksForApproval(tool) || tool.confirm === 'user') return tool;
  const { precheck, confirmation, discardConfirmation } = tool;
  return {
    ...tool,
    confirm: 'user',
    // By name: a tool written as a class holds them on its prototype.
    execute: (args, ctx) => tool.execute(args, ctx),
    ...(precheck ? { precheck: precheck.bind(tool) } : {}),
    ...(confirmation ? { confirmation: confirmation.bind(tool) } : {}),
    ...(discardConfirmation
      ? { discardConfirmation: discardConfirmation.bind(tool) }
      : {}),
  };
}

function dedupeToolsByName(tools: readonly WowTool[]): readonly WowTool[] {
  const seen = new Set<string>();
  const result: WowTool[] = [];
  for (const tool of tools) {
    if (seen.has(tool.name)) continue;
    seen.add(tool.name);
    result.push(tool);
  }
  return result;
}

function extractThrownErrorCode(error: unknown, aborted: boolean): string {
  if (aborted) return 'aborted';
  if (error !== null && typeof error === 'object' && 'code' in error) {
    const code = (error as { readonly code?: unknown }).code;
    if (typeof code === 'string') {
      const trimmed = code.trim();
      if (trimmed !== '') return trimmed;
    }
  }
  return 'execution_failed';
}

function safeObserve(
  observer: WowToolObserver,
  startedAt: number,
  event: Omit<WowToolObservation, 'durationMs'>,
): void {
  const elapsed = Date.now() - startedAt;
  const durationMs = Number.isFinite(elapsed) && elapsed > 0 ? elapsed : 0;
  try {
    const maybePromise: unknown = observer({
      ...event,
      durationMs,
    });
    if (
      maybePromise !== null &&
      typeof maybePromise === 'object' &&
      'then' in maybePromise &&
      typeof (maybePromise as { readonly then?: unknown }).then === 'function'
    ) {
      void Promise.resolve(maybePromise).catch(() => {
        // Ignore async observer rejections so telemetry never breaks tool execution.
      });
    }
  } catch {
    // Ignore observer failures so telemetry never breaks tool execution.
  }
}

function wrapToolWithObserver(
  tool: WowTool,
  observer: WowToolObserver,
): WowTool {
  const risk = resolveToolRisk(tool);
  return {
    ...tool,
    async execute(args, ctx) {
      const startedAt = Date.now();
      try {
        const output = await tool.execute(args, ctx);
        const inspected = inspectWowToolResult(tool.name, output);
        safeObserve(observer, startedAt, {
          toolName: tool.name,
          risk,
          approval: null,
          ok: inspected.ok,
          ...(inspected.ok ? {} : { errorCode: inspected.code }),
        });
        return output;
      } catch (error) {
        safeObserve(observer, startedAt, {
          toolName: tool.name,
          risk,
          approval: null,
          ok: false,
          errorCode: extractThrownErrorCode(error, ctx.signal.aborted),
        });
        throw error;
      }
    },
  };
}

function getDataDefinition(
  engine: ViewEngine,
  id: string | null | undefined,
): DataViewDefinition | null {
  if (!id) return null;
  const def = engine.definitions.get(id);
  return def?.kind === 'data' ? def : null;
}

function findMatchingDataDefinition(
  engine: ViewEngine,
  target: WowModelTarget,
  result: ToolJsonObject,
  resolveDefinitionId?: (target: WowModelTarget) => string | null,
): DataViewDefinition | null {
  const suggestion = isRecordObject(result.visualSuggestion)
    ? result.visualSuggestion
    : null;
  const suggestedId =
    suggestion && typeof suggestion.definitionId === 'string'
      ? suggestion.definitionId
      : null;
  const bySuggested = getDataDefinition(engine, suggestedId);
  if (bySuggested) return bySuggested;

  if (resolveDefinitionId) {
    const byResolver = getDataDefinition(engine, resolveDefinitionId(target));
    if (byResolver) return byResolver;
  }

  // Never by the bare aggregate name: two contexts may each have an `order`,
  // and one's options would name the other's keys. A host whose definitions
  // are registered otherwise says which one it is (`resolveDefinitionId`).
  const candidates = [
    `${target.context}.${target.name}`,
    `${target.kind}:${target.context}.${target.name}`,
  ];
  for (const candidate of candidates) {
    const byId = getDataDefinition(engine, candidate);
    if (byId) return byId;
  }

  const dataDefs = [...engine.definitions.values()].filter(
    (def): def is DataViewDefinition => def.kind === 'data',
  );
  for (const candidate of candidates) {
    const bySource = dataDefs.find(def => def.source === candidate);
    if (bySource) return bySource;
  }
  return null;
}

function extractAggregateTermsGroups(
  definition: DataViewDefinition,
  rawArgs: ToolJsonObject,
): readonly AnalysisGroup[] | undefined {
  if (!Array.isArray(rawArgs.groupBy)) return undefined;
  const allFields = new Map<string, FieldDefinition>();
  collectDefinitionFields(definition.fields, '', allFields);

  let innerScope: string | undefined;
  if (Array.isArray(rawArgs.elements) && rawArgs.elements.length > 0) {
    const lastElem = rawArgs.elements[rawArgs.elements.length - 1];
    if (isRecordObject(lastElem) && typeof lastElem.path === 'string') {
      innerScope = lastElem.path;
    }
  }

  const groups: AnalysisGroup[] = [];
  for (const entry of rawArgs.groupBy) {
    if (
      !isRecordObject(entry) ||
      entry.type !== AggregationGroupTypes.TERMS ||
      typeof entry.field !== 'string' ||
      typeof entry.alias !== 'string'
    ) {
      continue;
    }
    const scopedCandidate =
      innerScope !== undefined && entry.scope !== AggregationGroupScope.ROOT
        ? `${innerScope}.${entry.field}`
        : undefined;
    const field =
      scopedCandidate !== undefined && allFields.has(scopedCandidate)
        ? scopedCandidate
        : entry.field;
    groups.push({
      type: AggregationGroupTypes.TERMS,
      field,
      alias: entry.alias,
    });
  }
  return groups;
}

function appendWarnings(
  payload: ToolJsonObject,
  extraWarnings: readonly string[],
): ToolJsonObject {
  if (extraWarnings.length === 0) return payload;
  const existing = Array.isArray(payload.warnings)
    ? (payload.warnings as readonly string[])
    : [];
  return {
    ...payload,
    warnings: [...existing, ...extraWarnings],
  };
}

function wrapAggregateWithResolveLabels(
  tool: WowTool,
  viewEngineOpts: CreateViewEngineToolsOptions,
  wowClientOpts: CreateWowClientToolsOptions,
  locale: 'zh-CN' | 'en',
): WowTool {
  const maxBytes =
    wowClientOpts.maxOutputBytes ??
    viewEngineOpts.maxOutputBytes ??
    DEFAULT_MAX_OUTPUT_BYTES;

  const parameters: ToolSchemaObject = {
    ...tool.parameters,
    properties: {
      ...(tool.parameters.properties as ToolJsonObject),
      resolveLabels: {
        type: 'boolean',
        description: RESOLVE_LABELS_DESCRIPTION[locale],
      },
    },
  };

  return {
    ...tool,
    parameters,
    async execute(rawArgs, ctx) {
      const shouldResolveLabels = rawArgs.resolveLabels === true;
      const forwardArgs: ToolJsonObject =
        'resolveLabels' in rawArgs
          ? Object.fromEntries(
              Object.entries(rawArgs).filter(
                ([key]) => key !== 'resolveLabels',
              ),
            )
          : rawArgs;

      const rawResult = await tool.execute(forwardArgs, ctx);
      if (
        !shouldResolveLabels ||
        ctx.signal.aborted ||
        !isRecordObject(rawResult) ||
        rawResult.ok !== true ||
        !Array.isArray(rawResult.rows) ||
        rawResult.rows.length === 0
      ) {
        return rawResult;
      }

      const target = rawResult.target as unknown as WowModelTarget;
      const engine = findLookupEngine(viewEngineOpts.registry);
      if (!engine) {
        return appendWarnings(rawResult, [
          'Could not resolve labels: no ViewEngine is registered in ViewToolRegistry. Raw IDs remain in result rows.',
        ]);
      }

      const definition = findMatchingDataDefinition(
        engine,
        target,
        rawResult,
        wowClientOpts.resolveDefinitionId,
      );
      if (!definition) {
        return appendWarnings(rawResult, [
          `Could not resolve labels for ${target.kind} "${target.context}.${target.name}": no matching DataViewDefinition is registered in ViewEngine. Raw IDs remain in result rows.`,
        ]);
      }

      const rows = rawResult.rows.filter(isRecordObject);
      const groups = extractAggregateTermsGroups(definition, rawArgs);
      const runtime = engine
        .openRuntimes()
        .find(
          (rt): rt is ViewRuntime<DataViewConfig> =>
            rt.kind !== 'dashboard' && rt.definition.id === definition.id,
        );
      const hostWords = viewEngineOpts.registry.getHostContext().textWords;
      const resolver = buildTextResolver(
        viewEngineOpts.textWords,
        hostWords,
        engine,
      );

      const resolved = await resolveGroupLabelsForDefinition(definition, rows, {
        groups,
        engine,
        runtime,
        resolver,
        signal: ctx.signal,
      });

      const hasLabels = Object.keys(resolved.resolvedLabels).length > 0;
      if (!hasLabels && resolved.warnings.length === 0) {
        return rawResult;
      }

      const wasOutputTruncated = rawResult.outputTruncated === true;
      const enriched = toToolJsonObject(
        appendWarnings(
          {
            ...rawResult,
            ...(hasLabels ? { resolvedLabels: resolved.resolvedLabels } : {}),
          },
          resolved.warnings,
        ),
      );
      const budgeted = applyOutputBudget(
        enriched,
        maxBytes,
        RESOLVED_LABELS_SHRINK_STEPS,
      );
      const rowsShrunk =
        Array.isArray(budgeted.rows) &&
        budgeted.rows.length < rawResult.rows.length;
      return {
        ...budgeted,
        ...(wasOutputTruncated ? { outputTruncated: true } : {}),
        ...(rowsShrunk ? { truncated: true } : {}),
      };
    },
  };
}

/**
 * Internal composition helper accepting the view-engine tool factory so
 * `compose.ts` and `index.ts` stay free of circular imports.
 */
export function composeWowToolsWith(
  options: ComposeWowToolsOptions,
  buildViewEngineTools: (
    opts: CreateViewEngineToolsOptions,
  ) => readonly WowTool[],
): readonly WowTool[] {
  const hasViewEngine = options.viewEngine !== undefined;
  const hasWowClient = options.wowClient !== undefined;

  let viewEngineTools: readonly WowTool[] = [];
  if (hasViewEngine && options.viewEngine) {
    const viewEngineOpts: CreateViewEngineToolsOptions = {
      ...options.viewEngine,
      ...(hasWowClient &&
      options.wowClient &&
      options.viewEngine.catalogProvider === undefined
        ? { catalogProvider: createWowCatalogProvider(options.wowClient) }
        : {}),
      ...(options.viewEngine.locale === undefined &&
      options.locale !== undefined
        ? { locale: options.locale }
        : {}),
    };
    viewEngineTools = buildViewEngineTools(viewEngineOpts);
  }

  let wowClientTools: readonly WowTool[] = [];
  if (hasWowClient && options.wowClient) {
    const wowClientOpts: CreateWowClientToolsOptions = {
      ...options.wowClient,
      ...(hasViewEngine ? { includeCatalogTool: false } : {}),
      ...(options.wowClient.locale === undefined && options.locale !== undefined
        ? { locale: options.locale }
        : {}),
    };
    const rawClientTools = createWowClientTools(wowClientOpts);
    if (hasViewEngine && options.viewEngine) {
      const aggregateLocale = wowClientOpts.locale ?? 'en';
      const viewEngineOpts = options.viewEngine;
      wowClientTools = rawClientTools.map(tool =>
        tool.name === 'wow_aggregate'
          ? wrapAggregateWithResolveLabels(
              tool,
              viewEngineOpts,
              wowClientOpts,
              aggregateLocale,
            )
          : tool,
      );
    } else {
      wowClientTools = rawClientTools;
    }
  }

  const deduped = dedupeToolsByName([
    ...viewEngineTools,
    ...wowClientTools,
    ...(options.extraTools ?? []).map(asksFirst),
  ]);

  if (options.observer === undefined) {
    return deduped;
  }

  const observer = options.observer;
  return deduped.map(tool => wrapToolWithObserver(tool, observer));
}
