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

import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import { AggregationGroupTypes } from './wire.js';
import type {
  AnalysisGroup,
  AnalysisViewConfig,
  DataViewConfig,
  DataViewDefinition,
  FieldDefinition,
  FieldOption,
  TextResolver,
} from '@ahoo-wang/wow-view-engine';
import { analysisScope } from '@ahoo-wang/wow-view-engine/spi';
import type { ViewEngine, ViewRuntime } from '@ahoo-wang/wow-view-engine';
import type { BudgetShrinkStep } from '../core/budget.js';
import {
  isMaskedFieldInDefinition,
  safeResolveOptionSource,
} from './lookupOptions.js';
import { isSensitiveFieldDefinition, REDACTED_VALUE } from './redact.js';
import { resolveText } from './text.js';

/** Default maximum number of unique raw group keys resolved per group column. */
export const DEFAULT_MAX_RESOLVED_KEYS_PER_GROUP = 50;

const UNSAFE_KEYS = new Set(['__proto__', 'constructor', 'prototype']);

/** Options for {@link resolveGroupLabelsForDefinition}. */
export interface ResolveGroupLabelsOptions {
  /** Group specifications mapping result row aliases to source fields; omitted matches row keys directly against definition fields. */
  readonly groups?: readonly AnalysisGroup[];
  /** Optional reachable fields from `analysisScope` (such as nested element fields). */
  readonly reachable?: ReadonlyMap<string, FieldDefinition>;
  /** Engine used to look up registered remote `OptionSource`s and fallback text words. */
  readonly engine?: ViewEngine;
  /** Optional runtime checked first for runtime-scoped `OptionSource`s and cached labels. */
  readonly runtime?: ViewRuntime<DataViewConfig>;
  /** Optional text resolver for resolving marked `Text` option labels. */
  readonly resolver?: TextResolver;
  /** Optional cancellation signal forwarded to remote `OptionSource` calls. */
  readonly signal?: AbortSignal;
  /** Maximum unique raw keys resolved per group column (defaults to 50). */
  readonly maxKeysPerGroup?: number;
}

/** Result of resolving display labels for group keys in analysis result rows. */
export interface ResolveGroupLabelsResult {
  /** Map of group alias -> `{ [rawId]: displayLabel }` for columns where at least one label resolved. */
  readonly resolvedLabels: Readonly<
    Record<string, Readonly<Record<string, string>>>
  >;
  /** Non-fatal warnings recorded when a remote resolver fails, is unavailable, or hits the key cap. */
  readonly warnings: readonly string[];
}

interface ResolvableGroupTarget {
  readonly alias: string;
  readonly fieldName: string;
  readonly fieldDef: FieldDefinition;
}

/** Recursively collects fields (including dot-qualified nested `elements` fields) into `out`. */
export function collectDefinitionFields(
  fields: readonly FieldDefinition[],
  prefix: string,
  out: Map<string, FieldDefinition>,
): void {
  for (const field of fields) {
    const qualified = prefix === '' ? field.name : `${prefix}.${field.name}`;
    out.set(qualified, { ...field, name: qualified });
    if (field.elements) {
      collectDefinitionFields(field.elements, qualified, out);
    }
  }
}

function canResolveField(
  definition: DataViewDefinition,
  fieldDef: FieldDefinition | undefined,
  fieldName: string,
  alias: string,
): fieldDef is FieldDefinition {
  if (!fieldDef) return false;
  if (
    isSensitiveFieldDefinition(fieldDef, fieldName) ||
    isSensitiveFieldDefinition(undefined, alias)
  ) {
    return false;
  }
  if (
    isMaskedFieldInDefinition(definition, fieldName) ||
    isMaskedFieldInDefinition(definition, alias)
  ) {
    return false;
  }
  return Boolean(
    (fieldDef.options && fieldDef.options.length > 0) || fieldDef.remote,
  );
}

function collectResolvableTargets(
  definition: DataViewDefinition,
  rows: readonly Readonly<Record<string, unknown>>[],
  groups: readonly AnalysisGroup[] | undefined,
  reachable: ReadonlyMap<string, FieldDefinition> | undefined,
): readonly ResolvableGroupTarget[] {
  const allFields = new Map<string, FieldDefinition>();
  collectDefinitionFields(definition.fields, '', allFields);
  if (reachable) {
    for (const [name, field] of reachable) {
      allFields.set(name, field);
    }
  }

  const targets: ResolvableGroupTarget[] = [];
  const seenAliases = new Set<string>();

  if (groups) {
    for (const group of groups) {
      if (
        group.type !== AggregationGroupTypes.TERMS ||
        !('field' in group) ||
        typeof group.field !== 'string'
      ) {
        continue;
      }
      if (UNSAFE_KEYS.has(group.alias) || seenAliases.has(group.alias)) {
        continue;
      }
      const fieldDef = allFields.get(group.field);
      if (!canResolveField(definition, fieldDef, group.field, group.alias)) {
        continue;
      }
      seenAliases.add(group.alias);
      targets.push({ alias: group.alias, fieldName: group.field, fieldDef });
    }
    return targets;
  }

  for (const row of rows) {
    for (const key of Object.keys(row)) {
      if (UNSAFE_KEYS.has(key) || seenAliases.has(key)) continue;
      const fieldDef = allFields.get(key);
      if (!canResolveField(definition, fieldDef, key, key)) continue;
      seenAliases.add(key);
      targets.push({ alias: key, fieldName: key, fieldDef });
    }
  }
  return targets;
}

