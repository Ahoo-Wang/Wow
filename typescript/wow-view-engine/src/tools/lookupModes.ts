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
  isMaskedColumn,
  type DataViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
} from '../model/index.js';
import { valueCandidateField } from '../analysis/index.js';
import type {
  DashboardRuntime,
  OptionSource,
  ViewEngine,
  ViewRuntime,
} from '../runtime/index.js';
import { isSensitiveFieldDefinition, qualifiedFields } from './redact.js';

/** Valid `mode` values accepted by `field_lookup_values`. */
export type FieldLookupMode =
  'auto' | 'remote_options' | 'value_candidates' | 'resolve_ids';

export interface ResolveFieldLookupModesOptions {
  readonly runtime?: ViewRuntime<DataViewConfig>;
  readonly engine?: ViewEngine;
  readonly source?: 'surface' | 'definition';
}

/** Resolves a remote `OptionSource` from a runtime or engine, returning `null` if unregistered or throwing. */
export function safeResolveOptionSource(
  runtime:
    { optionSource(remote: string): OptionSource | null } | null | undefined,
  engine: ViewEngine | null | undefined,
  remote: string,
): OptionSource | null {
  const fromRuntime = runtime?.optionSource(remote) ?? null;
  if (fromRuntime) return fromRuntime;
  if (!engine) return null;
  try {
    return engine.optionSource(remote) ?? null;
  } catch {
    return null;
  }
}

/** Returns `true` when `fieldName` is masked by definition-level `access.maskedColumns` or `access.joinMasks`. */
export function isMaskedFieldInDefinition(
  definition: DataViewDefinition,
  fieldName: string,
): boolean {
  return isMaskedColumn(fieldName, definition.access);
}

/**
 * Resolves the exact `field_lookup_values` modes actually supported by `field`.
 * Returns an empty array for plain/non-lookup, unwired remote, sensitive, or masked fields.
 */
export function resolveFieldLookupModes(
  field: FieldDefinition,
  definition: DataViewDefinition,
  options: ResolveFieldLookupModesOptions = {},
): readonly FieldLookupMode[] {
  if (
    isSensitiveFieldDefinition(field) ||
    isMaskedFieldInDefinition(definition, field.name)
  ) {
    return [];
  }
  const { runtime, engine, source } = options;
  const modes: FieldLookupMode[] = [];
  const hasWiredRemote =
    field.remote !== undefined &&
    safeResolveOptionSource(runtime, engine, field.remote) !== null;
  const hasStaticOptions =
    field.options !== undefined && field.options.length > 0;
  const hasCandidates = runtime
    ? runtime.valueCandidates(field.name) !== null
    : source !== 'definition' &&
      engine !== undefined &&
      valueCandidateField(definition, field.name, engine.kinds) !== null;

  if (hasWiredRemote) {
    modes.push('remote_options');
  }
  if (hasCandidates) {
    modes.push('value_candidates');
  }
  if (!field.remote && hasStaticOptions && !hasCandidates) {
    modes.push('auto');
  }
  if (hasWiredRemote || (!field.remote && hasStaticOptions)) {
    modes.push('resolve_ids');
  }
  return modes;
}

/** Whether the field at `path`, or an array it is an entry's of, is withheld. */
function isPathWithheld(definition: DataViewDefinition, path: string): boolean {
  const byPath = qualifiedFields(definition.fields);
  const segments = path.split('.');
  return segments.some((_segment, at) => {
    const here = segments.slice(0, at + 1).join('.');
    return (
      isSensitiveFieldDefinition(byPath.get(here), here) ||
      isMaskedFieldInDefinition(definition, here)
    );
  });
}

/**
 * Whether the tools answer none of a field's values: it is sensitive or
 * masked by access, an entry's field of an array that is, or a search that
 * looks in a field that is (one that names no field is judged by its name).
 */
