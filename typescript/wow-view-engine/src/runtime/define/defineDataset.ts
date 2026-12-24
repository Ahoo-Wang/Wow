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
  FieldDescriptor,
  QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { isPlainObject, issue } from '../../filter/index.js';
import type {
  DataViewDefinition,
  FieldGroupDefinition,
  Issue,
  SystemView,
} from '../../model/index.js';
import { defineView, type DefineViewOptions } from './defineView.js';
import { systemFieldLabel } from './fields.js';
import {
  deriveDatasetTimeField,
  synthesizeDefaultDatasetViews,
} from './defaultDatasetViews.js';
import type { FieldSpec, OptionSpec } from './spec.js';

/** A non-blank string, or `undefined` when absent, blank or not a string (#8099). */
function nonBlank(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() !== '' ? value : undefined;
}

/** One field of a dataset: what `FieldSpec` says of it, and its place. */
export interface DatasetFieldSpec extends FieldSpec {
  /**
   * Its place among the fields named, the lowest first. A stored wording
   * says it for every field: a store may order the keys of `fields` itself,
   * as PostgreSQL's `jsonb` does.
   */
  position?: number;
}

/** What a host says of a dataset beyond its descriptor. */
export interface DefineDatasetSpec {
  id: string;
  /** The key a host resolves the definition's source by. */
  source: string;
  /** The dataset's title, such as the dataset directory's. */
  title: string;
  recordNoun?: string;
  /** Explicit time field overriding automatic `role='event-time'` / temporal derivation. */
  timeField?: string;
  /** Explicit field groups overriding automatic `FieldDescriptor.group` derivation. */
  fieldGroups?: FieldGroupDefinition[];
  /** Explicit system views; when omitted, default overview + detail views are synthesized. */
  views?: SystemView[];
  /**
   * The host's words over the derived fields, which only narrow and name:
   * a string is a field's label, a `FieldSpec` narrows it as in **defineView**
   * (with `hidden: true` hiding it while keeping its spec intact), and legacy
   * `false` hides it. The fields named come first: by the `position` their
   * entries give, then those without one in the order named. The rest follow
   * in the descriptor's order. A path the descriptor no longer lists is
   * ignored, so an override outlives a column the dataset dropped.
   */
  fields?: Readonly<Record<string, DatasetFieldSpec | string | false>>;
  /**
   * Optional value display labels (and optional tones) keyed by field name,
   * applied in place without changing column order. Fields absent from the
   * descriptor are ignored, explicit `fields[name].options` takes precedence,
   * and when a descriptor field declares `enum`, only declared enum values are
   * applied so shared cross-dataset dictionaries never emit undescribed option
   * findings.
   */
  valueLabels?: Readonly<Record<string, FieldSpec['options']>>;
}

/**
 * The entries of a dataset's wording in the order they give: by `position`,
 * then those without one in key order.
 */
export function wordedInOrder<T>(
  fields: Readonly<Record<string, T>>,
): [name: string, entry: T][] {
  const positionOf = (entry: unknown): number =>
    isPlainObject(entry) && Number.isFinite(entry.position)
      ? (entry.position as number)
      : Number.MAX_VALUE;
  return Object.entries(fields).sort(
    ([, left], [, right]) => positionOf(left) - positionOf(right),
  );
}

/**
 * A dataset's definition, derived from its descriptor (host-integration.md
 * 3.2): a dataset is published at run time, so its definition is not
 * code. Every field of the record the descriptor lists appears, in the
 * descriptor's order — a dataset's declaration already chose them, as a
 * column it does not declare is never exposed — labelled by its title,
 * else its description, else its path. Automatically derives `timeField`,
 * `fieldGroups`, semantic types (`REFERENCE`, `MONEY`, `DECIMAL`, `DURATION`),
 * top-level `metrics` / `access`, and deterministic default system views.
 *
 * The result is an ordinary definition, judged as any other when an engine
 * registers it (`ViewEngine.register`).
 * @experimental
 */
