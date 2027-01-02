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
import type { ToolSchemaObject, WowTool } from '../core/contract.js';
import { CHART_TYPES, type TextWords } from '@ahoo-wang/wow-view-engine/spi';
import { FilterOperators, PeriodUnits } from './wire.js';
import type { DataViewConfig } from '@ahoo-wang/wow-view-engine';
import { VIEW_TOOL_TITLES } from './titles.js';
import type {
  AnalysisSurfaceBinding,
  RecordSurfaceBinding,
  ViewToolRegistry,
} from './types.js';
import { filterRefusal } from './filterShape.js';
import { readFilterArg } from './normalizeConfig.js';
import { handleAnalysisQuery } from './queryAnalysis.js';
import { handleRecordQuery } from './queryRecord.js';
import { unreadViewArguments } from './readArguments.js';
import {
  ABORTED_HINT,
  buildTextResolver,
  formatBoundedList,
  isRecordObject,
  resolveJsonText,
  toolError,
  toToolJsonObject,
} from './text.js';
import {
  hasDraftEdits,
  UNKNOWN_WRITE_HINT,
  UNSAVED_WORK_HINT,
} from './unsavedWork.js';
import {
  resolveSurfaceOrError,
  waitFailureError,
  waitForRuntimeQueryOutcome,
} from './wait.js';
import {
  surfaceListingGaps,
  viewListingFields,
  viewListingWarnings,
} from './viewListing.js';
import { withheldPaths } from './withheldConditions.js';
import { switchedTitle } from './withheldTitles.js';
import { shownMaskRefusal } from './withheldToken.js';

const VIEW_QUERY_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  properties: {
    targetId: { type: 'string' },
    presetId: {
      type: 'string',
      description:
        'Switch to a saved or system preset view ID; the rest goes in a second call without it.',
    },
    reset: {
      type: 'boolean',
      description:
        'Revert view draft to its saved baseline; refused while the draft has unsaved changes.',
    },
    refresh: {
      type: 'boolean',
      description: 'Force a fresh query execution.',
    },
    removeUnavailable: {
      type: 'boolean',
      description: 'Remove filter/config parts no longer admitted by source.',
    },
    search: {
      type: ['string', 'null'],
      description: 'Update or clear the root search box text (record views).',
    },
    clearFilter: {
      type: 'boolean',
      description: 'Clear user filters without altering locked scopeFilter.',
    },
    filter: {
      type: 'object',
      additionalProperties: false,
      description:
        'Filter patch using { mode?: "merge"|"replace", op?: "and"|"or"|"nor", conditions: [{ field, operator, value?, unit?, offset? }] }. Without mode, the filter replaces every condition in force; "merge" adds to them (and replaces any existing condition on the same field in the current group instead of duplicating it). "nor" matches what none of the conditions match. Also accepts FilterTree / Wow FilterExpression shapes; a filter that cannot be read or held as written is refused and nothing changes. The time zone of days, how a field compares text and where a search looks are the view\'s own: leave timeZone, stringComparison, fields and mode out of an expression to take them.',
      properties: {
        mode: { type: 'string', enum: ['merge', 'replace'] },
        op: {
          type: 'string',
          enum: [FilterOperators.AND, FilterOperators.OR, FilterOperators.NOR],
        },
        conditions: {
          type: 'array',
          maxItems: 20,
          items: {
            type: 'object',
            additionalProperties: false,
            required: ['field', 'operator'],
            properties: {
              field: { type: 'string' },
              operator: { type: 'string' },
              value: {
                description:
                  'Condition value. For date/datetime fields, accepts DateTimeFilterValue ({ type: "absolute", from, to? } | { type: "relative", amount, unit, direction? } | { type: "preset", preset }) as well as ISO-8601 strings, epoch ms, or [from, to] tuples.',
              },
              unit: {
                type: 'string',
                enum: Object.values(PeriodUnits),
                description:
                  'Calendar unit for operator "period": "day", "week", "month", or "year".',
              },
              offset: {
                type: 'integer',
                minimum: -2,
                maximum: 1,
                description:
                  'Calendar offset for operator "period" (default 0; -1, 0, or 1, and -2 for "day").',
              },
            },
          },
        },
      },
    },
    sort: {
      type: 'array',
      maxItems: 5,
      description:
        'Sort clauses: [{ field, direction: "asc"|"desc" }]. Use logical field names on record views and group/metric aliases on analysis views.',
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['field', 'direction'],
        properties: {
          field: { type: 'string' },
          direction: { type: 'string', enum: ['asc', 'desc'] },
        },
      },
    },
    record: {
      type: 'object',
      additionalProperties: false,
      description: 'For a record view; refused on an analysis.',
      properties: {
        page: {
          type: 'object',
          additionalProperties: false,
          description:
            'Pagination patch: 1-based page index, page size (1-200), or opaque cursor.',
          properties: {
            index: { type: 'integer', minimum: 1 },
            size: { type: 'integer', minimum: 1, maximum: 200 },
            cursor: { type: ['string', 'null'] },
          },
        },
        layout: { type: 'string', enum: ['table', 'card', 'kanban'] },
        columns: {
          type: 'object',
          additionalProperties: false,
          properties: {
            show: { type: 'array', items: { type: 'string' } },
            hide: { type: 'array', items: { type: 'string' } },
            order: { type: 'array', items: { type: 'string' } },
            pin: { type: 'array', items: { type: 'string' } },
            unpin: { type: 'array', items: { type: 'string' } },
          },
        },
        summaries: {
          type: 'array',
          items: {
            type: 'object',
            additionalProperties: false,
            required: ['field', 'function'],
            properties: {
              field: { type: 'string' },
              function: {
                type: ['string', 'null'],
                enum: ['sum', 'avg', 'min', 'max', 'count', null],
              },
            },
          },
        },
        kanban: {
          type: 'object',
          additionalProperties: false,
          properties: {
            laneField: { type: 'string' },
            loadMoreLaneId: { type: 'string' },
          },
        },
        selection: {
          type: 'object',
          additionalProperties: false,
          required: ['mode'],
          properties: {
            mode: {
              type: 'string',
              enum: ['replace', 'add', 'remove', 'clear'],
            },
            keys: {
              type: 'array',
              maxItems: 50,
              items: { type: ['string', 'number'] },
            },
          },
        },
        detail: {
          type: 'object',
          additionalProperties: false,
          required: ['action'],
          properties: {
            action: { type: 'string', enum: ['open', 'close'] },
            rowKey: { type: ['string', 'number'] },
          },
        },
      },
    },
    analysis: {
      type: 'object',
      additionalProperties: false,
      description: 'For an analysis; refused on a record view.',
      properties: {
        elements: { type: 'array', items: { type: 'object' } },
        groups: { type: 'array', items: { type: 'object' } },
        metrics: { type: 'array', items: { type: 'object' } },
        having: { type: ['object', 'null'] },
        top: {
          type: ['object', 'null'],
          additionalProperties: false,
          required: ['within', 'metric', 'count'],
          properties: {
            within: { type: 'string' },
            metric: { type: 'string' },
            count: { type: 'integer', minimum: 1 },
            direction: { type: 'string', enum: ['asc', 'desc'] },
          },
        },
        limit: { type: 'integer', minimum: 1, maximum: 500 },
        totals: { type: 'boolean' },
        layout: { type: 'string', enum: ['table', 'chart'] },
        chart: {
          type: 'object',
          additionalProperties: false,
          properties: {
            type: { type: 'string', enum: [...CHART_TYPES] },
            options: { type: 'object' },
          },
        },
      },
    },
  },
};

