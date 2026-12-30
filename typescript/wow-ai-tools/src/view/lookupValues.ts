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
import type {
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import type { DataViewConfig } from '@ahoo-wang/wow-view-engine';
import type { TextWords } from '@ahoo-wang/wow-view-engine/spi';
import type { ViewEngine, ViewRuntime } from '@ahoo-wang/wow-view-engine';
import { VIEW_TOOL_TITLES } from './titles.js';
import type { SurfaceRegistrationEntry, ViewToolRegistry } from './types.js';
import { applyOutputBudget, DEFAULT_MAX_OUTPUT_BYTES } from '../core/budget.js';
import {
  lookupFromDashboardFilter,
  lookupFromForm,
} from './lookupDashboard.js';
import { lookupFromDataField, lookupFromDefinition } from './lookupOptions.js';
import {
  ABORTED_HINT,
  buildTextResolver,
  formatBoundedList,
  resolveJsonText,
  toolError,
} from './text.js';
import { resolveSurfaceOrError } from './wait.js';

const DEFAULT_LIMIT = 20;
const MAX_LIMIT = 50;
const LOOKUP_SOURCES = [
  'auto',
  'surface',
  'form',
  'dashboard_filter',
  'definition',
] as const;
const LOOKUP_MODES = [
  'auto',
  'remote_options',
  'value_candidates',
  'resolve_ids',
] as const;
const LOOKUP_SOURCE_SET = new Set<string>(LOOKUP_SOURCES);
const LOOKUP_MODE_SET = new Set<string>(LOOKUP_MODES);

const LOOKUP_VALUES_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['field'],
  properties: {
    source: {
      type: 'string',
      enum: ['auto', 'surface', 'form', 'dashboard_filter', 'definition'],
      description:
        'Where to resolve candidates from; defaults to auto (uses definition when definitionId is provided, form when formId is provided or an open form owns the field, otherwise the active surface).',
    },
    definitionId: {
      type: 'string',
      description:
        'Optional registered DataViewDefinition ID (from catalog_discover) to search options or resolve IDs against without navigating to a page that mounts that view.',
    },
    targetId: { type: 'string', description: 'Target view surface ID.' },
    panelId: {
      type: 'string',
      description:
        'Optional dashboard data panel ID when targeting a dashboard.',
    },
    formId: { type: 'string', description: 'Target open form ID.' },
    field: {
      type: 'string',
      description: 'Field name, dot path, or dashboard filter name.',
    },
    mode: {
      type: 'string',
      enum: ['auto', 'remote_options', 'value_candidates', 'resolve_ids'],
      description:
        'auto picks remote_options when available else value_candidates; resolve_ids maps IDs to display labels.',
    },
    query: {
      type: 'string',
      maxLength: 120,
      description: 'Search keyword (empty string lists default top values).',
    },
    ids: {
      type: 'array',
      maxItems: MAX_LIMIT,
      items: { type: ['string', 'number'] },
      description:
        'Entity IDs to resolve into display labels when mode=resolve_ids.',
    },
    cursor: { type: 'string' },
    limit: { type: 'integer', minimum: 1, maximum: MAX_LIMIT },
  },
};

export interface LookupValuesDeps extends ToolTitleOptions {
  readonly registry: ViewToolRegistry;
  readonly textWords?: TextWords;
  readonly maxOutputBytes?: number;
}

interface ParsedLookupArgs {
  readonly field: string;
  readonly source: string;
  readonly definitionId: string | undefined;
  readonly targetId: string | undefined;
  readonly panelId: string | undefined;
  readonly formId: string | undefined;
  readonly mode: string;
  readonly query: string;
  readonly cursor: string | undefined;
  readonly limit: number;
  readonly ids: readonly (string | number)[];
}

function parseLookupArgs(
  args: Readonly<Record<string, unknown>>,
): ParsedLookupArgs {
  const definitionId =
    typeof args.definitionId === 'string' && args.definitionId.trim() !== ''
      ? args.definitionId.trim()
      : undefined;
  return {
    field: typeof args.field === 'string' ? args.field : '',
    source: typeof args.source === 'string' ? args.source : 'auto',
    definitionId,
    targetId: typeof args.targetId === 'string' ? args.targetId : undefined,
    panelId: typeof args.panelId === 'string' ? args.panelId : undefined,
    formId: typeof args.formId === 'string' ? args.formId : undefined,
    mode: typeof args.mode === 'string' ? args.mode : 'auto',
    query: typeof args.query === 'string' ? args.query : '',
    cursor: typeof args.cursor === 'string' ? args.cursor : undefined,
    limit: Math.min(
      MAX_LIMIT,
      Math.max(
        1,
        typeof args.limit === 'number' ? Math.floor(args.limit) : DEFAULT_LIMIT,
      ),
    ),
    ids: Array.isArray(args.ids)
      ? args.ids.filter(
          (item): item is string | number =>
            typeof item === 'string' || typeof item === 'number',
        )
      : [],
  };
}