export function defineDataset(
  descriptor: QueryModelDescriptor,
  spec: DefineDatasetSpec,
  options: DefineViewOptions = {},
): DataViewDefinition {
  const derived = new Map<string, string>();
  const descriptorByPath = new Map<string, FieldDescriptor>();
  for (const field of descriptor.fields)
    if (field.scope === undefined) {
      descriptorByPath.set(field.path, field);
      derived.set(
        field.path,
        nonBlank(field.title) ??
          nonBlank(field.description) ??
          systemFieldLabel(field.path) ??
          field.path,
      );
    }
  const valueLabels = isPlainObject(spec.valueLabels)
    ? spec.valueLabels
    : undefined;
  const optionsForPath = (path: string): FieldSpec['options'] | undefined => {
    if (!valueLabels) return undefined;
    const raw = Object.prototype.hasOwnProperty.call(valueLabels, path)
      ? valueLabels[path]
      : undefined;
    if (!raw) return undefined;
    return filterOptionsForDescriptor(raw, descriptorByPath.get(path));
  };
  const fields: Record<string, FieldSpec | string> = {};
  const extraFindings: Issue[] = [];
  if (spec.fields !== undefined && !isPlainObject(spec.fields)) {
    extraFindings.push(
      issue(
        'definition.field.invalid',
        ['fields'],
        { field: 'fields' },
        'warning',
      ),
    );
  } else {
    for (const [path, override] of wordedInOrder(spec.fields ?? {})) {
      if (
        override !== false &&
        typeof override !== 'string' &&
        !isPlainObject(override)
      ) {
        extraFindings.push(
          issue(
            'definition.field.invalid',
            ['fields', path],
            { field: path },
            'warning',
          ),
        );
        continue;
      }
      if (!derived.has(path)) continue;
      const label = derived.get(path);
      derived.delete(path);
      if (
        override === false ||
        (isPlainObject(override) && override.hidden === true)
      )
        continue;
      const fallbackOptions = optionsForPath(path);
      if (typeof override === 'string') {
        const chosen = nonBlank(override) ?? label!;
        fields[path] = fallbackOptions
          ? { label: chosen, options: fallbackOptions }
          : chosen;
      } else {
        const chosen = nonBlank(override.label) ?? label!;
        fields[path] = {
          ...override,
          label: chosen,
          ...(override.options === undefined && fallbackOptions
            ? { options: fallbackOptions }
            : {}),
        };
      }
    }
  }
  for (const [path, label] of derived) {
    const fallbackOptions = optionsForPath(path);
    fields[path] = fallbackOptions
      ? { label, options: fallbackOptions }
      : label;
  }
  const recordNoun = nonBlank(spec.recordNoun);
  const visibleNames = Object.keys(fields);
  const timeField =
    spec.timeField ?? deriveDatasetTimeField(descriptor, visibleNames);
  const fieldGroups =
    spec.fieldGroups ?? deriveFieldGroups(descriptor, visibleNames);
  const definition = defineView(
    descriptor,
    {
      id: spec.id,
      source: spec.source,
      title: nonBlank(spec.title) ?? spec.id,
      ...(recordNoun === undefined ? {} : { recordNoun }),
      ...(timeField === undefined ? {} : { timeField }),
      ...(fieldGroups.length > 0 ? { fieldGroups } : {}),
      ...(spec.views !== undefined ? { views: spec.views } : {}),
      fields,
    },
    options,
  );
  if (descriptor.metrics && descriptor.metrics.length > 0)
    definition.metrics = descriptor.metrics;
  if (descriptor.access) definition.access = descriptor.access;
  if (spec.views === undefined) {
    const synthesized = synthesizeDefaultDatasetViews(descriptor, {
      ...options,
      definition,
    });
    if (synthesized.length > 0) definition.views = synthesized;
  }
  if (extraFindings.length > 0 && definition.described) {
    definition.described = {
      ...definition.described,
      findings: [...extraFindings, ...definition.described.findings],
    };
  }
  return definition;
}

function deriveFieldGroups(
  descriptor: QueryModelDescriptor,
  visibleNames: readonly string[],
): FieldGroupDefinition[] {
  const visible = new Set(visibleNames);
  const byGroup = new Map<string, string[]>();
  for (const field of descriptor.fields) {
    if (field.scope !== undefined || !visible.has(field.path)) continue;
    const group = nonBlank(field.group);
    if (!group) continue;
    const list = byGroup.get(group);
    if (list) list.push(field.path);
    else byGroup.set(group, [field.path]);
  }
  return [...byGroup.entries()].map(([id, groupedFields]) => ({
    id,
    label: id,
    fields: groupedFields,
  }));
}

function filterOptionsForDescriptor(
  options: NonNullable<FieldSpec['options']>,
  descriptorField: FieldDescriptor | undefined,
): FieldSpec['options'] | undefined {
  const declared = descriptorField?.enum;
  if (!declared || declared.length === 0) return options;
  const known = new Set(declared.map(entry => String(entry.value)));
  if (Array.isArray(options)) {
    const matched = options.filter(([value]) => known.has(String(value)));
    return matched.length > 0 ? matched : undefined;
  }
  const matched: Record<string, OptionSpec> = {};
  let count = 0;
  for (const [key, value] of Object.entries(
    options as Readonly<Record<string, OptionSpec>>,
  )) {
    if (known.has(key)) {
      matched[key] = value;
      count += 1;
    }
  }
  return count > 0 ? matched : undefined;
}
