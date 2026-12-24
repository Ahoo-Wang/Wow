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
  FieldDefinition,
  FilterLeaf,
  FilterNode,
  FilterTree,
} from '../model/index.js';
import { FilterOperators } from '../model/index.js';
import { withoutBlankLeaves } from './compile.js';
import type { FieldKindRegistry } from './fieldKind.js';
import {
  composedSidesOf,
  isFilterGroup,
  isFilterLeaf,
  isNegation,
  markComposedSides,
  sameFilterTree,
} from './tree.js';

/**
 * The search a view keeps on hand: the text of the search condition on the
 * tree's root, which is where a search box reads and writes it.
 *
 * One condition, on the root: a search box is one box, and a search nested
 * in a group is a condition somebody composed in the editor — the box
 * neither reads it as its own nor overwrites it. `''` when there is none.
 * @experimental
 */
export function rootSearch(tree: FilterTree, field: string): string {
  if (tree.op !== FilterOperators.AND) return '';
  const leaf = tree.children.find(
    (node): node is FilterLeaf => isFilterLeaf(node) && node.field === field,
  );
  return leaf && typeof leaf.value === 'string' ? leaf.value : '';
}

/**
 * The tree with its root search set to `text`: the condition's value
 * replaced where it is, added at the end where there was none, and taken
 * out when the text is blank — an empty search is no condition, and a pill
 * left behind for it would be one the reader never added.
 *
 * A root that is not an `and` — an advanced tree whose top is an `or` —
 * keeps its meaning: it becomes the first child of a new `and`, next to the
 * search, so the search narrows it rather than joining its alternatives.
 *
 * Blank text changes the tree only by the search it takes out. With no
 * search on the root there is nothing to take out, and the tree comes back
 * as it was: an `or` root gains no wrapper admission never saw, which would
 * run a tree admitted at the depth budget one level deeper than that. When
 * the search leaves a root `and` holding one group that is not an `and`,
 * the wrapper typing put there goes with it (`withoutRootSearch`), so an
 * `or` searched and cleared is the `or` again.
 *
 * The cost: a tree cannot say who built that `and`. One built by hand around
 * an `or` — `{ and: [or] }`, saved that way — comes back from this function
 * as the bare `or`: the same question, one level shallower. The search box
 * does not pay it, because it does not clear a search through this
 * function (below).
 *
 * A negation (`nor` over one condition) left alone under the root `and` is
 * the same question from the other side: `{ and: [not x] }` may have been a
 * simple tree with one negated condition, or a root `not x` that typing
 * wrapped. Keeping the `and` favours the common start, the simple-mode
 * reader with one negated condition, whose tree stays simple
 * (`isSimpleTree`; a root that negates itself has no simple reading and no
 * pill). Its cost is a root `not x` searched and cleared, which comes back
 * as `{ and: [not x] }`: the same filter, shown in simple mode. Unwrapping
 * the `or` favours the other start, the advanced tree an `or` root began
 * as. Neither choice changes what the filter matches.
 *
 * This answers for one tree. The search box holds two, the draft and the
 * filter in force: it takes the search leaf out of each (`withoutSearchLeaf`)
 * and puts the filter in force through the rule every apply goes through
 * (`shedOnApply`), so both shed the wrapper together or neither does, and a
 * view saved as `{ and: [or] }` keeps it.
 */
/**
 * Returns a copy of `filter` with its root text-search condition updated.
 * @experimental
 */
export function withRootSearch(
  tree: FilterTree,
  field: string,
  text: string,
): FilterTree {
  if (text.trim().length === 0) return withoutRootSearch(tree, field);
  const wrapped = tree.op !== FilterOperators.AND;
  const root = asAndRoot(tree);
  const at = searchAt(root, field);
  const leaf: FilterLeaf = {
    field,
    operator: FilterOperators.SEARCH,
    value: text,
  };
  const children =
    at < 0
      ? [...root.children, leaf]
      : root.children.map((node, i) => (i === at ? leaf : node));
  const next: FilterTree = { ...root, children };
  const inherited = composedSidesOf(tree);
  if (wrapped) return markComposedSides(next, [0]);
  if (inherited) return markComposedSides(next, inherited);
  return next;
}