function collectUniqueRawKeys(
  rows: readonly Readonly<Record<string, unknown>>[],
  alias: string,
  maxKeys: number,
): { readonly keys: readonly (string | number)[]; readonly capped: boolean } {
  const keys: (string | number)[] = [];
  const seen = new Set<string>();
  let capped = false;
  for (const row of rows) {
    const raw = row[alias];
    if (
      (typeof raw !== 'string' && typeof raw !== 'number') ||
      (typeof raw === 'string' && (raw === '' || raw === REDACTED_VALUE)) ||
      (typeof raw === 'number' && !Number.isFinite(raw))
    ) {
      continue;
    }
    const keyStr = String(raw);
    if (UNSAFE_KEYS.has(keyStr) || seen.has(keyStr)) continue;
    if (keys.length >= maxKeys) {
      capped = true;
      break;
    }
    seen.add(keyStr);
    keys.push(raw);
  }
  return { keys, capped };
}

function matchOptionLabel(
  options: readonly FieldOption[],
  id: string | number,
  resolver: TextResolver | undefined,
  engine: ViewEngine | undefined,
): string | undefined {
  const exact = options.find(
    opt => Object.is(opt.value, id) || String(opt.value) === String(id),
  );
  return exact
    ? resolveText(exact.label, resolver, undefined, engine)
    : undefined;
}

function formatResolverError(error: unknown): string {
  if (error instanceof Error && error.message.trim() !== '') {
    return error.message.trim();
  }
  return typeof error === 'string' && error.trim() !== ''
    ? error.trim()
    : 'resolver threw an error';
}

/**
 * Resolves display labels for group columns in analysis/aggregation result rows
 * using static `FieldDefinition.options` or registered remote `OptionSource`s.
 *
 * Skips sensitive and access-masked fields, bounds resolution to at most
 * `maxKeysPerGroup` unique keys per column, honors `signal`, and turns remote
 * resolver failures into non-fatal warnings rather than failing the query.
 */
export async function resolveGroupLabelsForDefinition(
  definition: DataViewDefinition,
  rows: readonly Readonly<Record<string, unknown>>[],
  options: ResolveGroupLabelsOptions = {},
): Promise<ResolveGroupLabelsResult> {
  if (rows.length === 0 || options.signal?.aborted) {
    return { resolvedLabels: {}, warnings: [] };
  }

  const maxKeys = Math.max(
    1,
    Math.floor(options.maxKeysPerGroup ?? DEFAULT_MAX_RESOLVED_KEYS_PER_GROUP),
  );
  const targets = collectResolvableTargets(
    definition,
    rows,
    options.groups,
    options.reachable,
  );
  if (targets.length === 0) {
    return { resolvedLabels: {}, warnings: [] };
  }

  const resolvedLabels: Record<string, Record<string, string>> = {};
  const warnings: string[] = [];
  const labelReader =
    options.runtime?.labels ?? options.engine?.openRuntimes()[0]?.labels;

  for (const target of targets) {
    if (options.signal?.aborted) break;
    const { keys, capped } = collectUniqueRawKeys(rows, target.alias, maxKeys);
    if (keys.length === 0) continue;
    if (capped) {
      warnings.push(
        `Label resolution for group "${target.alias}" was capped at ${maxKeys} unique keys.`,
      );
    }

    const columnMap: Record<string, string> = {};
    const unresolved: (string | number)[] = [];

    if (target.fieldDef.options && target.fieldDef.options.length > 0) {
      for (const id of keys) {
        const label = matchOptionLabel(
          target.fieldDef.options,
          id,
          options.resolver,
          options.engine,
        );
        if (label !== undefined) {
          columnMap[String(id)] = label;
        } else {
          unresolved.push(id);
        }
      }
    } else {
      unresolved.push(...keys);
    }

    const remote = target.fieldDef.remote;
    if (remote && unresolved.length > 0 && !options.signal?.aborted) {
      const stillMissing: (string | number)[] = [];
      let foundFromCache = false;
      for (const id of unresolved) {
        const cached = labelReader?.label(remote, id);
        if (cached?.status === 'resolved') {
          columnMap[String(id)] = resolveText(
            cached.option.label,
            options.resolver,
            undefined,
            options.engine,
          );
          foundFromCache = true;
        } else {
          stillMissing.push(id);
        }
      }

      if (stillMissing.length > 0) {
        const optionSource = safeResolveOptionSource(
          options.runtime,
          options.engine,
          remote,
        );
        let remoteItems: readonly FieldOption[] | undefined;

        if (optionSource) {
          try {
            if (typeof optionSource.resolve === 'function') {
              remoteItems = await optionSource.resolve([...stillMissing], {
                signal: options.signal,
              });
            } else if (typeof optionSource.search === 'function') {
              const page = await optionSource.search(
                { query: '' },
                { signal: options.signal },
              );
              remoteItems = page.items;
            }
          } catch (error) {
            if (options.signal?.aborted) break;
            warnings.push(
              `Failed to resolve labels for group "${target.alias}" (remote "${remote}"): ${formatResolverError(error)}. Raw IDs remain in result rows.`,
            );
          }
        }

        if (remoteItems && remoteItems.length > 0) {
          for (const id of stillMissing) {
            const label = matchOptionLabel(
              remoteItems,
              id,
              options.resolver,
              options.engine,
            );
            if (label !== undefined) {
              columnMap[String(id)] = label;
            }
          }
        }

        if (
          !optionSource &&
          !foundFromCache &&
          Object.keys(columnMap).length === 0
        ) {
          warnings.push(
            `Could not resolve labels for group "${target.alias}": no OptionSource is registered for remote "${remote}".`,
          );
        }
      }
    }

    if (Object.keys(columnMap).length > 0) {
      resolvedLabels[target.alias] = columnMap;
    }
  }

  return { resolvedLabels, warnings };
}

