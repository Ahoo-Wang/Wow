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
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
} from 'react';
import type {
  AnalysisViewConfig,
  FilterNode,
  FilterTree,
  RecordViewConfig,
  ViewConfig,
  ViewKind,
} from '../../model/index.js';
import { drillFilter } from '../../analysis/index.js';
import {
  emptyFilter,
  isFilterGroup,
  isSimpleTree,
  nodeAt,
  type FilterPath,
  sameFilterTree,
  unwrapLoneGroup,
  updateAt,
} from '../../filter/index.js';
import type {
  AnyViewRuntime,
  ViewRuntime,
  SavedViewTarget,
  ViewEngine,
  ViewHandOver,
} from '../../runtime/index.js';
import {
  handedConditions,
  withHandedFilter,
} from '../../runtime/navigation.js';
import { listenerSet } from '../../runtime/listeners.js';
import {
  askedFilter,
  type FilterEditorController,
} from '../useFilterEditor.js';
import type { HeldView } from './heldView.js';

/**
 * Opens each new `handOver` once, through the leave guard:
 * a view a dashboard or an embed sent through the host's route.
 *
 * - One nobody saved (`unsaved`) — a follow-up on a group, a board's own
 *   analysis — opens as a view made from nothing does: unsaved, under its
 *   title until its first save, which is a create; held as `handed`, so the
 *   shell opens it with its editor folded. One of a kind the workbench does
 *   not draw is left alone.
 * - A saved one (`view`) is opened by its id (`open`), which is what makes
 *   it that view — listed, saved in place, routed by its id.
 *
 * A hand-over of another definition is left alone for both kinds, so two
 * workbenches sharing one history entry each open only their own.
 *
 * Either runs under the handed `scopeFilter` as its scope. The same object
 * again opens nothing — a host re-rendering with the route it already
 * followed must not open a second copy — so a host opens the same view
 * twice by handing a new object, or by handing none in between (Back to
 * the entry that holds it, after a switch that handed nothing).
 *
 * Opening is an effect, so StrictMode's rehearsal of the unmount closes the
 * view the first run opened (the workbench lets its held views go on the way
 * out); what was seen is forgotten with it, and the second run opens it
 * again.
 */
export function useHandOver(
  handOver: ViewHandOver | null | undefined,
  context: {
    engine: ViewEngine;
    definitionId: string;
    viewKinds: readonly ViewKind[];
    request(proceed: () => void): void;
    hold(view: HeldView): void;
    open(target: SavedViewTarget): void;
  },
): void {
  const {
    engine,
    definitionId,
    viewKinds: kinds,
    request,
    hold,
    open,
  } = context;
  const seen = useRef<ViewHandOver | null>(null);
  useEffect(
    () => () => {
      seen.current = null;
    },
    [],
  );
  useEffect(() => {
    // One the host stopped handing — or one meant for another definition — is
    // left alone and forgotten: the same object handed again later (or once
    // this workbench moves to that definition) is a new hand-over.
    if (!handOver || handOver.definitionId !== definitionId) {
      seen.current = null;
      return;
    }
    if (seen.current === handOver) return;
    seen.current = handOver;
    if (handOver.kind === 'view') {
      request(() => open(handOver));
      return;
    }
    if (!kinds.includes(handOver.config.kind)) return;
    request(() => {
      const made = engine.create(definitionId, {
        title: handOver.title,
        audience: 'personal',
        config: handOver.config,
        scopeFilter: handOver.scopeFilter,
      });
      hold({
        runtime: made,
        draft: made.getSnapshot().draft,
        origin: null,
        from: null,
        handed: true,
        ...(handOver.named ? { named: handOver.named } : {}),
        ...(handOver.from ? { dashboardOrigin: handOver.from } : {}),
      });
    });
  }, [handOver, kinds, request, engine, definitionId, hold, open]);
}