export function isWithheldIn(
  definition: DataViewDefinition,
  field: FieldDefinition,
): boolean {
  if (
    isSensitiveFieldDefinition(field) ||
    isPathWithheld(definition, field.name)
  )
    return true;
  const inside = field.name.slice(0, field.name.lastIndexOf('.') + 1);
  return (field.searchFields ?? []).some(name =>
    isPathWithheld(definition, `${inside}${name}`),
  );
}

/**
 * Whether the entities of `remote` are named by withheld fields alone: a
 * filter takes the remote of a field it is wired to and keeps it once the
 * wire is gone, so the remote is judged by the fields that name it.
 */
function isRemoteWithheld(remote: string, engine: ViewEngine): boolean {
  const named = [...engine.definitions.values()].flatMap(definition =>
    definition.kind === 'data'
      ? definition.fields
          .filter(field => field.remote === remote)
          .map(field => isWithheldIn(definition, field))
      : [],
  );
  return named.length > 0 && named.every(Boolean);
}

/** Why a filter is withheld by what it is now known to be wired to, if so. */
function withheldNow(
  field: FieldDefinition,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): string | null {
  if (isSensitiveFieldDefinition(field)) return 'is sensitive';
  for (const wire of runtime.wiredFields(field.name)) {
    if (!wire.definition || !wire.field) continue;
    if (isSensitiveFieldDefinition(wire.field))
      return 'is wired to a sensitive field';
    if (isWithheldIn(wire.definition, wire.field))
      return 'is wired to a field masked by access policy';
  }
  return field.remote !== undefined && isRemoteWithheld(field.remote, engine)
    ? 'lists the entities of sensitive fields'
    : null;
}

/**
 * Whether a panel field that cannot be read may be withheld: where any
 * definition withholds the field of its name, and where none declares one.
 */
function mayBeWithheld(name: string, engine: ViewEngine): boolean {
  const declared = [...engine.definitions.values()].flatMap(definition => {
    const field =
      definition.kind === 'data'
        ? definition.fields.find(entry => entry.name === name)
        : undefined;
    return field && definition.kind === 'data'
      ? [isWithheldIn(definition, field)]
      : [];
  });
  return declared.length === 0 || declared.some(Boolean);
}

/** The wires of the filter `name`, each by its panel and the field it names. */
function wiresOf(name: string, runtime: DashboardRuntime) {
  return runtime.getSnapshot().applied.panels.flatMap(panel =>
    panel.kind === 'view'
      ? panel.bindings
          .filter(binding => binding.dashboardField === name)
          .map(({ panelField }) => ({
            key: JSON.stringify([panel.id, panelField]),
            panelField,
            isRead:
              runtime
                .panelDefinition(panel.id)
                ?.fields.some(field => field.name === panelField) === true,
          }))
      : [],
  );
}

/** The wires of a filter that cannot be read and may lead to a withheld field. */
function openWires(
  name: string,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): readonly string[] {
  return wiresOf(name, runtime)
    .filter(wire => !wire.isRead && mayBeWithheld(wire.panelField, engine))
    .map(wire => wire.key);
}

/** The filters of each open board seen withheld since a tool first read it. */
const seenWithheld = new WeakMap<DashboardRuntime, Set<string>>();

/** The same by saved board, for one closed and opened again. */
const seenOnSaved = new WeakMap<ViewEngine, Map<string, Set<string>>>();

/**
 * The filters of `runtime` that are or were withheld. A filter keeps its
 * value, its default and its options when a wire is taken off it, so one seen
 * withheld stays so while the application is open, whoever rewires it; so
 * does one that lost a wire before it could be read. A board first read after
 * its wire was taken off, or copied, is judged by the wires it has.
 */
