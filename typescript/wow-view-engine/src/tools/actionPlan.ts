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

import type {
  ToolJsonObject,
  WowToolErrorCode,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordKey, TextResolver, TextWords } from '../model/index.js';
import type { RecordRow } from '../record/index.js';
import {
  actionState,
  choiceOf,
  moveInput,
  offeredAt,
  splitFor,
  type ActionInput,
  type RecordAction,
} from '../runtime/actions.js';
import type {
  RecordSurfaceBinding,
  ViewActionPolicy,
  ViewToolRegistry,
  WorkbenchActionDescriptor,
  WorkbenchActionPlace,
} from './types.js';
import {
  chooseOption,
  parsePlace,
  parseRowKeys,
  type ChosenOption,
} from './actionInput.js';
import {
  buildTextResolver,
  formatBoundedList,
  formatUnknownArg,
  resolveText,
} from './text.js';
import { resolveSurfaceOrError } from './wait.js';

const DEFAULT_MAX_BULK_COUNT = 20;

export interface RunActionDeps {
  readonly registry: ViewToolRegistry;
  readonly policy: ViewActionPolicy;
  readonly textWords?: TextWords;
  readonly now?: () => number;
}

export interface ResolvedActionPlan {
  readonly binding: RecordSurfaceBinding;
  readonly targetId: string;
  readonly runtimeId: string;
  readonly definitionId: string;
  readonly actionId: string;
  readonly label: string;
  readonly place: WorkbenchActionPlace;
  readonly tone: 'default' | 'danger';
  readonly hasForm: boolean;
  readonly resolvedRowKeys: readonly RecordKey[];
  readonly moveToLane?: string;
  /** A choice action's option: its field, its own value and its label. */
  readonly choice?: ChosenOption;
  /** What the action runs with, and `available` is asked with. */
  readonly input: ActionInput;
  readonly declaredAction?: RecordAction;
  readonly rowByKey: ReadonlyMap<RecordKey, RecordRow>;
}

export type PlanOutcome =
  | { readonly ok: true; readonly plan: ResolvedActionPlan }
  | {
      readonly ok: false;
      readonly code: WowToolErrorCode;
      readonly message: string;
      readonly hint?: string;
      readonly details?: Readonly<Record<string, unknown>>;
      readonly error?: ToolJsonObject;
    };

function isActionWhitelisted(
  policy: ViewActionPolicy,
  definitionId: string,
  actionId: string,
): boolean {
  return (
    policy.allowedActions.includes(`${definitionId}:${actionId}`) ||
    policy.allowedActions.includes(actionId)
  );
}

function collectLoadedRows(
  binding: RecordSurfaceBinding,
): Map<RecordKey, RecordRow> {
  const map = new Map<RecordKey, RecordRow>();
  const data = binding.runtime.getSnapshot().result?.data;
  if (data?.kind === 'record') {
    for (const row of data.view.rows) map.set(row.key, row);
    for (const lane of data.view.lanes ?? []) {
      for (const row of lane.rows) {
        if (!map.has(row.key)) map.set(row.key, row);
      }
    }
  }
  if (
    binding.detail?.openKey != null &&
    binding.detail.record &&
    !map.has(binding.detail.openKey)
  ) {
    map.set(binding.detail.openKey, {
      key: binding.detail.openKey,
      data: binding.detail.record,
    });
  }
  return map;
}

function findProviderDescriptor(
  binding: RecordSurfaceBinding,
  actionId: string,
  place: WorkbenchActionPlace,
  rowKeys: readonly RecordKey[],
  rowByKey: ReadonlyMap<RecordKey, RecordRow>,
): WorkbenchActionDescriptor | undefined {
  const provider = binding.actionProvider;
  if (!provider) return undefined;
  if (place === 'global')
    return provider.listGlobalActions?.().find(i => i.id === actionId);
  if (place === 'bulk')
    return provider.listBulkActions?.(rowKeys).find(i => i.id === actionId);
  const row = rowKeys[0] === undefined ? undefined : rowByKey.get(rowKeys[0]);
  return row
    ? provider.listRowActions?.(row.data, row.key).find(i => i.id === actionId)
    : undefined;
}