/**
 * A saved view handed over (`SavedViewTarget`), once it is open by its id:
 * what the reader set on the board goes onto its own conditions and runs —
 * so it opens 「已修改」, the conditions on 「正在显示」 each removable,
 * and 「还原」 takes them back off. They go onto what the view was saved
 * with, not onto whatever draft it had: the leave guard already asked
 * before that draft went.
 *
 * Answers the draft it was left with, once, until the reader touches it:
 * leaving an untouched hand-over asks nothing, as leaving an untouched view
 * made from nothing asks nothing. Once per hand-over and runtime: a runtime
 * opened again for the same hand-over (StrictMode's rehearsal closes the
 * first) takes the conditions again, since it opened on the saved view.
 *
 * Landing edits the runtime, which is an effect; what it left is read on
 * render, so the effect writes it into a store `useSyncExternalStore`
 * reads (`landingStore`) rather than calling `setState` from its body.
 */
export function useHandedConditions(
  handed: SavedViewTarget | null,
  runtime: AnyViewRuntime | null,
): ViewConfig | null {
  const landing = useState(landingStore)[0];
  // The server reads the same store: only the effect below writes it, so
  // it holds nothing on the server and on the first client frame alike.
  const landed = useSyncExternalStore(
    landing.subscribe,
    landing.get,
    landing.get,
  );
  useEffect(() => {
    if (!handed || !runtime) return;
    const last = landing.get();
    if (last?.target === handed && last.runtime === runtime) return;
    const snapshot = runtime.getSnapshot();
    const own = snapshot.saved?.config ?? snapshot.draft;
    if (own.kind !== 'dashboard' && handed.filter) {
      const merged = withHandedFilter(own, handed.filter);
      const data = runtime as ViewRuntime<
        RecordViewConfig | AnalysisViewConfig
      >;
      data.edit({ filter: merged.filter, filterMode: merged.filterMode });
      data.apply();
    }
    landing.set({
      target: handed,
      runtime,
      draft: runtime.getSnapshot().draft,
    });
  }, [handed, runtime, landing]);
  return landed && landed.target === handed && landed.runtime === runtime
    ? landed.draft
    : null;
}

/** What a hand-over left a runtime with: the draft, once it landed. */
interface Landed {
  target: SavedViewTarget;
  runtime: AnyViewRuntime;
  draft: ViewConfig;
}

/** The last landing, as a store the effect writes and React reads. */
function landingStore() {
  let landed: Landed | null = null;
  const listeners = listenerSet();
  return {
    get: (): Landed | null => landed,
    set(next: Landed): void {
      landed = next;
      listeners.emit();
    },
    subscribe: listeners.subscribe,
  };
}

/** What `useHandedRemoval` takes a handed condition off of. */
export interface HandedRemovalOptions {
  /** The saved view handed over, or `null` while none is on screen. */
  handed: SavedViewTarget | null;
  /** The runtime the editor edits. */
  runtime: AnyViewRuntime | null;
}

/**
 * The filter editor of a saved view handed over (`SavedViewTarget`), whose
 * ✕ on 「正在显示」 takes a condition the board handed it **off** rather
 * than blanking it. ✕ elsewhere clears a condition's value and
 * leaves its field in the editor for the next question — the reader put the
 * field there. A handed condition is no row the reader built: blanked, it
 * stayed behind as a field-without-a-value the saved view never had, so
 * taking every handed condition off still read 「已修改」 with 保存 offered
 * (walk of #1882). So one is removed outright, and once the tree is the
 * saved one again — the "all of" `drillFilter` wrapped an advanced tree in
 * included — the saved filter and its mode come back as they were, and the
 * view is clean.
 *
 * A handed condition is a child of the root "all of", where `drillFilter`
 * puts it: by itself, or in an "all of" of its own on a field another
 * condition is on (`isNest`), which goes with it. A group handed is the root
 * itself once nothing stands beside it (`shedOnApply`). One the saved view
 * holds as well is the view's own, and cleared as any other. What of the
 * view's own gave its place to a handed one comes back as that is taken off
 * (`gaveWay`): without it the view would show more than it was saved to
 * (#10626). The same controller otherwise: a ✕ on 「正在显示」 takes its own
 * condition out of the draft and of what is in force, each found by what it
 * says, and runs no edit still waiting (#9916).
 */
