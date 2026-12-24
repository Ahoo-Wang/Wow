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

import { useCallback, useEffect, useMemo, useState } from 'react';
import { sameJson, type ViewConfig } from '../../model/index.js';
import type {
  AnyViewRuntime,
  ViewEngine,
  ViewRuntimeState,
} from '../../runtime/index.js';
import { lookedOnly, untouchedSince } from '../../runtime/navigation.js';
import { instanceAbilities, mayCreate } from '../../runtime/permissions.js';
import type { ViewPermissions } from '../../store/ViewStore.js';
import { useBoundedPermissions } from '../rolePresetContext.js';
import type { SaveCommands } from '../useSaveCommands.js';
import { useViewRuntime } from '../useViewRuntime.js';
import { blocksNewIntent } from '../writes.js';
import { hasIdOrigin, heldChain, type HeldView } from './heldView.js';
import { useScopedLeaveGuard, type LeaveGuard } from './leaveGuard.js';
import { abandonOwnAll, useLettingGo } from './ownOutcomes.js';

/** What the workbench's whole-chain leave guard reads. */
export interface WorkbenchLeaveInput {
  engine: ViewEngine;
  /** The view on top, held or opened by id. */
  runtime: AnyViewRuntime | null;
  /** The open view's state, under its current name. */
  state: ViewRuntimeState<ViewConfig> | null;
  /** The held chain, or `null` when a view opened by id is on top. */
  held: HeldView | null;
  /** The runtime opened by id, when one is open (top or chain origin). */
  byIdRuntime: AnyViewRuntime | null;
  /** The draft a handed saved view landed on, while untouched. */
  handedDraft: ViewConfig | null;
  commands: SaveCommands;
  /** Request ids of writes left by the workbench's own commands. */
  sent: ReadonlySet<string>;
  guardUnload?: boolean;
}

/** The leave guard and the scoped ways through it. */
export interface WorkbenchLeave {
  leave: LeaveGuard;
  /** Leaves the whole chain, letting go of answered own writes first. */
  request(next: () => void): void;
  /** Leaves through the host's route without pre-settling answered writes. */
  requestOff(next: () => void): void;
  /** Leaves only the top held view (`back()`), keeping anything underneath. */
  requestTop(next: () => void): void;
  /** Leaves the views underneath a held view that was just saved (`onSaved`). */
  requestUnderneath(next: () => void): void;
}

/** Whether a held view has edits beyond its opening draft or an unknown write. */
function heldCostly(view: HeldView): boolean {
  const snap = view.runtime.getSnapshot();
  return !sameJson(snap.draft, view.draft) || blocksNewIntent(snap.write);
}

/** Whether the view opened by id has edits worth asking about or an unknown write. */
function byIdCostly(
  permissionsOf: (definitionId: string) => ViewPermissions,
  runtime: AnyViewRuntime | null,
  state: ViewRuntimeState<ViewConfig> | null,
  handedDraft: ViewConfig | null,
): boolean {
  if (!runtime || !state) return false;
  if (blocksNewIntent(state.write)) return true;
  if (!state.dirty || untouchedSince(state.draft, handedDraft)) return false;
  const permissions = permissionsOf(runtime.definition.id);
  const canSave = state.saved
    ? instanceAbilities(state.saved, permissions).save === true
    : mayCreate(permissions, state.scope);
  return canSave || !lookedOnly(state, runtime.definition);
}

/**
 * Re-renders while any runtime in `runtimes` notifies, so an `unknown` write
 * or edit on an intermediate held view underneath keeps the guard current.
 */
function useSubscribeMany(runtimes: readonly AnyViewRuntime[]): void {
  const [, setTick] = useState(0);
  useEffect(() => {
    if (runtimes.length === 0) return;
    const bump = () => setTick(count => count + 1);
    const unsubscribes = runtimes.map(item => item.subscribe(bump));
    return () => {
      for (const unsubscribe of unsubscribes) unsubscribe();
    };
  }, [runtimes]);
}

/**
 * Leave protection for a workbench and its held-view chain.
 *
 * Every way out — switching views, creating one, a host push or hand-over,
 * saving an opened view, or closing the tab — judges the whole chain (the
 * held view, every `held.from`, and the origin opened by id) and settles all
 * of their own writes on confirm. Only `back()` judges and settles the top
 * view alone.
 */
export function useWorkbenchLeave({
  engine,
  runtime,
  state,
  held,
  byIdRuntime,
  handedDraft,
  commands,
  sent,
  guardUnload,
}: WorkbenchLeaveInput): WorkbenchLeave {
  const permissionsOf = useBoundedPermissions(engine);
  const byIdState = useViewRuntime(byIdRuntime);
  const underHeld = useMemo(() => heldChain(held?.from ?? null), [held]);
  const underRuntimes = useMemo(
    () => underHeld.map(view => view.runtime),
    [underHeld],
  );
  useSubscribeMany(underRuntimes);

  const idOrigin = held !== null && hasIdOrigin(held) ? byIdRuntime : null;
  const allRuntimes = useMemo<readonly (AnyViewRuntime | null)[]>(
    () =>
      held
        ? [
            ...heldChain(held).map(view => view.runtime),
            ...(idOrigin ? [idOrigin] : []),
          ]
        : [runtime],
    [held, idOrigin, runtime],
  );

  // Top view: a held view compares against its opening draft; a by-id view
  // respects untouched hand-overs and look-ups on views the reader cannot save.
  const topBlocking = held
    ? state !== null &&
      (!sameJson(state.draft, held.draft) || blocksNewIntent(state.write))
    : byIdCostly(permissionsOf, byIdRuntime, byIdState, handedDraft);

  // Views underneath `held`: every ancestor held view plus the by-id origin.
  const underneathBlocking =
    held !== null &&
    (underHeld.some(heldCostly) ||
      (idOrigin !== null &&
        byIdCostly(permissionsOf, idOrigin, byIdState, handedDraft)));

  const blocking = topBlocking || underneathBlocking;
  const abandonAll = useCallback(
    () => abandonOwnAll(allRuntimes, sent, commands),
    [allRuntimes, sent, commands],
  );
  const abandonTop = useCallback(
    () => abandonOwnAll([runtime], sent, commands),
    [runtime, sent, commands],
  );

  const { leave, requestScoped } = useScopedLeaveGuard(blocking, {
    onLeave: abandonAll,
    guardUnload,
    ...(state?.saved &&
      !held &&
      commands.can.save &&
      commands.state.audience === 'personal' &&
      !commands.state.hasErrors &&
      state.write === null && { save: commands.save }),
  });

  const { request: requestOff } = leave;
  const topRuntimes = useMemo<readonly (AnyViewRuntime | null)[]>(
    () => [runtime],
    [runtime],
  );
  const requestTopOff = useCallback(
    (next: () => void) => requestScoped(topBlocking, abandonTop, next),
    [requestScoped, topBlocking, abandonTop],
  );
  const requestUnderneathOff = useCallback(
    (next: () => void) => requestScoped(underneathBlocking, abandonAll, next),
    [requestScoped, underneathBlocking, abandonAll],
  );
  const request = useLettingGo({
    requestOff,
    engine,
    runtimes: allRuntimes,
    commands,
    sent,
  });
  const requestTop = useLettingGo({
    requestOff: requestTopOff,
    engine,
    runtimes: topRuntimes,
    commands,
    sent,
  });
  const requestUnderneath = useLettingGo({
    requestOff: requestUnderneathOff,
    engine,
    runtimes: allRuntimes,
    commands,
    sent,
  });

  return { leave, request, requestOff, requestTop, requestUnderneath };
}