/**
 * The tree without its root search: the tree itself when it has none, and
 * otherwise the root `and` without the search leaf, with the wrapper
 * `withRootSearch` puts around an `or` taken off (`unwrapLoneGroup`).
 */
function withoutRootSearch(tree: FilterTree, field: string): FilterTree {
  const left = withoutSearchLeaf(tree, field);
  return left === tree ? tree : unwrapLoneGroup(left);
}

/**
 * The tree without its root search leaf, its shape kept: the tree itself
 * when it has none. The search box takes the search out of its draft this
 * way while the filter in force still holds it, so the two trees keep one
 * shape around the search's neighbours (`useSearchBox`).
 */
export function withoutSearchLeaf(tree: FilterTree, field: string): FilterTree {
  const at = tree.op === FilterOperators.AND ? searchAt(tree, field) : -1;
  if (at < 0) return tree;
  const next: FilterTree = {
    ...tree,
    children: tree.children.filter((_, i) => i !== at),
  };
  const inherited = composedSidesOf(tree);
  if (!inherited) return next;
  const shifted = [...inherited]
    .filter(index => index !== at)
    .map(index => (index > at ? index - 1 : index));
  return markComposedSides(next, shifted);
}

/**
 * A root `and` holding one `or` group, or one `nor` group that is not a
 * negation, as that group: the wrapper typing a search puts around such a
 * root, once the search has left it. Any other tree comes back as it is:
 * an `and` inside (whose own search would then read as the root's), a
 * negation (`{ and: [not x] }` is a simple tree), a lone leaf, and a group
 * whose operator is none of the three, which stays where admission reports
 * it.
 */
export function unwrapLoneGroup(tree: FilterTree): FilterTree {
  const [only] = tree.children;
  return tree.op === FilterOperators.AND &&
    tree.children.length === 1 &&
    isShedGroup(only)
    ? only
    : tree;
}

/**
 * Whether putting `after` in force where `before` was sheds the root `and`
 * around a lone group (`unwrapLoneGroup`): `before`'s root `and` held such a
 * group beside at least one sibling, and `after`'s root `and` holds exactly
 * one child, such a group — the same one edited or not, or another: the
 * group is told by its shape and its place, never by equality.
 *
 * That is the wrapper a removal leaves: the last condition beside the group
 * taken out — by the editor's ✕, by the applied bar's ✕ on a search, by the
 * unavailable fix, by a handed condition taken back. A root `and` that held
 * no such group beside a sibling is kept: the reader built that `and` around
 * the group, or opened a view saved that way. A negation is never shed
 * (`{ and: [not x] }` is a simple tree).
 */
export function shedsWrapper(before: FilterTree, after: FilterTree): boolean {
  return (
    before.op === FilterOperators.AND &&
    before.children.length > 1 &&
    before.children.some(isShedGroup) &&
    unwrapLoneGroup(after) !== after
  );
}

/**
 * `after` as it goes into force where `before` was, and the draft with it:
 * both with their filter's wrapper shed (`shedsWrapper`), or `null` when
 * both stay as they are. The one rule every way a filter is put in force
 * goes through (`DataViewRuntime.apply`, which writes both in one change).
 *
 * `before` is read by position so a blank leaf left beside the group — an
 * applied condition cleared by the applied bar's ✕ before its blank row is
 * removed (#8081) — still counts as a sibling. Comparisons against `saved`
 * (the saved-filter guard and the re-wrap) still read both filters as they
 * ask (`withoutBlankLeaves`), as `isDirty` does, so a config saved with a
 * blank condition beside the group stays wrapped and clean when that blank
 * condition goes.
 *
 * Both trees shed together or neither does, so what compares them path by
 * path (the pending count, an applied condition's ✕) still finds every
 * condition where it is: a draft that cannot shed its own wrapper — a
 * condition still waiting beside the group — keeps the filter in force
 * wrapped too. A filter put in force that is the `saved` one is never shed:
 * a view put back as it was saved (a revert, a handed condition taken back
 * to the saved tree) stays as it was saved, and clean.
 *
 * The shed reads the filter in force before it, so a tree is shed or kept
 * by how it came: a view saved as `{ and: [or] }`, shed by a removal and
 * then edited back to the saved group by hand, would be the bare group — the
 * saved question in another shape, and dirty. So the other way round as
 * well: a bare group put in force that is the saved lone wrapper's group,
 * with a draft that is a bare group too, goes back into that wrapper, in
 * force and in the draft.
 *
 * Shed only in force, never in the draft alone: the pending conditions are
 * read against what is in force, and a draft one level shallower would show
 * every condition of the group as changed. Never every apply either: a
 * saved `{ and: [or] }` would read changed after an apply that changed
 * nothing. Neither tree matches other records for it: a group of one
 * compiles as the group alone.
 */