export function useHandedRemoval(
  filter: FilterEditorController,
  { handed, runtime }: HandedRemovalOptions,
): FilterEditorController {
  return useMemo(() => {
    const conditions = handedConditions(handed?.filter ?? null);
    if (!runtime || conditions.length === 0) return filter;
    const data = runtime as ViewRuntime<RecordViewConfig | AnalysisViewConfig>;
    const savedFilter = (): SavedFilter | null => {
      const { draft, saved } = runtime.getSnapshot();
      const own = saved?.config;
      return !own || own.kind === 'dashboard' || own.kind !== draft.kind
        ? null
        : own;
    };
    const isHanded = (node: FilterNode) =>
      conditions.some(condition => sameFilterTree(node, condition));
    /** The condition at `path` of `tree`, where it is one handed. */
    const handedAt = (
      tree: FilterTree,
      path: FilterPath,
      own: SavedFilter,
    ): FilterNode | null => {
      if (tree.op !== 'and')
        return path.length === 0 &&
          isHanded(tree) &&
          !sameFilterTree(tree, own.filter)
          ? tree
          : null;
      const node = path.length === 1 ? nodeAt(tree, path) : null;
      return node &&
        !heldBy(own.filter, node) &&
        (isHanded(node) || isNest(node, isHanded, own.filter))
        ? node
        : null;
    };
    /**
     * `tree` without `node`, found at `path` or by what it says, and with
     * what gave it its place; the same tree where it is not there.
     */
    const without = (
      tree: FilterTree,
      node: FilterNode,
      path: FilterPath,
      own: SavedFilter,
    ): FilterTree => {
      if (tree.op !== 'and')
        return sameFilterTree(tree, node) && !sameFilterTree(tree, own.filter)
          ? emptyFilter()
          : tree;
      const at = rootPathOf(tree, node, path);
      return at
        ? updateAt(tree, at, () => gaveWay(own.filter, conditions, node))
        : tree;
    };
    /**
     * The draft with a handed condition out, in the shape what is in force
     * has: the saved tree where both are its question again, the group
     * without its "all of" where what is in force has shed it, else as it is.
     */
    const draftWithout = (rest: FilterTree, own: SavedFilter) => {
      const { applied } = data.getSnapshot();
      if (
        backToSaved(rest, own.filter) &&
        sameFilterTree(applied.filter, own.filter)
      )
        return { filter: own.filter, filterMode: own.filterMode };
      return {
        filter: applied.filter.op === 'and' ? rest : unwrapLoneGroup(rest),
        ...modeOf(rest, own),
      };
    };
    return {
      ...filter,
      unset(paths: readonly FilterPath[]) {
        const own = savedFilter();
        const described = askedFilter(runtime.getSnapshot());
        // Read before anything is taken out: the paths are the badges'.
        const taken = paths.flatMap(path => {
          const node = own && described && handedAt(described, path, own);
          return node ? [{ path, node }] : [];
        });
        const others = paths.filter(
          path => !taken.some(each => each.path === path),
        );
        if (others.length > 0) filter.unset(others);
        if (!own || taken.length === 0) return;
        const { applied, draft } = data.getSnapshot();
        let inForce = applied.filter;
        let drafted = draft.filter;
        for (const { path, node } of taken) {
          drafted = without(drafted, node, path, own);
          inForce = without(inForce, node, path, own);
        }
        // Both the saved question again: the saved tree in both, clean.
        if (
          backToSaved(inForce, own.filter) &&
          backToSaved(drafted, own.filter)
        ) {
          data.edit({ filter: own.filter, filterMode: own.filterMode });
          if (!sameFilterTree(applied.filter, own.filter))
            data.apply({ filter: own.filter });
          return;
        }
        if (inForce === applied.filter) {
          if (drafted !== draft.filter) data.edit(draftWithout(drafted, own));
          return;
        }
        // Otherwise the removals as they are: the apply sheds the "all of"
        // from both trees or from neither (`shedOnApply`), by the draft.
        if (drafted !== draft.filter)
          data.edit({ filter: drafted, ...modeOf(drafted, own) });
        data.apply({ filter: inForce });
      },
      clearValue(path: FilterPath) {
        const own = savedFilter();
        const { draft } = data.getSnapshot();
        const node = own && handedAt(draft.filter, path, own);
        if (own && node)
          data.edit(draftWithout(without(draft.filter, node, path, own), own));
        else filter.clearValue(path);
      },
    };
  }, [filter, handed, runtime]);
}