export function everWithheld(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): ReadonlySet<string> {
  const known = seenWithheld.get(runtime);
  if (known) return known;
  const saved = seenOnSaved.get(engine) ?? new Map<string, Set<string>>();
  seenOnSaved.set(engine, saved);
  const savedId = () => runtime.getSnapshot().saved?.id;
  const seen = saved.get(savedId() ?? '') ?? new Set<string>();
  const open = new Map<string, readonly string[]>();
  const note = () => {
    for (const { name } of runtime.fields) {
      const left = new Set(wiresOf(name, runtime).map(wire => wire.key));
      if (open.get(name)?.some(key => !left.has(key))) seen.add(name);
      open.set(name, openWires(name, runtime, engine));
    }
    for (const field of runtime.fields)
      if (!seen.has(field.name) && withheldNow(field, runtime, engine))
        seen.add(field.name);
    const id = savedId();
    if (id !== undefined && seen.size > 0) saved.set(id, seen);
  };
  seenWithheld.set(runtime, seen);
  note();
  // Read by every change of the board, not by the next call of a tool: the
  // wire may be gone by then.
  runtime.subscribe(note);
  return seen;
}

/**
 * Why a dashboard filter's values are withheld, or `null`. A filter lists the
 * values of the panels' fields it is wired to, so one wired to a sensitive or
 * access-masked field is withheld as that field is, and stays so once the
 * wire is gone (`everWithheld`). While a wire cannot be read it is withheld
 * where the field may be; a list of its own — its options, its remote —
 * stands for the wired fields' values too, so it is while any wire cannot.
 */
export function withheldFilterReason(
  field: FieldDefinition,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): string | null {
  const seen = everWithheld(runtime, engine);
  const now = withheldNow(field, runtime, engine);
  if (now !== null) return now;
  if (seen.has(field.name)) return 'was wired to a withheld field';
  const isListed = field.remote !== undefined || field.options !== undefined;
  return openWires(field.name, runtime, engine).length > 0 ||
    (isListed &&
      runtime
        .wiredFields(field.name)
        .some(wire => !wire.definition || !wire.field))
    ? 'is wired to a panel field that cannot be read'
    : null;
}

/**
 * Resolves the exact `field_lookup_values` modes actually supported by a dashboard filter.
 * Returns an empty array for plain/non-lookup, unwired remote, or withheld filters.
 */
export function resolveDashboardFilterLookupModes(
  field: FieldDefinition,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): readonly FieldLookupMode[] {
  if (withheldFilterReason(field, runtime, engine) !== null) {
    return [];
  }
  const modes: FieldLookupMode[] = [];
  const hasWiredRemote =
    field.remote !== undefined &&
    safeResolveOptionSource(runtime, engine, field.remote) !== null;
  const staticOpts = field.options ?? runtime.wiredOptions(field.name);
  const hasStaticOptions = staticOpts !== null && staticOpts.length > 0;
  const hasCandidates = runtime.valueCandidates(field.name) !== null;

  if (hasWiredRemote) {
    modes.push('remote_options');
  }
  if (hasCandidates) {
    modes.push('value_candidates');
  }
  if (hasStaticOptions && !hasWiredRemote && !hasCandidates) {
    modes.push('auto');
  }
  if (hasWiredRemote || hasStaticOptions) {
    modes.push('resolve_ids');
  }
  return modes;
}

function definitionAdHocHint(definitionId: string): string {
  return `wow_aggregate or view_explore(action: "open_ad_hoc", targetDefinitionId: "${definitionId}", adHoc: { kind: "record", config: {}, showInWorkbench: false })`;
}

function plainFieldLookupHint(
  fieldName: string,
  source: 'surface' | 'definition',
  definitionId: string,
): string {
  if (source === 'definition') {
    return `Field "${fieldName}" is a plain/non-lookup field and does not support static options, remote optionSource, or value candidates; filter it directly (e.g. using contains/eq) or inspect live values via ${definitionAdHocHint(definitionId)} instead of calling field_lookup_values.`;
  }
  return `Field "${fieldName}" is a plain/non-lookup field and does not support static options, remote optionSource, or value candidates; filter it directly (e.g. using contains/eq) instead of calling field_lookup_values.`;
}