function listAvailableActionsAtPlace(
  binding: RecordSurfaceBinding,
  place: WorkbenchActionPlace,
  rowKeys: readonly RecordKey[],
  rowByKey: ReadonlyMap<RecordKey, RecordRow>,
  resolver: TextResolver,
): readonly { readonly id: string; readonly title: string }[] {
  const seen = new Map<string, string>();
  if (place !== 'global') {
    for (const item of offeredAt(binding.declaredActions, place)) {
      seen.set(item.id, resolveText(item.label, resolver));
    }
  }
  const provider = binding.actionProvider;
  const row = rowKeys[0] === undefined ? undefined : rowByKey.get(rowKeys[0]);
  const items = !provider
    ? []
    : place === 'global'
      ? (provider.listGlobalActions?.() ?? [])
      : place === 'bulk'
        ? (provider.listBulkActions?.(rowKeys) ?? [])
        : row
          ? (provider.listRowActions?.(row.data, row.key) ?? [])
          : [];
  for (const item of items) {
    if (!seen.has(item.id)) seen.set(item.id, item.label);
  }
  return [...seen.entries()].map(([id, title]) => ({ id, title }));
}

function evaluateDeclaredActionPlan(params: {
  readonly deps: RunActionDeps;
  readonly binding: RecordSurfaceBinding;
  readonly targetId: string;
  readonly definitionId: string;
  readonly actionId: string;
  readonly place: WorkbenchActionPlace;
  readonly resolvedRowKeys: readonly RecordKey[];
  readonly moveToLane?: string;
  readonly choice: unknown;
  readonly rowByKey: ReadonlyMap<RecordKey, RecordRow>;
  readonly resolver: TextResolver;
  readonly nowDate: Date;
}): PlanOutcome {
  const {
    deps,
    binding,
    actionId,
    place,
    resolvedRowKeys,
    moveToLane,
    rowByKey,
    resolver,
    nowDate,
  } = params;
  const declaredAction =
    place !== 'global'
      ? offeredAt(binding.declaredActions, place).find(i => i.id === actionId)
      : undefined;
  if (!declaredAction) {
    const atPlaceItems = listAvailableActionsAtPlace(
      binding,
      place,
      resolvedRowKeys,
      rowByKey,
      resolver,
    );
    const atPlaceFormatted = atPlaceItems.map(entry =>
      entry.title && entry.title !== entry.id
        ? `${entry.id} (${entry.title})`
        : entry.id,
    );
    const altPlaces = (['global', 'row', 'bulk', 'detail'] as const).filter(
      p =>
        p !== place &&
        ((p !== 'global' &&
          offeredAt(binding.declaredActions, p).some(i => i.id === actionId)) ||
          findProviderDescriptor(
            binding,
            actionId,
            p,
            resolvedRowKeys,
            rowByKey,
          ) !== undefined),
    );
    return {
      ok: false,
      code: 'not_found',
      message: `Action "${actionId}" was not found at place "${place}".`,
      hint:
        altPlaces.length > 0
          ? `Action "${actionId}" is offered at place ${altPlaces.map(p => `"${p}"`).join(' / ')}; retry with that place.`
          : atPlaceItems.length > 0
            ? `Available actions at place "${place}": ${formatBoundedList(atPlaceFormatted)}. Call view_inspect(include: ["actions"]) for full details.`
            : 'Call view_inspect(include: ["actions"]) to list available action IDs and their places.',
      ...(atPlaceItems.length > 0
        ? {
            details: {
              availableActions: atPlaceItems.map(item => item.id),
              availableActionDetails: atPlaceItems,
            },
          }
        : {}),
    };
  }
  const tone = declaredAction.tone ?? 'default';
  if (tone === 'danger' && deps.policy.allowDanger !== true) {
    return {
      ok: false,
      code: 'forbidden',
      message: `Danger action "${actionId}" is blocked by actionPolicy.`,
      hint: 'Destructive actions are disabled by actionPolicy.allowDanger; do not retry and ask the user to perform it manually.',
    };
  }
  if (declaredAction.moves !== undefined && moveToLane === undefined) {
    const laneField = binding.runtime.definition.fields.find(
      f => f.name === declaredAction.moves,
    );
    const laneOptions = laneField?.options?.map(opt => String(opt.value)) ?? [];
    return {
      ok: false,
      code: 'invalid_arguments',
      message: `Kanban move action "${actionId}" requires moveToLane for field "${declaredAction.moves}".`,
      hint:
        laneOptions.length > 0
          ? `Pass moveToLane as one of: ${formatBoundedList(laneOptions)}.`
          : `Pass moveToLane with the target lane value for field "${declaredAction.moves}".`,
    };
  }

  const chosenOutcome = chooseOption(declaredAction, params.choice, resolver);
  if (!chosenOutcome.ok) return chosenOutcome;
  const chosen = chosenOutcome.chosen;

  const input: ActionInput =
    declaredAction.moves !== undefined && moveToLane !== undefined
      ? moveInput(declaredAction, moveToLane)
      : chosen
        ? { [chosen.field]: chosen.value }
        : {};
  const hasForm =
    declaredAction.form !== undefined &&
    choiceOf(declaredAction) === null &&
    declaredAction.moves === undefined;

  if (resolvedRowKeys.length === 1) {
    const row = rowByKey.get(resolvedRowKeys[0]);
    if (!row) {
      return {
        ok: false,
        code: 'not_found',
        message: `Row "${String(resolvedRowKeys[0])}" is not currently loaded on screen.`,
        hint: 'Filter or paginate the view via view_query so the target row is loaded on screen, then retry.',
      };
    }
    const state = actionState(declaredAction, row, { now: nowDate, input });
    if (!state.available) {
      const disabledReason =
        state.reason === null
          ? `Action "${actionId}" is currently unavailable.`
          : resolveText(state.reason, resolver);
      return {
        ok: false,
        code: 'disabled',
        message: disabledReason,
        details: { disabledReason },
        hint: `Action is disabled (${disabledReason}). Inspect row eligibility via view_inspect(include: ["actions"], actionRowKeys: [...]); do not retry unchanged.`,
      };
    }
  } else {
    const split = splitFor(
      declaredAction,
      resolvedRowKeys,
      key => rowByKey.get(key),
      { now: nowDate, input },
    );
    if (split.able.length === 0) {
      const firstReason = split.refused[0]?.reason;
      return {
        ok: false,
        code: 'refused',
        message: firstReason
          ? resolveText(firstReason, resolver)
          : `No selected rows are eligible for action "${actionId}".`,
        hint: 'Inspect per-row eligibility via view_inspect(include: ["actions"], actionRowKeys: [...]) and pass only eligible rowKeys.',
      };
    }
  }

  return {
    ok: true,
    plan: {
      binding,
      targetId: params.targetId,
      runtimeId: binding.runtime.id,
      definitionId: params.definitionId,
      actionId,
      label: resolveText(declaredAction.label, resolver),
      place,
      tone,
      hasForm,
      resolvedRowKeys,
      ...(moveToLane !== undefined ? { moveToLane } : {}),
      ...(chosen !== undefined ? { choice: chosen } : {}),
      input,
      declaredAction,
      rowByKey,
    },
  };
}