async function lookupFromExplicitForm(
  registry: ViewToolRegistry,
  parsed: ParsedLookupArgs,
  signal: AbortSignal,
): Promise<{ readonly ok: boolean; readonly payload: ToolJsonObject }> {
  const formRes = registry.resolveForm(parsed.formId);
  if (formRes.status !== 'ok') {
    const openIds = registry.getSnapshot().forms.map(f => f.formId);
    return {
      ok: false,
      payload: toolError(
        'not_found',
        parsed.formId
          ? `Open form "${parsed.formId}" was not found.`
          : 'No open form is currently registered.',
        {
          ...(openIds.length > 0 ? { availableFormIds: openIds } : {}),
          hint:
            openIds.length > 0
              ? `Pass one of the open formId values (${formatBoundedList(openIds)}) or omit formId.`
              : 'No form is open; set source: "surface" or open a form first.',
        },
      ),
    };
  }
  return {
    ok: true,
    payload: await lookupFromForm(
      formRes.entry,
      parsed.field,
      parsed.mode,
      parsed.query,
      parsed.ids,
      parsed.cursor,
      parsed.limit,
      signal,
    ),
  };
}

async function lookupFromResolvedSurface(
  entry: SurfaceRegistrationEntry,
  parsed: ParsedLookupArgs,
  depsWords: TextWords | undefined,
  hostWords: TextWords | undefined,
  signal: AbortSignal,
): Promise<ToolJsonObject> {
  const binding = entry.binding;
  let dataRuntime: ViewRuntime<DataViewConfig>;
  if (binding.kind === 'dashboard') {
    if (parsed.source === 'dashboard_filter' || !parsed.panelId) {
      return lookupFromDashboardFilter(
        binding.runtime,
        binding.engine,
        parsed.field,
        parsed.query,
        parsed.cursor,
        parsed.limit,
        signal,
        binding.textWords ?? depsWords,
        hostWords,
        parsed.mode,
        parsed.ids,
      );
    }
    const panelRuntime = binding.runtime.panelRuntime(parsed.panelId);
    if (!panelRuntime) {
      const availablePanels = binding.runtime
        .getSnapshot()
        .draft.panels.filter(p => binding.runtime.panelRuntime(p.id))
        .map(p => p.id);
      return toolError(
        'not_found',
        `Dashboard panel "${parsed.panelId}" is not active or has no data runtime.`,
        {
          ...(availablePanels.length > 0 ? { availablePanels } : {}),
          hint:
            availablePanels.length > 0
              ? `Pass an active data panelId (${formatBoundedList(availablePanels)}) or omit panelId to query dashboard-level filters.`
              : 'Omit panelId to query dashboard-level filters, or call view_inspect(include: ["panels"]).',
        },
      );
    }
    dataRuntime = panelRuntime;
  } else {
    dataRuntime = binding.runtime;
  }

  return lookupFromDataField(
    {
      source: 'surface',
      definition: dataRuntime.definition,
      engine: binding.engine,
      runtime: dataRuntime,
      ...(binding.kind === 'dashboard' ? { board: binding.runtime } : {}),
      words: binding.textWords ?? depsWords,
      hostWords,
    },
    parsed.field,
    parsed.mode,
    parsed.query,
    parsed.ids,
    parsed.cursor,
    parsed.limit,
    signal,
  );
}