/** Resolves display labels for an `AnalysisViewConfig` execution using its analysis scope. */
export async function resolveAnalysisConfigLabels(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  rows: readonly Readonly<Record<string, unknown>>[],
  options: Omit<ResolveGroupLabelsOptions, 'groups' | 'reachable'> = {},
): Promise<ResolveGroupLabelsResult> {
  const scope = definition.analysis
    ? analysisScope(definition, definition.analysis, config)
    : null;
  return resolveGroupLabelsForDefinition(definition, rows, {
    ...options,
    groups: config.groups,
    reachable: scope?.reachable,
  });
}

/** Warning returned when `resolveLabels: true` is passed to `open_ad_hoc` with `showInWorkbench: true`. */
export const WORKBENCH_RESOLVE_LABELS_WARNING =
  'resolveLabels is only populated when open_ad_hoc computes headlessly (adHoc.showInWorkbench: false); call view_inspect(resolveLabels: true) once the workbench view finishes loading.';

/** Resolves display labels for an `AnalysisViewConfig` execution and returns optional `{ resolvedLabels, warnings }` payload fields. */
export async function resolveAnalysisLabelFields(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  rows: readonly Readonly<Record<string, unknown>>[],
  options: Omit<ResolveGroupLabelsOptions, 'groups' | 'reachable'> = {},
): Promise<Record<string, unknown>> {
  const result = await resolveAnalysisConfigLabels(
    definition,
    config,
    rows,
    options,
  );
  return {
    ...(Object.keys(result.resolvedLabels).length > 0
      ? { resolvedLabels: result.resolvedLabels }
      : {}),
    ...(result.warnings.length > 0 ? { warnings: result.warnings } : {}),
  };
}

function trimResolvedLabelsObject(
  value: ToolJsonValue | undefined,
): ToolJsonObject | null {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null;
  let changed = false;
  const next: Record<string, ToolJsonValue> = {};
  for (const [alias, rawMap] of Object.entries(value)) {
    if (!rawMap || typeof rawMap !== 'object' || Array.isArray(rawMap)) {
      next[alias] = rawMap;
      continue;
    }
    const entries = Object.entries(rawMap);
    if (entries.length > 10) {
      const halved = Math.max(10, Math.floor(entries.length / 2));
      next[alias] = Object.fromEntries(entries.slice(0, halved));
      changed = true;
    } else {
      next[alias] = rawMap;
    }
  }
  return changed ? next : null;
}

/**
 * Progressive budget shrink steps for `resolvedLabels` (both top-level and
 * nested inside `panelDetail`) so label resolution stays within `maxOutputBytes`.
 */
export const RESOLVED_LABELS_SHRINK_STEPS: readonly BudgetShrinkStep<ToolJsonObject>[] =
  [
    current => {
      const trimmed = trimResolvedLabelsObject(current.resolvedLabels);
      return trimmed ? { ...current, resolvedLabels: trimmed } : null;
    },
    current => {
      const detail = current.panelDetail;
      if (!detail || typeof detail !== 'object' || Array.isArray(detail)) {
        return null;
      }
      const detailObj = detail as ToolJsonObject;
      const trimmed = trimResolvedLabelsObject(detailObj.resolvedLabels);
      return trimmed
        ? { ...current, panelDetail: { ...detailObj, resolvedLabels: trimmed } }
        : null;
    },
    current => {
      if (!('resolvedLabels' in current)) return null;
      const next = { ...current };
      delete next.resolvedLabels;
      return next;
    },
    current => {
      const detail = current.panelDetail;
      if (
        !detail ||
        typeof detail !== 'object' ||
        Array.isArray(detail) ||
        !('resolvedLabels' in detail)
      ) {
        return null;
      }
      const nextDetail = { ...detail };
      delete nextDetail.resolvedLabels;
      return { ...current, panelDetail: nextDetail };
    },
  ];
