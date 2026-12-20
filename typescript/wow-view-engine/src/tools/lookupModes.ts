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
  bindingsOf,
  isViewPanel,
  panelsOf,
  timeFilterOf,
} from '../dashboard/index.js';
import { rehearsalOf } from '../runtime/index.js';
import {
  isMaskedColumn,
  type DashboardViewConfig,
  type DashboardViewPanel,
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
import { collectDefinitionFields } from './definitionFields.js';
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

const marked = new WeakMap<DataViewDefinition, boolean>();

/** Whether the tools withhold any field of `definition`. */
export function withholdsAny(definition: DataViewDefinition): boolean {
  const known = marked.get(definition);
  if (known !== undefined) return known;
  const fields = new Map<string, FieldDefinition>();
  collectDefinitionFields(definition.fields, '', fields);
  const found = [...fields.values()].some(field =>
    isWithheldIn(definition, field),
  );
  marked.set(definition, found);
  return found;
}

/** Whether any definition registered with `engine` withholds a field. */
export function withholdsAnywhere(engine: ViewEngine): boolean {
  return [...engine.definitions.values()].some(
    definition => definition.kind === 'data' && withholdsAny(definition),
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

/** A wire of a board's filter: to a field, in the view a panel shows there. */
export interface FilterWire {
  readonly panelId: string;
  /** The panel, its view and the field: another view's is another wire. */
  readonly key: string;
  readonly panel: DashboardViewPanel;
  readonly isRead: boolean;
  /** Why the field it leads to is withheld; `null` for one shown or not read. */
  readonly withheld: string | null;
  /**
   * Whether the board makes the wire itself once the panel's view is known
   * (`withTimeBindings`): nothing of it is stored, or says to what field.
   */
  readonly isToCome?: boolean;
}

/** The wires of the filter `name` on `board`, whose views `definitionOf` says. */
export function wiresOf(
  name: string,
  board: DashboardViewConfig,
  definitionOf: (panel: DashboardViewPanel) => DataViewDefinition | null,
): readonly FilterWire[] {
  const isTime = timeFilterOf(board)?.name === name;
  return panelsOf(board).flatMap(panel => {
    if (!isViewPanel(panel)) return [];
    const definition = definitionOf(panel);
    const bound = bindingsOf(panel).filter(
      binding => binding.dashboardField === name,
    );
    const keyOf = (panelField: string | null) =>
      JSON.stringify([
        panel.id,
        panel.owned?.definitionId,
        panel.instanceId,
        panelField,
      ]);
    if (isTime && bound.length === 0 && !definition && !panel.ignoresTime)
      return [
        {
          panelId: panel.id,
          key: keyOf(null),
          panel,
          isRead: false,
          withheld: null,
          isToCome: true,
        },
      ];
    return bound.map(({ panelField }): FilterWire => {
      const field = definition?.fields.find(each => each.name === panelField);
      return {
        panelId: panel.id,
        key: keyOf(panelField),
        panel,
        isRead: field !== undefined,
        withheld:
          definition && field ? withheldFieldReason(definition, field) : null,
      };
    });
  });
}

function withheldFieldReason(
  definition: DataViewDefinition,
  field: FieldDefinition,
): string | null {
  if (isSensitiveFieldDefinition(field)) return 'is wired to a sensitive field';
  return isWithheldIn(definition, field)
    ? 'is wired to a field masked by access policy'
    : null;
}

/** Why a filter is withheld by what it says of itself, whatever its wires. */
export function ownWithheldReason(
  field: FieldDefinition,
  engine: ViewEngine,
): string | null {
  if (isSensitiveFieldDefinition(field)) return 'is sensitive';
  return field.remote !== undefined && isRemoteWithheld(field.remote, engine)
    ? 'lists the entities of sensitive fields'
    : null;
}

/**
 * The boards of `runtime` whose wires say what a filter's value is, its draft
 * and what is applied: the same unless the stored board cannot be applied.
 */
export function shownBoards(
  runtime: DashboardRuntime,
): readonly DashboardViewConfig[] {
  const { draft, applied } = runtime.getSnapshot();
  return draft === applied ? [draft] : [draft, applied];
}

/** The wires of a filter on each board of `runtime`, as far as they are known. */
function wiresShown(
  name: string,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): readonly (readonly FilterWire[])[] {
  const board = rehearsalOf(runtime);
  return shownBoards(runtime).map(shown =>
    wiresOf(name, shown, panel => board.definitionOf(panel)).filter(
      wire =>
        !wire.isToCome ||
        withholdsAnywhere(engine) ||
        board.awaitsDefinition(wire.panel),
    ),
  );
}

/**
 * Why a dashboard filter's values are withheld from a lookup, or `null`. A
 * filter lists the values of the panels' fields it is wired to, so one wired
 * to a sensitive or access-masked field is withheld as that field is. A list
 * of its own — its options, its remote — stands for the wired fields' values
 * too, so it is withheld while a wire of it cannot be read.
 */
export function withheldFilterReason(
  field: FieldDefinition,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): string | null {
  const wires = wiresShown(field.name, runtime, engine).flat();
  return (
    ownWithheldReason(field, engine) ??
    wires.find(wire => wire.withheld !== null)?.withheld ??
    ((field.remote !== undefined || field.options !== undefined) &&
    wires.some(wire => !wire.isRead)
      ? UNREAD_WIRE
      : null)
  );
}

const UNREAD_WIRE = 'is wired to a panel field that cannot be read';

/**
 * Why the value a filter holds is not shown, or `null`. Nothing of the filter
 * says what its value is but the fields it is wired to: it is shown only while
 * every wire can be read and none leads to a withheld field, and one with no
 * wire only where no definition withholds any field.
 */
export function hiddenFilterReason(
  field: FieldDefinition,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): string | null {
  const reason = withheldFilterReason(field, runtime, engine);
  if (reason !== null) return reason;
  const boards = wiresShown(field.name, runtime, engine);
  if (boards.flat().some(wire => !wire.isRead)) return UNREAD_WIRE;
  return boards.some(wires => wires.length === 0) && withholdsAnywhere(engine)
    ? 'is wired to no panel'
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