export interface QueryViewDeps extends ToolTitleOptions {
  readonly registry: ViewToolRegistry;
  readonly textWords?: TextWords;
}

/** Creates the polymorphic `view_query` tool for driving record and analysis views without modifying `scopeFilter`. */
export function createViewQueryTool(deps: QueryViewDeps): WowTool {
  return {
    name: 'view_query',
    title: toolTitleOf(VIEW_TOOL_TITLES, 'view_query', deps),
    description:
      'Filter, search, sort, page, switch presets/layouts/columns/summaries/selection/detail on record views, or configure elements/groups/metrics/having/top/charts on analysis views. Validates via validateDataConfig before applying and never alters host scopeFilter.',
    domain: 'view',
    safety: 'read',
    risk: 'safe',
    parameters: VIEW_QUERY_SCHEMA,
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'View query was aborted.', {
          hint: ABORTED_HINT,
        });
      }
      const targetId =
        typeof args.targetId === 'string' ? args.targetId : undefined;
      const resolved = resolveSurfaceOrError(deps.registry, targetId, [
        'record',
        'analysis',
      ]);
      if (!resolved.ok) return resolved.error;
      if (
        args.filter !== undefined &&
        args.filter !== null &&
        !isRecordObject(args.filter)
      )
        return filterRefusal(
          'The "filter" is no object, and could not be read. Nothing was changed.',
        );
      const { entry } = resolved;
      const binding = entry.binding as
        RecordSurfaceBinding | AnalysisSurfaceBinding;
      const unread = unreadViewArguments(binding, args);
      if (unread) return unread;
      const hostWords = deps.registry.getHostContext().textWords;
      const resolver = buildTextResolver(
        binding.textWords ?? deps.textWords,
        hostWords,
        binding.engine,
      );

      if (typeof args.presetId === 'string') {
        if (!binding.switchView) {
          return toolError(
            'unsupported',
            `Surface "${binding.targetId}" does not support switching views.`,
            {
              hint: 'Query the active view directly via view_query without presetId, or use view_explore(action: "navigate" | "open_ad_hoc").',
            },
          );
        }
        const switched = await binding.switchView(args.presetId);
        if (!switched.ok) {
          const code =
            switched.blockedBy === 'dirty'
              ? 'blocked_dirty'
              : switched.blockedBy === 'not_found'
                ? 'not_found'
                : 'refused';
          const availableViewIds =
            switched.blockedBy === 'not_found' && binding.listViews
              ? binding.listViews().map(view => view.id)
              : [];
          // A view the list lacks may exist all the same.
          const gaps =
            switched.blockedBy === 'not_found'
              ? surfaceListingGaps(binding)
              : undefined;
          const switchHint =
            switched.blockedBy === 'dirty'
              ? UNSAVED_WORK_HINT
              : switched.blockedBy === 'not_found'
                ? availableViewIds.length > 0
                  ? `Choose presetId from availableViewIds (${formatBoundedList(availableViewIds)}) or call view_inspect(include: ["views"]).`
                  : 'Call view_inspect(include: ["views"]) to list valid preset/saved view IDs before retrying.'
                : switched.blockedBy === 'unknown_write'
                  ? UNKNOWN_WRITE_HINT
                  : 'This surface refused switching to that presetId; call view_inspect(include: ["views"]) to inspect available views.';
          return toolError(code, switched.message, {
            blockedBy: switched.blockedBy,
            ...(availableViewIds.length > 0 ? { availableViewIds } : {}),
            ...(gaps ? viewListingFields(gaps) : {}),
            hint: [switchHint, ...(gaps ? viewListingWarnings(gaps) : [])].join(
              ' ',
            ),
          });
        }
        return resolveJsonText(
          toToolJsonObject({
            ok: true,
            targetId: binding.targetId,
            switchedTo: switched.instanceId,
            title: switchedTitle(switched.title, switched.instanceId, binding),
          }),
          resolver,
        );
      }

      // Judge only what depends on the definition alone (members, shape,
      // blank values, withheld masks), synchronously with no await, before
      // reset / removeUnavailable / refresh can mutate or query the view (#10527).
      if (isRecordObject(args.filter)) {
        const def = binding.runtime.definition;
        const mask = shownMaskRefusal(withheldPaths(def), args.filter);
        if (mask) return resolveJsonText(mask, resolver);
        const parsed = readFilterArg(
          args.filter,
          def.fields,
          binding.runtime.kinds,
        );
        if (!parsed.ok)
          return resolveJsonText(filterRefusal(parsed.refused), resolver);
      }

      if (args.reset === true) {
        if (hasDraftEdits(entry)) {
          return toolError(
            'blocked_dirty',
            'Resetting the view would discard its unsaved changes.',
            { targetId: binding.targetId, hint: UNSAVED_WORK_HINT },
          );
        }
        const outcome = await waitForRuntimeQueryOutcome<DataViewConfig>(
          binding.runtime,
          () => binding.runtime.revert(),
          { signal: ctx.signal },
        );
        const failure = waitFailureError(outcome, 'View reset');
        if (failure) return failure;
      }

      if (args.removeUnavailable === true) {
        binding.runtime.removeUnavailable();
        const outcome = await waitForRuntimeQueryOutcome<DataViewConfig>(
          binding.runtime,
          () => binding.runtime.apply(),
          { signal: ctx.signal },
        );
        const failure = waitFailureError(outcome, 'View cleanup');
        if (failure) return failure;
      }

      if (args.refresh === true) {
        const outcome = await waitForRuntimeQueryOutcome<DataViewConfig>(
          binding.runtime,
          () => binding.runtime.refresh(),
          { signal: ctx.signal },
        );
        const failure = waitFailureError(outcome, 'View refresh');
        if (failure) return failure;
      }

      const result =
        binding.kind === 'record'
          ? await handleRecordQuery(binding, args, ctx.signal)
          : await handleAnalysisQuery(binding, args, ctx.signal);
      if (result.ok === true) {
        const warnings: string[] = Array.isArray(result.warnings)
          ? result.warnings.filter((w): w is string => typeof w === 'string')
          : [];
        // A view held by a scope it cannot take asks nothing, and says why.
        const isHeld =
          binding.runtime.getSnapshot().query.error?.code ===
          'runtime.scope.refused';
        if (result.queryStatus === 'error' && !isHeld) {
          const errCode =
            typeof result.queryError === 'string'
              ? result.queryError
              : 'unknown';
          warnings.push(
            `Query execution ended with status "error" (code: ${errCode}). Inspect the error or simplify filters/configuration before retrying.`,
          );
        }
        const refusedScope = binding.runtime.refusedScopeFilter;
        if (refusedScope.length > 0) {
          const codes = refusedScope.map(item => item.code).join(', ');
          warnings.push(
            isHeld
              ? `Host scopeFilter was refused (${codes}); the view queries nothing until the page that set it changes it. Do not retry; tell the user.`
              : `Host scopeFilter was refused (${codes}); results are not narrowed by the refused host scope.`,
          );
        }
        if (warnings.length > 0) {
          return resolveJsonText(
            toToolJsonObject({ ...result, warnings }),
            resolver,
          );
        }
      }
      return resolveJsonText(result, resolver);
    },
  };
}
