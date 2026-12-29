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

import { useState, type ReactNode } from 'react';
import {
  isBlankLeafValue,
  isFilterLeaf,
  walkFilter,
  type FieldKindRegistry,
} from '../../filter/index.js';
import type { FieldDefinition, ViewConfig } from '../../model/index.js';
import type { WorkbenchController } from '../../react/index.js';

/** The kinds of view a data definition holds; a dashboard is a definition of its own. */
export type DataViewKind = 'record' | 'analysis';

/**
 * The view whose editor fold is being initialized or changed.
 */
export interface EditorFoldTarget {
  /** The saved view's id, or `null` while the view was never saved. */
  readonly instanceId: string | null;
  /** The kind of the open view. */
  readonly kind: DataViewKind;
}

/**
 * Context passed to `onEditorOpenChange` describing which view changed
 * and what triggered the change.
 */
export interface EditorOpenChangeDetail {
  /** The view whose fold changed. */
  readonly view: EditorFoldTarget;
  /**
   * `toggle` is the title bar's own fold; `way-out` is a button that opens
   * the editor from an empty result or from the status line.
   */
  readonly by: 'toggle' | 'way-out';
}

/** What moved the fold (`EditorOpenChangeDetail.by`). */
export type EditorOpenTrigger = EditorOpenChangeDetail['by'];

/** What the shell is told about the fold, and whom it tells when it moves. */
export interface EditorFoldProps {
  /** Controlled fold state; the shell holds its own when left out. */
  editorOpen?: boolean;
  /**
   * The fold a view opens on; the engine's own rule when left out
   * (`defaultEditorFallback`). A function answers for one view at a time, and
   * leaves the ones it says `undefined` about to that rule.
   */
  defaultEditorOpen?:
    boolean | ((view: EditorFoldTarget) => boolean | undefined);
  /** Told whenever the fold opens or closes, of which view and by what. */
  onEditorOpenChange?(open: boolean, detail: EditorOpenChangeDetail): void;
}

/**
 * The editor's fold, which belongs to one opening of one view.
 *
 * The state is tagged with the runtime it was made for rather than reset by
 * an effect: switching views re-reads the default in the same render that
 * shows the new view, so the band is never briefly the previous view's.
 */
export function useEditorFold({
  controlled,
  hostDefault,
  fallback,
  runtime,
  saved,
  onChange,
}: {
  controlled: boolean | undefined;
  /**
   * The host's word on how a view opens. A function is asked again each
   * render, so that a switch reads the one in force — and not at all while
   * the host holds the fold or the reader has set it, when nothing is left
   * for it to decide.
   */
  hostDefault: EditorFoldProps['defaultEditorOpen'];
  /** How a view the host has no word on opens. */
  fallback: boolean;
  runtime: { readonly id: string; readonly kind: ViewConfig['kind'] } | null;
  /** `null` for a view never saved, `undefined` while none is open. */
  saved: { readonly id: string } | null | undefined;
  onChange: EditorFoldProps['onEditorOpenChange'];
}): { open: boolean; set(open: boolean, by: EditorOpenTrigger): void } {
  const [held, setHeld] = useState<HeldFold | null>(null);
  // A fold set before the host took over is dropped as it does, during the
  // render, or it would come back once the host lets go of the fold.
  if (controlled !== undefined && held !== null) setHeld(null);
  const runtimeId = runtime?.id ?? null;
  // The view the host is asked about, and told about when its fold moves.
  const view: EditorFoldTarget | null =
    runtime !== null &&
    (runtime.kind === 'record' || runtime.kind === 'analysis') &&
    saved !== undefined
      ? { instanceId: saved?.id ?? null, kind: runtime.kind }
      : null;
  const mine = held !== null && held.id === runtimeId;
  const asked =
    controlled !== undefined || mine
      ? undefined
      : typeof hostDefault === 'function'
        ? view !== null
          ? hostDefault(view)
          : undefined
        : hostDefault;
  const open = controlled ?? (mine ? held.open : (asked ?? fallback));
  return {
    open,
    set(next, by) {
      // A way out pressed over an open editor changes nothing, so there is
      // nothing to tell; and a fold the host holds is not also kept here,
      // where it would come back once the host lets go of it.
      if (next === open) return;
      if (controlled === undefined) setHeld({ id: runtimeId, open: next });
      if (view !== null) onChange?.(next, { view, by });
    },
  };
}

