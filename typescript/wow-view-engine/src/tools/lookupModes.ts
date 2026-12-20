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
import type { ViewToolRegistry } from './types.js';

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

/** The wires of the filter `name`, each by its panel and the field it names. */
function wiresOf(name: string, runtime: DashboardRuntime) {
  return runtime.getSnapshot().applied.panels.flatMap(panel =>
    panel.kind === 'view'
      ? panel.bindings
          .filter(binding => binding.dashboardField === name)
          .map(({ panelField }) => ({
            panelId: panel.id,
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

/** The panels whose fields withhold a filter: withheld, or not to be read. */
export function withheldWires(
  name: string,
  runtime: DashboardRuntime,
): readonly string[] {
  return wiresOf(name, runtime)
    .filter(({ panelId, panelField }) => {
      const definition = runtime.panelDefinition(panelId);
      const field = definition?.fields.find(entry => entry.name === panelField);
      return !definition || !field || isWithheldIn(definition, field);
    })
    .map(wire => wire.panelId);
}

/** What of a board was seen withheld since a tool first knew of it. */
export interface SeenWithheld {
  /** Its filters, by name. */
  readonly filters: Set<string>;
  /** The panels' fields such a filter was wired to, by panel. */
  readonly fields: Map<string, Set<string>>;
}

const seenWithheld = new WeakMap<DashboardRuntime, SeenWithheld>();

/** The same by saved board, for one closed and opened again. */
const seenOnSaved = new WeakMap<ViewEngine, Map<string, SeenWithheld>>();

function savedMarks(engine: ViewEngine): Map<string, SeenWithheld> {
  const held = seenOnSaved.get(engine);
  if (held) return held;
  const made = new Map<string, SeenWithheld>();
  seenOnSaved.set(engine, made);
  return made;
}

/**
 * What of `runtime` is or was withheld. A filter keeps its value, its default
 * and its options when a wire is taken off it, so one seen withheld stays so
 * while the application is open, whoever rewires it; so does one that lost a
 * wire before it could be read. A panel not in front keeps the scope it last
 * ran under, so the fields such a filter was wired to on it stay too. A board
 * first known after its wire was taken off is judged by the wires it has.
 */
export function everWithheld(
  runtime: DashboardRuntime,
  engine: ViewEngine,
): SeenWithheld {
  const known = seenWithheld.get(runtime);
  if (known) return known;
  const saved = savedMarks(engine);
  const savedId = () => runtime.getSnapshot().saved?.id;
  const seen: SeenWithheld = saved.get(savedId() ?? '') ?? {
    filters: new Set(),
    fields: new Map(),
  };
  const open = new Map<string, readonly string[]>();
  const note = () => {
    for (const field of runtime.fields) {
      const { name } = field;
      const left = new Set(wiresOf(name, runtime).map(wire => wire.key));
      if (
        open.get(name)?.some(key => !left.has(key)) ||
        withheldNow(field, runtime, engine)
      )
        seen.filters.add(name);
      open.set(
        name,
        wiresOf(name, runtime)
          .filter(wire => !wire.isRead)
          .map(wire => wire.key),
      );
    }
    for (const name of seen.filters)
      for (const { panelId, panelField } of wiresOf(name, runtime)) {
        const fields = seen.fields.get(panelId) ?? new Set();
        seen.fields.set(panelId, fields.add(panelField));
      }
    const id = savedId();
    if (id !== undefined && seen.filters.size > 0) saved.set(id, seen);
  };
  seenWithheld.set(runtime, seen);
  note();
  // Read by every change of the board, not by the next call of a tool: the
  // wire may be gone by then.
  runtime.subscribe(note);
  return seen;
}

/** Marks the board saved as `toId` as the one it is a copy of. */
export function copyWithheld(
  engine: ViewEngine,
  from: DashboardRuntime | string,
  toId: string,
): void {
  const seen =
    typeof from === 'string'
      ? savedMarks(engine).get(from)
      : everWithheld(from, engine);
  if (seen)
    savedMarks(engine).set(toId, {
      filters: new Set(seen.filters),
      fields: new Map(
        [...seen.fields].map(([panel, fields]) => [panel, new Set(fields)]),
      ),
    });
}

const watched = new WeakSet<ViewToolRegistry>();

/** Knows each board from the moment it is registered, not from the first call. */
export function watchBoards(registry: ViewToolRegistry): void {
  if (watched.has(registry)) return;
  watched.add(registry);
  const note = () => {
    for (const { binding } of registry.getSnapshot().surfaces)
      if (binding.kind === 'dashboard')
        everWithheld(binding.runtime, binding.engine);
  };
  note();
  registry.subscribe(note);
}

/**
 * Why a dashboard filter's values are withheld from a lookup, or `null`. A
 * filter lists the values of the panels' fields it is wired to, so one wired
 * to a sensitive or access-masked field is withheld as that field is, and
 * stays so once the wire is gone (`everWithheld`). A list of its own — its
 * options, its remote — stands for the wired fields' values too, so it is
 * withheld while a wire of it cannot be read.
 */
export function withheldFilterReason(
  field: FieldDefinition,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): string | null {
  const seen = everWithheld(runtime, engine);
  const now = withheldNow(field, runtime, engine);
  if (now !== null) return now;
  if (seen.filters.has(field.name)) return 'was wired to a withheld field';
  return (field.remote !== undefined || field.options !== undefined) &&
    wiresOf(field.name, runtime).some(wire => !wire.isRead)
    ? 'is wired to a panel field that cannot be read'
    : null;
}

/**
 * Why the value a filter holds is not shown, or `null`. Nothing of the filter
 * says what its value is but the fields it is wired to: it is shown only while
 * it has a wire, every wire can be read, and none leads, or led, to a withheld
 * field.
 */
export function hiddenFilterReason(
  field: FieldDefinition,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): string | null {
  const reason = withheldFilterReason(field, runtime, engine);
  if (reason !== null) return reason;
  const wires = wiresOf(field.name, runtime);
  if (wires.length === 0) return 'is wired to no panel';
  return wires.every(wire => wire.isRead)
    ? null
    : 'is wired to a panel field that cannot be read';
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
