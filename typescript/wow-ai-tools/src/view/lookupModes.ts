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
  definitionInForce,
  filterTypeOf,
  isMaskedColumn,
  isViewPanel,
  panelsOf,
  timeFilterOf,
  valueCandidateField,
} from '@ahoo-wang/wow-view-engine/spi';
import type {
  DashboardViewConfig,
  DashboardViewPanel,
  DataViewConfig,
  DataViewDefinition,
  FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import type {
  DashboardRuntime,
  OptionSource,
  ViewEngine,
  ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { collectDefinitionFields, currentPath } from './definitionFields.js';
import { panelTimeField } from './panelTimeField.js';
import { isSensitiveFieldDefinition } from './redact.js';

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

/** Returns `true` when `fieldName` is masked by definition-level `access.maskedColumns`. */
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

/**
 * Whether the field at `path`, or one it lies in, is withheld, also where only
 * the source names it (`DefinitionNarrowing.withheld`).
 */
export function isPathWithheld(
  definition: DataViewDefinition,
  path: string,
): boolean {
  const byPath = collectDefinitionFields(definition.fields);
  const segments = path.split('.');
  return segments.some((_segment, at) => {
    const here = segments.slice(0, at + 1).join('.');
    return (
      isSensitiveFieldDefinition(byPath.get(here), here) ||
      isMaskedFieldInDefinition(definition, here) ||
      definition.narrowing?.withheld?.includes(here) === true
    );
  });
}

/**
 * Whether the tools answer none of a field's values: it is sensitive or
 * masked by access policy, an entry field of a withheld array, or a search
 * field that targets any withheld field.
 */
export function isWithheldIn(
  definition: DataViewDefinition,
  field: FieldDefinition,
): boolean {
  if (
    isSensitiveFieldDefinition(field) ||
    isPathWithheld(definition, field.name)
  ) {
    return true;
  }
  const inside = field.name.slice(0, field.name.lastIndexOf('.') + 1);
  return (field.searchFields ?? []).some(name =>
    isPathWithheld(definition, `${inside}${name}`),
  );
}

const markedWithheld = new WeakMap<DataViewDefinition, boolean>();

/**
 * Whether the tools withhold any field of `definition`, also one its fields do
 * not list: a column its access policy masks, or a name its source withholds.
 */
export function withholdsAny(definition: DataViewDefinition): boolean {
  const known = markedWithheld.get(definition);
  if (known !== undefined) return known;
  const fields = new Map<string, FieldDefinition>();
  collectDefinitionFields(definition.fields, '', fields);
  const found =
    (definition.access?.maskedColumns?.length ?? 0) > 0 ||
    (definition.narrowing?.withheld?.length ?? 0) > 0 ||
    [...fields.values()].some(field => isWithheldIn(definition, field));
  markedWithheld.set(definition, found);
  return found;
}

/** The data definitions registered with `engine`, as they are in force. */
export function dataDefinitionsOf(engine: ViewEngine): DataViewDefinition[] {
  return [...engine.definitions.keys()]
    .map(id => definitionInForce(engine, id))
    .filter(definition => definition?.kind === 'data');
}

/** Whether any data definition registered with `engine` withholds a field. */
export function withholdsAnywhere(engine: ViewEngine): boolean {
  return dataDefinitionsOf(engine).some(withholdsAny);
}

/**
 * Whether the entities of `remote` are named by withheld fields alone: a
 * filter takes the remote of a field it is wired to and keeps it once the
 * wire is gone, so the remote is judged by the fields that name it.
 */
function isRemoteWithheld(remote: string, engine: ViewEngine): boolean {
  const named = dataDefinitionsOf(engine).flatMap(definition =>
    definition.fields
      .filter(field => field.remote === remote)
      .map(field => isWithheldIn(definition, field)),
  );
  return named.length > 0 && named.every(Boolean);
}

/** A wire of a dashboard filter to a panel field. */
export interface FilterWire {
  readonly panelId: string;
  /** Identifies the panel, its view source, and the bound field. */
  readonly key: string;
  readonly panel: DashboardViewPanel;
  readonly isRead: boolean;
  /** Why the target field is withheld; `null` when shown or unreadable. */
  readonly withheld: string | null;
  /** True for an implicit time filter wire awaiting panel resolution. */
  readonly isToCome?: boolean;
}

/** Resolves the `DataViewDefinition` of a dashboard view panel when known. */
export function resolvePanelDefinition(
  panel: DashboardViewPanel,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): DataViewDefinition | null {
  if (panel.owned !== undefined) {
    const def = definitionInForce(engine, panel.owned.definitionId);
    return def?.kind === 'data' ? def : null;
  }
  const applied = (runtime.getSnapshot().panels ?? []).find(
    entry => entry.id === panel.id,
  );
  if (
    applied &&
    isViewPanel(applied.panel) &&
    applied.panel.owned === undefined &&
    applied.panel.instanceId === panel.instanceId
  ) {
    const known = runtime.panelDefinition?.(panel.id) ?? null;
    if (known) return known;
  }
  if (typeof panel.instanceId === 'string') {
    for (const def of dataDefinitionsOf(engine)) {
      if (panel.instanceId.startsWith(`system:${def.id}:`)) return def;
    }
  }
  return null;
}

/** The definition a system view's id names (`system:<definition>:<view>`). */
function systemDefinitionOf(
  instanceId: string | undefined,
): string | undefined {
  const parts = instanceId?.split(':') ?? [];
  return parts.length === 3 && parts[0] === 'system' ? parts[1] : undefined;
}

const UNREAD_VIEW: ReadonlySet<string> = new Set([
  'dashboard.panel.failed',
  'dashboard.panel.view-unknown',
]);

/** Whether a panel's saved view reference is still awaiting resolution. */
export function awaitsPanelDefinition(
  panel: DashboardViewPanel,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): boolean {
  if (resolvePanelDefinition(panel, runtime, engine) !== null) return false;
  // Data the engine has no definition of yet may be registered later.
  const definitionId =
    panel.owned?.definitionId ?? systemDefinitionOf(panel.instanceId);
  if (definitionId !== undefined && !engine.definitions.has(definitionId)) {
    return true;
  }
  const snap = runtime.getSnapshot();
  const state = (snap.panels ?? []).find(entry => entry.id === panel.id);
  // A saved view that could not be opened, or whose data is not registered:
  // that data is not known, and may withhold what the panel is wired to.
  if (state?.issues.some(found => UNREAD_VIEW.has(found.code))) {
    return true;
  }
  if (!snap.resolving) return false;
  return !(
    state?.issues.some(found => found.code === 'dashboard.panel.unavailable') ??
    false
  );
}

/** Resolves all wires of filter `name` on `board`. */
export function wiresOf(
  name: string,
  board: DashboardViewConfig,
  definitionOf: (panel: DashboardViewPanel) => DataViewDefinition | null,
  timeOf: (
    panel: DashboardViewPanel,
    definition: DataViewDefinition | null,
  ) => FieldDefinition | null | undefined,
): readonly FilterWire[] {
  const filter = timeFilterOf(board);
  const isTime = filter?.name === name;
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
    // A wire the time filter is to get once the engine reads the panel's
    // view: its data is not known yet, or the field it is timed at is not
    // wired yet.
    const time = definition ? timeOf(panel, definition) : undefined;
    const awaited =
      !definition ||
      (time != null && filterTypeOf(time.kind) === filterTypeOf(filter?.kind));
    if (isTime && bound.length === 0 && awaited && !panel.ignoresTime) {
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
    }
    return bound.map(({ panelField }): FilterWire => {
      // The board may have read the field by the name it was declared by.
      const named = definition && currentPath(definition, panelField);
      const field = definition?.fields.find(each => each.name === named);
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

/** Why a filter is withheld by its own declaration regardless of wires. */
export function ownWithheldReason(
  field: FieldDefinition,
  engine: ViewEngine,
): string | null {
  if (isSensitiveFieldDefinition(field)) return 'is sensitive';
  return field.remote !== undefined && isRemoteWithheld(field.remote, engine)
    ? 'lists the entities of sensitive fields'
    : null;
}

/** Returns the draft and applied configs of `runtime` (deduplicated when identical). */
export function shownBoards(
  runtime: DashboardRuntime,
): readonly DashboardViewConfig[] {
  const { draft, applied } = runtime.getSnapshot();
  return draft === applied ? [draft] : [draft, applied];
}

function wiresShown(
  name: string,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): readonly (readonly FilterWire[])[] {
  const defOf = (panel: DashboardViewPanel) =>
    resolvePanelDefinition(panel, runtime, engine);
  const marked = withholdsAnywhere(engine);
  return shownBoards(runtime).map(board =>
    wiresOf(name, board, defOf, panelTimeField(runtime)).filter(
      wire =>
        !wire.isToCome ||
        marked ||
        awaitsPanelDefinition(wire.panel, runtime, engine),
    ),
  );
}

/**
 * Whether dashboard filter `name` is wired to a panel whose source leaves the
 * groups of few records out of its answers (`AnalysisCapability.hidesGroups`),
 * so that a list of the values it offers may lack some: by the definition the
 * board read, or by the one in force, whose descriptor may have come since.
 */
export function filterHidesGroups(
  name: string,
  runtime: DashboardRuntime,
  engine: ViewEngine,
): boolean {
  return wiresShown(name, runtime, engine)
    .flat()
    .some(({ panel }) => {
      const read = resolvePanelDefinition(panel, runtime, engine);
      const now = read && definitionInForce(engine, read.id);
      return [read, now].some(
        each => each?.kind === 'data' && each.analysis?.hidesGroups === true,
      );
    });
}

const UNREAD_WIRE = 'is wired to a panel field that cannot be read';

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

/**
 * Why the value a filter holds is hidden from the assistant, or `null`. A
 * filter's value is shown only while every wire can be read and none leads
 * to a withheld field, and an unwired filter only when no registered
 * definition withholds any field.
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