/** Builds an accurate hint when `remote_options` is requested on a field without a remote `optionSource`. */
export function buildMissingRemoteOptionSourceHint(params: {
  readonly field: FieldDefinition;
  readonly definition: DataViewDefinition;
  readonly engine: ViewEngine;
  readonly runtime?: ViewRuntime<DataViewConfig>;
  readonly source: 'surface' | 'definition';
}): string {
  const { field, definition, engine, runtime, source } = params;
  const supportedModes = resolveFieldLookupModes(field, definition, {
    runtime,
    engine,
    source,
  });
  if (supportedModes.includes('value_candidates')) {
    return 'Retry with mode: "value_candidates" or "auto" to discover frequent values, or filter directly with view_query.';
  }
  if (
    source === 'definition' &&
    valueCandidateField(definition, field.name, engine.kinds) !== null
  ) {
    return `Field "${field.name}" on definition "${definition.id}" does not declare static options or a remote optionSource; value_candidates requires a mounted view surface, or inspect live values via ${definitionAdHocHint(definition.id)}.`;
  }
  return plainFieldLookupHint(field.name, source, definition.id);
}

/** Builds an accurate hint when a field declares `remote` but no `OptionSource` is wired. */
export function buildUnwiredOptionSourceHint(params: {
  readonly field: FieldDefinition;
  readonly definition: DataViewDefinition;
  readonly engine: ViewEngine;
  readonly runtime?: ViewRuntime<DataViewConfig>;
  readonly source: 'surface' | 'definition';
  readonly remote: string;
}): string {
  const { field, definition, engine, runtime, source, remote } = params;
  const supportedModes = resolveFieldLookupModes(field, definition, {
    runtime,
    engine,
    source,
  });
  if (supportedModes.includes('value_candidates')) {
    return 'Try mode: "value_candidates" to inspect existing values in the dataset, or ask the user for the exact ID.';
  }
  if (source === 'definition') {
    return `No OptionSource is wired for remote key "${remote}" and "${field.name}" does not support value candidates on definition "${definition.id}"; inspect live values via ${definitionAdHocHint(definition.id)} or ask the user for the exact ID instead of retrying field_lookup_values.`;
  }
  return `No OptionSource is wired for remote key "${remote}" and "${field.name}" does not support value candidates; inspect sample values via view_inspect(include: ["data"]), filter it directly, or ask the user for the exact ID instead of retrying field_lookup_values.`;
}

/** Builds an accurate hint when `value_candidates` (or `auto`) is unsupported on a data field. */
export function buildUnsupportedCandidatesHint(params: {
  readonly field: FieldDefinition;
  readonly definition: DataViewDefinition;
  readonly engine: ViewEngine;
  readonly runtime?: ViewRuntime<DataViewConfig>;
  readonly source: 'surface' | 'definition';
}): string {
  const { field, definition, engine, runtime, source } = params;
  const supportedModes = resolveFieldLookupModes(field, definition, {
    runtime,
    engine,
    source,
  });
  if (supportedModes.includes('remote_options')) {
    return source === 'definition'
      ? `Field "${field.name}" on definition "${definition.id}" uses a remote optionSource; retry with mode: "remote_options", "auto", or "resolve_ids".`
      : `Field "${field.name}" uses a remote optionSource; retry with mode: "remote_options", "auto", or "resolve_ids".`;
  }
  if (field.remote) {
    return source === 'definition'
      ? `Field "${field.name}" on definition "${definition.id}" declares remote key "${field.remote}", but no OptionSource is wired; inspect live values via ${definitionAdHocHint(definition.id)} instead of retrying field_lookup_values.`
      : `Field "${field.name}" declares remote key "${field.remote}", but no OptionSource is wired and value candidates are not supported; inspect sample values via view_inspect(include: ["data"]) or filter it directly instead of retrying field_lookup_values.`;
  }
  if (
    source === 'definition' &&
    valueCandidateField(definition, field.name, engine.kinds) !== null
  ) {
    return `Field "${field.name}" on definition "${definition.id}" does not declare static options or a remote optionSource; value_candidates requires a mounted view surface, or inspect live values via ${definitionAdHocHint(definition.id)}.`;
  }
  return plainFieldLookupHint(field.name, source, definition.id);
}
