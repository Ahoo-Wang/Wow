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

import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { isPlainObject, issue } from '../../filter/index.js';
import type {
  DataViewDefinition,
  FieldGroupDefinition,
  Issue,
  SystemView,
} from '../../model/index.js';
import { defineView, type DefineViewOptions } from './defineView.js';
import {
  deriveDatasetTimeField,
  synthesizeDefaultDatasetViews,
} from './defaultDatasetViews.js';
import type { FieldSpec } from './spec.js';

/** A non-blank string, or `undefined` when absent, blank or not a string (#8099). */
function nonBlank(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() !== '' ? value : undefined;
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
   * `false` hides it. The fields named come first, in the order named; the
   * rest follow in the descriptor's order. A path the descriptor no longer
   * lists is ignored, so an override outlives a column the dataset dropped.
   */
  fields?: Readonly<Record<string, FieldSpec | string | false>>;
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
 */
export function defineDataset(
  descriptor: QueryModelDescriptor,
  spec: DefineDatasetSpec,
  options: DefineViewOptions = {},
): DataViewDefinition {
  const derived = new Map<string, string>();
  for (const field of descriptor.fields)
    if (field.scope === undefined)
      derived.set(
        field.path,
        nonBlank(field.title) ?? nonBlank(field.description) ?? field.path,
      );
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
    for (const [path, override] of Object.entries(spec.fields ?? {})) {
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
      const label = derived.get(path);
      if (label === undefined) continue;
      derived.delete(path);
      if (
        override === false ||
        (isPlainObject(override) && override.hidden === true)
      )
        continue;
      fields[path] =
        typeof override === 'string'
          ? (nonBlank(override) ?? label)
          : { ...override, label: nonBlank(override.label) ?? label };
    }
  }
  for (const [path, label] of derived) fields[path] = label;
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