/** Validates policy, resolves target rows, and prepares an executable plan for `view_run_action`. */
export function buildActionPlan(
  deps: RunActionDeps,
  args: Readonly<Record<string, unknown>>,
  nowDate: Date,
): PlanOutcome {
  if (!deps.policy.enabled) {
    return {
      ok: false,
      code: 'forbidden',
      message: 'Record action execution is disabled by actionPolicy.',
      hint: 'Action execution is disabled by host policy; do not retry and inform the user.',
    };
  }
  const actionId =
    typeof args.actionId === 'string' ? args.actionId.trim() : '';
  if (!actionId) {
    return {
      ok: false,
      code: 'invalid_arguments',
      message: 'view_run_action requires a non-empty actionId.',
      hint: 'Call view_inspect(include: ["actions"]) to list available action IDs, then pass actionId.',
    };
  }
  const targetIdArg =
    typeof args.targetId === 'string' ? args.targetId : undefined;
  const surface = resolveSurfaceOrError(deps.registry, targetIdArg, ['record']);
  if (!surface.ok) {
    const code: WowToolErrorCode =
      typeof surface.error.code === 'string' ? surface.error.code : 'not_found';
    const message =
      typeof surface.error.message === 'string'
        ? surface.error.message
        : 'Target record surface was not found.';
    return {
      ok: false,
      code,
      message,
      error: surface.error,
    };
  }
  const binding = surface.entry.binding as RecordSurfaceBinding;
  const snap = binding.runtime.getSnapshot();
  const definitionId = binding.runtime.definition.id;
  if (!isActionWhitelisted(deps.policy, definitionId, actionId)) {
    return {
      ok: false,
      code: 'forbidden',
      message: `Action "${actionId}" on "${definitionId}" is not whitelisted by actionPolicy.`,
      hint:
        deps.policy.allowedActions.length > 0
          ? `Do not retry non-whitelisted actions. Allowed actions: ${formatBoundedList(deps.policy.allowedActions)}.`
          : 'No actions are whitelisted by actionPolicy; do not retry and inform the user.',
    };
  }

  const rowByKey = collectLoadedRows(binding);
  const explicitKeys = parseRowKeys(args.rowKeys);
  const explicitPlace = parsePlace(args.place);
  if (args.place !== undefined && explicitPlace === undefined) {
    return {
      ok: false,
      code: 'invalid_arguments',
      message: `Invalid action place "${formatUnknownArg(args.place)}".`,
      hint: 'Set place to "global", "bulk", "row", or "detail" (or omit place to infer from rowKeys/selection).',
    };
  }
  const moveToLane =
    typeof args.moveToLane === 'string' ? args.moveToLane : undefined;

  const place: WorkbenchActionPlace =
    explicitPlace ??
    (explicitKeys && explicitKeys.length > 1
      ? 'bulk'
      : explicitKeys && explicitKeys.length === 1
        ? 'row'
        : snap.selection.length > 0
          ? 'bulk'
          : binding.detail?.openKey != null
            ? 'detail'
            : 'global');

  let resolvedRowKeys: readonly RecordKey[] = [];
  if (place === 'bulk') {
    resolvedRowKeys = explicitKeys ?? snap.selection;
  } else if (place === 'detail') {
    resolvedRowKeys =
      explicitKeys ??
      (binding.detail?.openKey != null ? [binding.detail.openKey] : []);
  } else if (place === 'row') {
    resolvedRowKeys = explicitKeys ?? [];
  }

  const maxBulk = deps.policy.maxBulkCount ?? DEFAULT_MAX_BULK_COUNT;
  if (resolvedRowKeys.length > maxBulk) {
    return {
      ok: false,
      code: 'forbidden',
      message: `Action targets ${resolvedRowKeys.length} rows, exceeding maxBulkCount (${maxBulk}).`,
      hint: `Split rowKeys into batches of at most ${maxBulk} rows.`,
    };
  }
  if (place !== 'global' && resolvedRowKeys.length === 0) {
    return {
      ok: false,
      code: 'invalid_arguments',
      message: `Action "${actionId}" at place "${place}" requires at least one target rowKey.`,
      hint: 'Pass rowKeys from view_inspect(include: ["data"]) (or select rows first); use place: "global" for toolbar actions without target rows.',
    };
  }

  const resolver: TextResolver = buildTextResolver(
    binding.textWords ?? deps.textWords,
    deps.registry.getHostContext().textWords,
    binding.engine,
  );
  const providerDesc = findProviderDescriptor(
    binding,
    actionId,
    place,
    resolvedRowKeys,
    rowByKey,
  );
  if (providerDesc) {
    if (providerDesc.tone === 'danger' && deps.policy.allowDanger !== true) {
      return {
        ok: false,
        code: 'forbidden',
        message: `Danger action "${actionId}" is blocked by actionPolicy.`,
        hint: 'Destructive actions are disabled by actionPolicy.allowDanger; do not retry and ask the user to perform it manually.',
      };
    }
    if (!providerDesc.available) {
      const disabledReason =
        providerDesc.disabledReason ??
        `Action "${actionId}" is currently unavailable.`;
      return {
        ok: false,
        code: 'disabled',
        message: disabledReason,
        details: { disabledReason },
        hint: `Action is disabled (${disabledReason}). Inspect action eligibility via view_inspect(include: ["actions"], actionRowKeys: [...]); do not retry unchanged.`,
      };
    }
    return {
      ok: true,
      plan: {
        binding,
        targetId: surface.entry.targetId,
        runtimeId: binding.runtime.id,
        definitionId,
        actionId,
        label: providerDesc.label,
        place,
        tone: providerDesc.tone,
        hasForm: providerDesc.hasForm,
        resolvedRowKeys,
        ...(moveToLane !== undefined ? { moveToLane } : {}),
        input: {},
        rowByKey,
      },
    };
  }

  return evaluateDeclaredActionPlan({
    deps,
    binding,
    targetId: surface.entry.targetId,
    definitionId,
    actionId,
    place,
    resolvedRowKeys,
    ...(moveToLane !== undefined ? { moveToLane } : {}),
    choice: args.choice,
    rowByKey,
    resolver,
    nowDate,
  });
}
