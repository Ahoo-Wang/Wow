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

/**
 * What a press carries onto another saved view (D26 Q30): a condition goes
 * where the target has a field of its name and filter type, the rule
 * auto-connect wires by (D22 G). The reader's own conditions go where they
 * can; what the page holds the board to goes whole, or the press goes
 * nowhere (#9891), so the target never opens over more than the board shows.
 */

import {
  AggregationDateUnits,
  AggregationGroupTypes,
  FilterOperators,
  filterTypeOf,
  sameFilterType,
  type DashboardField,
  type FieldDefinition,
  type FilterNode,
  type FilterTree,
  type FilterValue,
} from '../../model/index.js';
import {
  filterFields,
  isDateTimeFilterValue,
  isReferenceFilterValue,
  resolveDateTimeRange,
} from '../../filter/index.js';
import { dayIn } from '../../filter/time.js';
import type { DrilledGroup } from '../../analysis/index.js';
import { bucketOf } from '../../analysis/drill.js';

/**
 * Whether a condition on a field of the panel's view can be carried onto
 * another view: it has a field of that name and of the same filter type.
 */
export function carriedOnto(
  source: readonly FieldDefinition[],
  target: readonly FieldDefinition[],
): (field: string) => boolean {
  const byName = new Map(target.map(field => [field.name, field]));
  return name => {
    const from = source.find(field => field.name === name);
    const to = byName.get(name);
    return !!from && !!to && sameFilterType(from.kind, to.kind);
  };
}

/**
 * The conjuncts of a tree another view can carry: each one whose every
 * field it has (`carries`); one that names a field it lacks is left out
 * whole rather than cut down to a question it never asked.
 */
export function kept(
  tree: FilterTree | null,
  carries: (field: string) => boolean,
): FilterNode[] {
  if (!tree) return [];
  const conjuncts = tree.op === 'and' ? tree.children : [tree];
  return conjuncts.filter(node =>
    filterFields({ op: 'and', children: [node] }).every(carries),
  );
}

/** Conditions as one "all of" tree, or `null` for none. */
export function tree(children: FilterNode[]): FilterTree | null {
  return children.length > 0 ? { op: 'and', children } : null;
}

/** The fields of a held scope the target cannot take, each named once. */
export function uncarried(
  scope: FilterTree | null,
  carries: (field: string) => boolean,
): string[] {
  const fields = scope ? filterFields(scope) : [];
  return [...new Set(fields.filter(field => !carries(field)))];
}

/** Fields named as the panel's view labels them, for a reader to recognise. */
export function labelsOf(
  names: readonly string[],
  fields: readonly FieldDefinition[],
): string {
  const label = (name: string) =>
    fields.find(field => field.name === name)?.label ?? name;
  return names.map(label).join(', ');
}

/**
 * One dimension's value as the filter holds it (D22 I): a one-day filter gets
 * a day bucket cut in the board's zone as that calendar day (`#10620`); other
 * date filters take the bucket window, yes-or-no as itself, id as a reference
 * item, text/number as a list of one. Missing values yield `null`.
 */
export function filterValueOf(
  filter: DashboardField,
  drilled: DrilledGroup,
  timeZone: string,
): FilterValue | null {
  const [condition] = drilled.conditions;
  if (
    !condition ||
    condition.operator === FilterOperators.IS_NULL ||
    condition.operator === FilterOperators.IS_EMPTY
  )
    return null;
  const value = drilled.value;
  switch (filterTypeOf(filter.kind)) {
    case 'date': {
      const { group } = drilled;
      if (
        filter.oneDay === true &&
        group.type === AggregationGroupTypes.DATE_HISTOGRAM &&
        group.unit === AggregationDateUnits.DAY &&
        (group.timeZone === undefined || group.timeZone === timeZone) &&
        isDateTimeFilterValue(condition.value) &&
        condition.value.type === 'absolute' &&
        typeof condition.value.from === 'string'
      ) {
        const day = dayIn(condition.value.from, timeZone);
        return { type: 'absolute', from: day, to: day };
      }
      return condition.value;
    }
    case 'boolean':
      return typeof value === 'boolean' ? value : null;
    case 'id':
      return isReferenceFilterValue(condition.value)
        ? condition.value
        : { items: [{ id: value as string | number, label: String(value) }] };
    default:
      return typeof value === 'string' || typeof value === 'number'
        ? [value]
        : null;
  }
}

/** Whether an absolute date filter value lies inside another in `timeZone` (#7987). */
export function within(
  inner: FilterValue,
  outer: FilterValue | undefined,
  timeZone: string,
  asDays = false,
): boolean {
  const a = absoluteWindow(inner, timeZone);
  const b = absoluteWindow(outer, timeZone);
  if (a === null || b === null) return false;
  if (asDays)
    return (
      dayIn(a.iso.from, a.zone) >= dayIn(b.iso.from, b.zone) &&
      dayIn(a.iso.to, a.zone) <= dayIn(b.iso.to, b.zone)
    );
  return a.from >= b.from && a.to <= b.to;
}

function absoluteWindow(
  value: FilterValue | undefined,
  timeZone: string,
): {
  from: number;
  to: number;
  iso: { from: string; to: string };
  zone: string;
} | null {
  if (!isDateTimeFilterValue(value) || value.type !== 'absolute') return null;
  const range = resolveDateTimeRange(value, new Date(0), timeZone);
  const from = Date.parse(range.from);
  const to = range.to === undefined ? NaN : Date.parse(range.to);
  if (Number.isNaN(from) || Number.isNaN(to) || range.to === undefined)
    return null;
  return {
    from,
    to,
    iso: { from: range.from, to: range.to },
    zone: value.timeZone ?? timeZone,
  };
}

/**
 * What a URL template's `{{field}}` takes from the group pressed, by the
 * field each dimension buckets: a date bucket as the instant it starts (in
 * the panel's time zone via `bucketOf`), a value as itself; the records with
 * no value as nothing.
 */
export function groupTexts(
  groups: readonly DrilledGroup[],
  timeZone: string,
): Record<string, string> {
  const texts: Record<string, string> = {};
  for (const { group, value, conditions } of groups) {
    const [condition] = conditions;
    if (
      group.field === undefined ||
      !condition ||
      condition.operator === FilterOperators.IS_NULL ||
      condition.operator === FilterOperators.IS_EMPTY ||
      condition.value === null
    )
      continue;
    const instant =
      group.type === AggregationGroupTypes.DATE_HISTOGRAM
        ? bucketOf(group, value, { timeZone })?.from
        : undefined;
    texts[group.field] =
      instant === undefined ? String(value) : new Date(instant).toISOString();
  }
  return texts;
}