/**
 * Where `node` stands among the conditions of `tree`'s root "all of": at
 * `path` where it is there still, else the first of them that says it. A
 * handed condition is only ever one of the root's, so a copy nested in a
 * group is never taken for it.
 */
function rootPathOf(
  tree: FilterTree,
  node: FilterNode,
  path: FilterPath,
): FilterPath | null {
  const there = path.length === 1 ? nodeAt(tree, path) : null;
  if (there && sameFilterTree(there, node)) return path;
  const index = tree.children.findIndex(child => sameFilterTree(child, node));
  return index < 0 ? null : [index];
}

/** The saved view's own conditions, and how its editor reads them. */
type SavedFilter = Pick<
  RecordViewConfig | AnalysisViewConfig,
  'filter' | 'filterMode'
>;

/** Whether a saved tree holds `node` among its root's own conditions. */
function heldBy(saved: FilterTree, node: FilterNode): boolean {
  return (
    isSimpleTree(saved) &&
    saved.children.some(child => sameFilterTree(child, node))
  );
}

/**
 * Whether `node` is the "all of" `drillFilter` put a handed condition in, or
 * a handed pair of bounds, beside another condition on its field: one of
 * nothing but handed conditions. A saved tree that is not simple may hold
 * such a group itself, or be one and stand whole in the root; that is the
 * view's own.
 */
function isNest(
  node: FilterNode,
  isHanded: (child: FilterNode) => boolean,
  saved: FilterTree,
): boolean {
  return (
    isFilterGroup(node) &&
    node.op === 'and' &&
    node.children.every(isHanded) &&
    (isSimpleTree(saved) ||
      ![saved, ...saved.children].some(own => sameFilterTree(own, node)))
  );
}

/**
 * The condition of the saved view that gave its place to `node`, one of the
 * `conditions` handed: a stretch of time that holds the whole of the one
 * handed (`drillFilter`), `null` for none. Read off the join itself, which
 * keeps every other condition of the view where it was.
 */
function gaveWay(
  saved: FilterTree,
  conditions: readonly FilterNode[],
  node: FilterNode,
): FilterNode | null {
  if (!isSimpleTree(saved)) return null;
  const { children } = drillFilter(saved, conditions);
  const at = children.findIndex(child => sameFilterTree(child, node));
  return saved.children[at] ?? null;
}

/**
 * The saved filter mode, where what is left of the draft is the saved tree
 * (alone or in the "all of" around it): the editor reads it as it was saved,
 * and nothing reads as changed once it is in force (#1882).
 */
function modeOf(
  rest: FilterTree,
  own: SavedFilter,
): { filterMode?: SavedFilter['filterMode'] } {
  return backToSaved(rest, own.filter) ? { filterMode: own.filterMode } : {};
}

/**
 * Whether what is left is the saved tree: the same, or the saved tree alone
 * in the "all of" `drillFilter` wrapped it in to add to it.
 */
function backToSaved(rest: FilterTree, saved: FilterTree): boolean {
  if (sameFilterTree(rest, saved)) return true;
  const [only] = rest.children;
  return (
    rest.op === 'and' &&
    rest.children.length === 1 &&
    only !== undefined &&
    sameFilterTree(only, saved)
  );
}