export function shedOnApply<C extends { filter: FilterTree }>(
  before: C,
  after: C,
  draft: C,
  saved: object | null | undefined,
  view: AskedFilters,
): { inForce: C; draft: C } | null {
  const asked = (tree: FilterTree) =>
    withoutBlankLeaves(view.fields, tree, view.kinds);
  const filter = saved && 'filter' in saved ? saved.filter : null;
  const kept = isFilterGroup(filter) ? filter : null;
  const same = (left: FilterTree, right: FilterTree) =>
    sameFilterTree(asked(left), asked(right));
  // Back to a saved lone wrapper: the group, shed by an earlier apply, is
  // put back as it was saved, so the view is clean again (#7992).
  const group = kept && unwrapLoneGroup(kept);
  if (
    kept &&
    group !== kept &&
    isShedGroup(after.filter) &&
    isShedGroup(draft.filter) &&
    same(after.filter, group!)
  )
    return {
      inForce: { ...after, filter: wrapped(after.filter) },
      draft: { ...draft, filter: wrapped(draft.filter) },
    };
  if (!shedsWrapper(before.filter, after.filter)) return null;
  if (kept && same(after.filter, kept)) return null;
  const drafted = unwrapLoneGroup(draft.filter);
  return drafted === draft.filter
    ? null
    : {
        inForce: { ...after, filter: unwrapLoneGroup(after.filter) },
        draft: { ...draft, filter: drafted },
      };
}

/** `group` alone under a root `and`, as a removal left it. */
function wrapped(group: FilterTree): FilterTree {
  return { op: FilterOperators.AND, children: [group] };
}

/** What reads a filter as it asks: the view's fields and their kinds. */
export interface AskedFilters {
  readonly fields: readonly FieldDefinition[];
  readonly kinds: FieldKindRegistry;
}

/** A group `unwrapLoneGroup` sheds a root `and` around. */
function isShedGroup(node: FilterNode | undefined): node is FilterTree {
  return (
    node !== undefined &&
    isFilterGroup(node) &&
    (node.op === FilterOperators.OR || node.op === FilterOperators.NOR) &&
    !isNegation(node)
  );
}

/**
 * What a tree asks beside its root search, in one shape for comparing two
 * trees (`lookedOnly`): the root as an `and` — a root that is not one becomes
 * its only child, as typing a search puts it — without the search leaf. A
 * saved `or`, the same `or` searched, and a `{ and: [or] }` built by hand
 * all read alike here. It is a reading, never a tree to store or run.
 */
export function besideRootSearch(tree: FilterTree, field: string): FilterTree {
  const root = asAndRoot(tree);
  const at = searchAt(root, field);
  return at < 0
    ? root
    : { ...root, children: root.children.filter((_, i) => i !== at) };
}

/**
 * The definition's search field — the first, where it declares several —
 * that still searches: one narrowed to no operator (its source offers no
 * search it can use, capabilities.md 4.2, G15) draws no search box.
 * @experimental
 */
export function searchFieldOf(
  fields: readonly FieldDefinition[],
): FieldDefinition | null {
  return (
    fields.find(
      field => field.kind === 'search' && field.operators?.length !== 0,
    ) ?? null
  );
}

function asAndRoot(tree: FilterTree): FilterTree {
  return tree.op === FilterOperators.AND
    ? tree
    : {
        op: FilterOperators.AND,
        children: tree.children.length > 0 ? [tree] : [],
      };
}

function searchAt(root: FilterTree, field: string): number {
  return root.children.findIndex(
    node => isFilterLeaf(node) && node.field === field,
  );
}