/**
 * The same fold as one kind's parts reach it, above the shell, so that a way
 * out of their own (an empty result's, an error's) can open it. In a
 * workbench it is the workbench's fold, handed in as `controlled`; parts
 * drawn without one (a dashboard's new analysis) hold it here.
 *
 * Held here, it is tagged with the runtime it was set for and handed
 * straight back to the shell, so switching views falls back to the shell's
 * default exactly as it does when the shell alone holds it. The shell passes
 * on which view it was and by what; a press without its word is the parts'
 * own way out. As in `useEditorFold`, a press that moves nothing says
 * nothing.
 */
export function useLiftedEditorFold({
  controlled,
  runtimeId,
  view,
  onChange,
}: {
  controlled: boolean | undefined;
  runtimeId: string | null;
  view: EditorFoldTarget;
  onChange: EditorFoldProps['onEditorOpenChange'];
}): {
  /** `undefined` leaves the fold to the shell. */
  open: boolean | undefined;
  set(open: boolean, detail?: EditorOpenChangeDetail): void;
} {
  const [held, setHeld] = useState<HeldFold | null>(null);
  // Dropped once the fold is handed in, as in `useEditorFold`.
  if (controlled !== undefined && held !== null) setHeld(null);
  const open = controlled ?? (held?.id === runtimeId ? held.open : undefined);
  return {
    open,
    set(next, detail = { view, by: 'way-out' }) {
      if (next === open) return;
      if (controlled === undefined) setHeld({ id: runtimeId, open: next });
      onChange?.(next, detail);
    },
  };
}

/** A fold somebody set, and the runtime it was set for. */
interface HeldFold {
  id: string | null;
  open: boolean;
}

/**
 * How a view opens where neither the host nor the reader has said: the one
 * rule the workbench and a shell drawn on its own both read.
 *
 * A new view opens with its editor out, since there is nothing in it yet —
 * but not one opened from another's group, nor one a host handed over (a
 * dashboard's follow-up, D22 H): its conditions are what it was opened with,
 * the applied bar says them, and an editor unfolded over them says them twice
 * more (2026-09-23 audit). A saved one opens folded, because its author
 * already decided, unless the author left a condition blank for the reader
 * (`leftBlank`).
 */
export function defaultEditorFallback(
  state: WorkbenchController['state'],
  fields: readonly FieldDefinition[],
  kinds: FieldKindRegistry | undefined,
  held: WorkbenchController['held'],
): boolean {
  if (state?.saved) return leftBlank(state.saved.config, fields, kinds);
  return state?.saved === null && !held?.origin && !held?.handed;
}

/**
 * Whether a saved view was left with a condition for its reader to fill in:
 * a leaf anywhere in its tree that `isBlankLeafValue` reads as blank. Its
 * editor opens out (#6297). A saved view folds because its author already
 * decided, and an author who left a condition without a value decided the
 * reader says what it compares to — folded, the condition is nowhere on
 * screen, since a blank one is neither in the query nor in the applied bar.
 *
 * It reads the saved baseline, not the draft, so filling the condition in
 * does not fold the editor under the reader's hands. A config without a tree
 * (a dashboard's) and a registry that is not there yet leave nothing blank.
 */
export function leftBlank(
  config: ViewConfig,
  fields: readonly FieldDefinition[],
  kinds: FieldKindRegistry | undefined,
): boolean {
  if (kinds === undefined || !('filter' in config)) return false;
  for (const { node } of walkFilter(config.filter)) {
    if (!isFilterLeaf(node)) continue;
    const field = fields.find(candidate => candidate.name === node.field);
    const kind = field && kinds.get(field.kind);
    if (
      field &&
      kind &&
      isBlankLeafValue(node.value, node.operator, field, kind, kinds)
    )
      return true;
  }
  return false;
}

/**
 * Whether a slot was given something that will draw.
 *
 * A workbench fills a slot with `condition && <Thing/>`, so an unfilled one
 * arrives as `false` rather than as nothing at all — and a block that
 * counted it as content would be the empty card the layout rule forbids.
 */
export function filled(slot: ReactNode): boolean {
  return slot !== null && slot !== undefined && slot !== false;
}
