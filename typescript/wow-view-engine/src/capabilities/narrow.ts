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
import {
  canonicalFieldPath,
  without,
  isMaskedColumn,
  isWithheldField,
  QueryConstraintTypes,
  type DataViewDefinition,
  type FieldDefinition,
  type Issue,
} from '../model/index.js';
import type { FieldKindRegistry } from '../filter/index.js';
import { narrowAnalysis } from './analysis.js';
import { narrowFields } from './fields.js';
import { narrowRecord } from './record.js';
import { reopened } from './open.js';
import {
  withCanonicalDefaults,
  withCanonicalMetric,
  withCanonicalNames,
} from './aliases.js';

/**
 * The definition's own references to a field it names by an alias, renamed
 * to the path: its groups, row key, row name, row fields and record defaults,
 * its aggregation capability, its metrics and its system views. The fields
 * themselves — a search's fields among them — are renamed as they are
 * narrowed.
 */
function renamedDefinition(
  definition: DataViewDefinition,
  renamed: Readonly<Record<string, string>>,
): DataViewDefinition {
  if (Object.keys(renamed).length === 0) return definition;
  const name = (field: string) => canonicalFieldPath(field, renamed);
  const within = (rawScope: string, canonicalScope: string, field: string) => {
    const to = name(`${rawScope}.${field}`);
    const prefix = `${canonicalScope}.`;
    return to.startsWith(prefix) ? to.slice(prefix.length) : field;
  };
  const next: DataViewDefinition = {
    ...definition,
  };
  if (definition.fieldGroups)
    next.fieldGroups = definition.fieldGroups.map(group => ({
      ...group,
      fields: group.fields.map(name),
    }));
  if (definition.record)
    next.record = {
      ...definition.record,
      rowKey: name(definition.record.rowKey),
      ...(definition.record.rowName === undefined
        ? {}
        : { rowName: name(definition.record.rowName) }),
      ...(definition.record.rowFields
        ? { rowFields: definition.record.rowFields.map(name) }
        : {}),
      ...(definition.record.defaults
        ? {
            defaults: withCanonicalDefaults(
              definition.record.defaults,
              renamed,
            ),
          }
        : {}),
    };
  if (definition.analysis) {
    let rawParent = '';
    let canonicalParent = '';
    next.analysis = {
      ...definition.analysis,
      fields: definition.analysis.fields.map(entry => ({
        ...entry,
        field: name(entry.field),
      })),
      ...(definition.analysis.elements
        ? {
            elements: definition.analysis.elements.map(element => {
              const rawFull =
                rawParent === ''
                  ? element.path
                  : `${rawParent}.${element.path}`;
              const canonical = name(rawFull);
              const path =
                canonicalParent === ''
                  ? canonical
                  : canonical.startsWith(`${canonicalParent}.`)
                    ? canonical.slice(canonicalParent.length + 1)
                    : element.path;
              rawParent = rawFull;
              canonicalParent = canonical;
              return {
                ...element,
                path,
                aggregations: element.aggregations.map(entry => ({
                  ...entry,
                  field: within(rawFull, canonical, entry.field),
                })),
              };
            }),
          }
        : {}),
    };
  }
  if (definition.metrics)
    next.metrics = definition.metrics.map(metric =>
      withCanonicalMetric(metric, renamed),
    );
  if (definition.views)
    next.views = definition.views.map(view => {
      if (view.config.kind === 'dashboard') return view;
      const named = {
        ...view,
        config: withCanonicalNames(view.config, renamed),
      };
      return typeof view.timeField === 'string'
        ? { ...named, timeField: name(view.timeField) }
        : named;
    });
  if (definition.timeField !== undefined)
    next.timeField = name(definition.timeField);
  if (definition.access)
    next.access = {
      ...definition.access,
      ...(definition.access.maskedColumns
        ? { maskedColumns: definition.access.maskedColumns.map(name) }
        : {}),
      ...(definition.access.joinMasks
        ? {
            joinMasks: definition.access.joinMasks.map(mask => ({
              ...mask,
              columns: mask.columns.map(name),
            })),
          }
        : {}),
    };
  return next;
}

/** The `fields` of every constraint of one type. */
function constrained(
  descriptor: QueryModelDescriptor,
  type: string,
): string[][] {
  return descriptor.constraints
    .filter(constraint => constraint.type === type && constraint.fields)
    .map(constraint => [...(constraint.fields ?? [])]);
}

/**
 * What `access` masks by the definition or by the live description: a column
 * either of them masks comes masked. The definition's own where the
 * description masks nothing.
 */