/** Creates the `field_lookup_values` read-only tool unifying remote options, candidates, and ID resolution. */
export function createFieldLookupValuesTool(deps: LookupValuesDeps): WowTool {
  const maxBytes = deps.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return {
    name: 'field_lookup_values',
    title: toolTitleOf(VIEW_TOOL_TITLES, 'field_lookup_values', deps),
    description:
      'Search remote entity options (OptionSource / form searchOptions), discover top frequent field values within the active scope (valueCandidates), or resolve entity IDs to human-readable labels. Check lookupModes in view_inspect or catalog_discover(view_schema) first; skip this tool on plain fields without lookupModes. Pass definitionId to look up or resolve IDs on any registered DataViewDefinition without navigating away from the current page.',
    domain: 'catalog',
    safety: 'read',
    risk: 'safe',
    parameters: LOOKUP_VALUES_SCHEMA,
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Field value lookup was aborted.', {
          hint: ABORTED_HINT,
        });
      }
      const parsed = parseLookupArgs(args);
      if (!parsed.field) {
        return toolError('invalid_arguments', 'field is required.', {
          hint: 'Call view_inspect(include: ["schema"]) or form_inspect to discover field names, then pass field.',
        });
      }
      if (!LOOKUP_SOURCE_SET.has(parsed.source)) {
        return toolError(
          'invalid_arguments',
          `Invalid lookup source "${parsed.source}".`,
          {
            hint: `Set source to one of: ${LOOKUP_SOURCES.join(', ')}.`,
          },
        );
      }
      if (!LOOKUP_MODE_SET.has(parsed.mode)) {
        return toolError(
          'invalid_arguments',
          `Invalid lookup mode "${parsed.mode}".`,
          {
            hint: `Set mode to one of: ${LOOKUP_MODES.join(', ')}.`,
          },
        );
      }
      const hostWords = deps.registry.getHostContext().textWords;

      const finish = (
        payload: ToolJsonObject,
        surface?: SurfaceRegistrationEntry,
        engine?: ViewEngine,
      ): ToolJsonObject => {
        const resolver = buildTextResolver(
          surface?.binding.textWords ?? deps.textWords,
          hostWords,
          surface?.binding.engine ?? engine,
        );
        const resolved = resolveJsonText(payload, resolver) as ToolJsonObject;
        const { warnings: existingWarnings, ...withoutWarnings } = resolved;
        const budgeted = applyOutputBudget(
          withoutWarnings as ToolJsonObject,
          maxBytes,
        );
        const warnings = Array.isArray(existingWarnings)
          ? [...existingWarnings]
          : [];
        if (budgeted.outputTruncated !== true) {
          return warnings.length > 0 ? { ...budgeted, warnings } : budgeted;
        }
        const next: Record<string, ToolJsonValue> = { ...budgeted };
        delete next.nextCursor;
        if (next.ok === true && next.mode !== 'resolve_ids') {
          next.complete = false;
        }
        warnings.push(
          'Lookup output was truncated to fit the response byte budget; pass a narrower query string or a smaller limit.',
        );
        next.warnings = warnings;
        return next;
      };

      if (
        parsed.source === 'definition' ||
        (parsed.source === 'auto' && parsed.definitionId !== undefined)
      ) {
        const result = await lookupFromDefinition({
          registry: deps.registry,
          definitionId: parsed.definitionId,
          targetId: parsed.targetId,
          field: parsed.field,
          mode: parsed.mode,
          query: parsed.query,
          ids: parsed.ids,
          cursor: parsed.cursor,
          limit: parsed.limit,
          signal: ctx.signal,
          words: deps.textWords,
          hostWords,
        });
        return finish(result.payload, undefined, result.engine);
      }

      if (
        parsed.source === 'form' ||
        (parsed.source === 'auto' && parsed.formId !== undefined)
      ) {
        const formOutcome = await lookupFromExplicitForm(
          deps.registry,
          parsed,
          ctx.signal,
        );
        return formOutcome.ok
          ? finish(formOutcome.payload)
          : formOutcome.payload;
      }

      if (
        parsed.source === 'auto' &&
        parsed.targetId === undefined &&
        parsed.panelId === undefined
      ) {
        const formRes = deps.registry.resolveForm();
        if (formRes.status === 'ok') {
          const hasField = formRes.entry.handle
            .snapshot()
            .fields.some(item => item.path === parsed.field);
          if (hasField) {
            return finish(
              await lookupFromForm(
                formRes.entry,
                parsed.field,
                parsed.mode,
                parsed.query,
                parsed.ids,
                parsed.cursor,
                parsed.limit,
                ctx.signal,
              ),
            );
          }
        }
      }

      const expectedKinds =
        parsed.source === 'dashboard_filter'
          ? (['dashboard'] as const)
          : undefined;
      const surfaceRes = resolveSurfaceOrError(
        deps.registry,
        parsed.targetId,
        expectedKinds,
      );
      if (!surfaceRes.ok) {
        return surfaceRes.error;
      }

      return finish(
        await lookupFromResolvedSurface(
          surfaceRes.entry,
          parsed,
          deps.textWords,
          hostWords,
          ctx.signal,
        ),
        surfaceRes.entry,
      );
    },
  };
}