function maskedOnEitherSide(
  declared: DataViewDefinition['access'],
  live: DataViewDefinition['access'],
): DataViewDefinition['access'] {
  if (!live?.maskedColumns?.length && !live?.joinMasks?.length) return declared;
  const columns = new Set([
    ...(declared?.maskedColumns ?? []),
    ...(live.maskedColumns ?? []),
  ]);
  const joins = new Map(
    [...(declared?.joinMasks ?? []), ...(live.joinMasks ?? [])].map(mask => [
      JSON.stringify(mask),
      mask,
    ]),
  );
  return {
    ...(declared ?? live),
    ...(columns.size > 0 ? { maskedColumns: [...columns] } : {}),
    ...(joins.size > 0 ? { joinMasks: [...joins.values()] } : {}),
  };
}

/** The path of every withheld field in `fields`, an entry's under its array's. */
function withheldIn(fields: readonly FieldDefinition[], under = ''): string[] {
  return fields.flatMap(field => [
    ...(isWithheldField(field) ? [`${under}${field.name}`] : []),
    ...withheldIn(field.elements ?? [], `${under}${field.name}.`),
  ]);
}

/**
 * Every name of a withheld field that neither `fields` nor `access` withholds
 * it by. Of one they withhold, its aliases, which a record may hold inside
 * another field; of one the descriptor alone marks, its path too: `fields` do
 * not name it, or name it where the descriptor has none, such as an entry's
 * field at the root.
 */
function withheldBeside(
  descriptor: QueryModelDescriptor,
  fields: readonly FieldDefinition[],
  access: DataViewDefinition['access'],
): string[] {
  const held = new Set(withheldIn(fields));
  return descriptor.fields.flatMap(field => {
    const aliases = field.aliases ?? [];
    if (held.has(field.path) || isMaskedColumn(field.path, access))
      return aliases;
    return isWithheldField(field) ? [field.path, ...aliases] : [];
  });
}

/** A definition as one deployment admits it, and what was taken away. */
export interface NarrowedDefinition {
  definition: DataViewDefinition;
  /**
   * `warning` for a capability the deployment lacks, `note` for one it
   * offers another way, `error` where the deployment contradicts the
   * definition and a view of it would send queries bound to be refused or
   * misread (capabilities.md 4.6).
   */
  findings: Issue[];
}

/**
 * The definition narrowed to what the source's descriptor admits: the
 * capabilities in force are the ones the definition declares **and** the
 * descriptor lists (capabilities.md 2, 4). The definition only narrows —
 * what the descriptor offers beyond it is never added, because which
 * fields a reader sees, under which names, is the definition's to say.
 *
 * The result is an ordinary definition, so the kernels, the controllers and
 * the default UI read it as they read any other and never learn a
 * descriptor exists. This is the one place that reads one.
 */
export function narrowDefinition(
  given: DataViewDefinition,
  descriptor: QueryModelDescriptor,
  kinds: FieldKindRegistry,
): NarrowedDefinition {
  // What a `defineView` definition leaves to its source is read from this
  // source's descriptor first; everything else only narrows.
  const definition = reopened(given, descriptor);
  const findings: Issue[] = [];
  const renamed: Record<string, string> = {};
  const fields = narrowFields(definition.fields, {
    renamed,
    descriptor,
    kinds,
    paging: definition.record?.paging,
    emptyIsMissing: new Set(
      constrained(
        descriptor,
        QueryConstraintTypes.NULL_OR_EMPTY_AS_MISSING,
      ).flat(),
    ),
    openOperators: new Set(definition.described?.open?.operators),
    findings,
  });
  // What the definition names by an alias it names by the path from here
  // on, so every part of it agrees with its fields (#3519).
  const declared = renamedDefinition(definition, renamed);
  let next: DataViewDefinition = { ...declared, fields };
  if (declared.record) {
    next.record = narrowRecord(declared.record, fields, descriptor, findings);
    // A sort names at most one field of each group (#3515).
    const parallel = constrained(
      descriptor,
      QueryConstraintTypes.PARALLEL_ARRAY_SORT,
    );
    if (parallel.length > 0)
      next.record = { ...next.record, parallelArrays: parallel };
  }
  if (declared.analysis) {
    const analysis = narrowAnalysis(declared.analysis, descriptor, findings);
    next = analysis ? { ...next, analysis } : without(next, 'analysis');
  }
  const access = maskedOnEitherSide(declared.access, descriptor.access);
  if (access) next.access = access;
  const withheld = withheldBeside(descriptor, fields, access);
  next.narrowing = {
    version: descriptor.version,
    findings,
    ...(Object.keys(renamed).length > 0 ? { renamed } : {}),
    ...(withheld.length > 0 ? { withheld } : {}),
  };
  return { definition: next, findings };
}
