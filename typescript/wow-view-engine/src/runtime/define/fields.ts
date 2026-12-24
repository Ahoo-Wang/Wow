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
 * A field as `defineView` builds it (host-integration.md 3): its kind, its
 * values and whether it sorts are the descriptor's; its label, its order,
 * its cell and what it narrows are the host's. The operators are left to
 * the kind unless the host narrows them — the engine cuts them to the
 * descriptor in force whenever a view runs (N5), so a list copied here
 * would only go stale.
 */

import {
  QueryValueKind,
  TimeUnit,
  type FieldDescriptor,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  TEMPORAL_FIELD_KIND_IDS,
  AggregationMetricTypes,
  FilterOperators,
  QuerySemanticTypes,
  QueryValueTypes,
  TimeUnits,
  readsAsNames,
  text,
  type FieldDefinition,
  type FieldKindId,
  type FieldOption,
  type FieldTemporal,
  type Issue,
  type RecordPagingMode,
} from '../../model/index.js';
import { isPlainObject, issue } from '../../filter/index.js';
import {
  describedField,
  type DescribedField,
} from '../../capabilities/match.js';
import {
  durationOf,
  numericOf,
  referenceOf,
} from '../../capabilities/semantic.js';
import type { FieldSpec, OptionSpec } from './spec.js';

/** What building the fields reads, and where it says what it found. */
interface FieldBuild {
  descriptor: QueryModelDescriptor;
  paging: RecordPagingMode;
  findings: Issue[];
}

/** One built field and what it is over, for the analyses to read. */
export interface BuiltField {
  field: FieldDefinition;
  described: DescribedField | null;
  spec: FieldSpec;
  /** Whether the value is sensitive: masked, so never grouped or measured. */
  sensitive: boolean;
  /** An array's entries, built as its fields are. */
  children?: BuiltField[];
}

const found = (
  code: string,
  params: Record<string, string>,
  severity: Issue['severity'] = 'error',
): Issue => issue(code, ['fields'], params, severity);

/** The fields listed, built in the order listed; one the descriptor lacks is left out. */
export function buildFields(
  listed: Readonly<Record<string, FieldSpec | string>>,
  scope: string | undefined,
  build: FieldBuild,
): BuiltField[] {
  return Object.entries(listed).flatMap(([key, given]) => {
    if (typeof given !== 'string' && !isPlainObject(given)) {
      const path = scope === undefined ? key : `${scope}.${key}`;
      build.findings.push(
        issue(
          'definition.field.invalid',
          ['fields', key],
          { field: path },
          'warning',
        ),
      );
      return [];
    }
    const spec: FieldSpec =
      typeof given === 'string' ? { label: given } : given;
    if (spec.hidden === true) return [];
    const built = buildField(key, spec, scope, build);
    return built ? [built] : [];
  });
}

function buildField(
  key: string,
  spec: FieldSpec,
  scope: string | undefined,
  build: FieldBuild,
): BuiltField | null {
  const { descriptor, findings } = build;
  const path = scope === undefined ? key : `${scope}.${key}`;
  if (spec.search) return searchField(key, spec, scope, build);

  const described = describedField(descriptor, path, scope);
  if (!described) {
    findings.push(found('definition.field.undescribed', { field: path }));
    return null;
  }
  const canonical = described.canonical ?? path;
  const raw = fieldDescriptor(descriptor, canonical, scope);
  const kind = spec.kind ?? kindOf(described, spec);
  if (kind === null) {
    findings.push(found('definition.field.kind-unknown', { field: path }));
    return null;
  }
  const field: FieldDefinition = {
    name: key,
    label: labelOf(spec, raw, path, findings),
    kind,
  };
  if (described.kind === QueryValueKind.ARRAY) field.list = true;
  const comparable = described.comparable !== false;

  // An entry's field (`scope !== undefined`) lives inside its record, not what
  // records are ordered by, and an array of objects (`elementMatch`) cannot be
  // sorted either, whatever a descriptor says (#9147, #10671).
  const sorts =
    scope === undefined &&
    kind !== 'elementMatch' &&
    comparable &&
    (build.paging === 'cursor' ? described.sort.cursor : described.sort.paged);
  // A reference read as names sorts by its stored id, which no reader
  // sees: offered only where the host asks, and then said.
  const byId = readsAsNames({ kind, remote: spec.more?.remote });
  const sortsByDefault = sorts && !byId;
  if (spec.sortable === true && !sorts)
    findings.push(
      found('definition.field.sort-wider', { field: path }, 'warning'),
    );
  if (sorts && (spec.sortable ?? sortsByDefault)) field.sortable = true;

  if (spec.operators) {
    const offered = operatorsOffered(descriptor, described, canonical);
    for (const operator of spec.operators)
      if (!offered.has(operator))
        findings.push(
          found(
            'definition.field.operator-wider',
            { field: path, operator },
            'warning',
          ),
        );
    field.operators = comparable ? spec.operators : [];
  } else if (!comparable) field.operators = [];

  if (spec.summary) {
    const functions: readonly string[] = described.aggregate?.functions ?? [];
    for (const fn of spec.summary)
      if (fn !== AggregationMetricTypes.COUNT && !functions.includes(fn))
        findings.push(
          found(
            'definition.field.summary-wider',
            { field: path, fn },
            'warning',
          ),
        );
    field.summary = spec.summary;
  }

  const options = optionsOf(spec, described, path, findings);
  if (options) field.options = options;

  // A time is written in conditions the way the model keeps it, so the field
  // keeps the descriptor's way: a date string, or an epoch in its unit.
  // Without it a dataset's date column read as epoch milliseconds, and the
  // capability check refused the whole dataset (found by analytics/demo).
  const temporal = temporalOf(described);
  if (temporal && TEMPORAL_FIELD_KIND_IDS.includes(kind))
    field.temporal = temporal;

  const numeric = numericOf(described.semantic);
  if (numeric) field.numeric = numeric;
  const duration = durationOf(described.semantic);
  if (duration) field.duration = duration;
  const rawDescription =
    typeof described.description === 'string'
      ? described.description.trim()
      : '';
  if (rawDescription && rawDescription !== field.label) {
    field.description = rawDescription;
  }
  const reference = referenceOf(described.semantic);
  if (reference) field.reference = reference;
  if (described.sensitivity)
    field.sensitivity = {
      level: described.sensitivity.level,
      comparable: described.sensitivity.comparable,
      ...(described.sensitivity.aggregatable === undefined
        ? {}
        : { aggregatable: described.sensitivity.aggregatable }),
      ...(described.sensitivity.mask === undefined
        ? {}
        : { mask: described.sensitivity.mask }),
    };
  if (kind === 'number' && described.exactNumber === true) {
    field.exactNumbers =
      described.types.length > 0 &&
      described.types.every(type => type === QueryValueTypes.INTEGER)
        ? 'integer'
        : 'decimal';
  }

  if (described.deprecated) {
    if (!spec.deprecated)
      findings.push(
        found(
          'definition.field.deprecated',
          { field: path, message: described.deprecated.message ?? '' },
          'warning',
        ),
      );
    field.deprecated = spec.deprecated ?? described.deprecated;
  }

  let children: BuiltField[] | undefined;
  if (spec.elements) {
    if (!descriptor.elements.some(element => element.path === canonical))
      findings.push(found('definition.field.not-elements', { field: path }));
    children = buildFields(spec.elements, canonical, build);
    field.elements = children.map(entry => entry.field);
  }
  if (spec.elementTitle !== undefined) field.elementTitle = spec.elementTitle;
  if (spec.cell !== undefined) field.cell = spec.cell;
  if (spec.timePrecision !== undefined)
    field.timePrecision = spec.timePrecision;
  Object.assign(field, spec.more);
  return {
    field,
    described,
    spec,
    sensitive: described.sensitive === true,
    ...(children ? { children } : {}),
  };
}

/** A search box: its fields must be paths the descriptor has. */
function searchField(
  key: string,
  spec: FieldSpec,
  scope: string | undefined,
  build: FieldBuild,
): BuiltField {
  const search = spec.search ?? { fields: [] };
  // An entry's search names its fields within the entry (N4).
  for (const name of search.fields) {
    const path = scope === undefined ? name : `${scope}.${name}`;
    if (!describedField(build.descriptor, path, scope))
      build.findings.push(
        found('definition.field.undescribed', { field: path }),
      );
  }
  const field: FieldDefinition = {
    name: key,
    label: spec.label ?? key,
    kind: 'search',
    searchFields: search.fields,
  };
  if (search.mode) field.searchMode = search.mode;
  return { field, described: null, spec, sensitive: false };
}

/** What building a field reads of the descriptor's entry for its path. */
type RawField = Pick<FieldDescriptor, 'title' | 'description'>;

/**
 * The descriptor's own entry for a path, for the words `describedField`
 * leaves out; a map's key under a dynamic pattern has none.
 */
function fieldDescriptor(
  descriptor: QueryModelDescriptor,
  path: string,
  scope: string | undefined,
): RawField | undefined {
  return descriptor.fields.find(
    entry => entry.path === path && entry.scope === scope,
  );
}

/**
 * How the descriptor says a time is kept, where it says anything a field
 * must be told: a date string, or an epoch in seconds. Epoch milliseconds
 * is the field's own default (`DEFAULT_TEMPORAL`), so it is left unsaid.
 */
function temporalOf(described: DescribedField): FieldTemporal | undefined {
  const semantic = described.semantic;
  if (semantic?.type === QuerySemanticTypes.TEMPORAL_DATE)
    return { type: 'date' };
  if (
    semantic?.type === QuerySemanticTypes.TEMPORAL_EPOCH &&
    semantic.timeUnit === TimeUnit.SECONDS
  )
    return { type: 'epoch', timeUnit: TimeUnits.SECONDS };
  return undefined;
}

/** The kind the descriptor says a path is; `null` where it says none. */
function kindOf(
  described: DescribedField,
  spec: FieldSpec,
): FieldKindId | null {
  if (spec.elements) return 'elementMatch';
  // A yes-or-no keeps its kind under `options`: there they name its two
  // answers (「新客」「老客」), they do not make it a category.
  const types = described.types;
  if (
    !described.enum &&
    types.length === 1 &&
    types[0] === QueryValueTypes.BOOLEAN
  )
    return 'boolean';
  if (described.enum || spec.options) return 'enum';
  const temporal = described.semantic?.type;
  if (temporal === QuerySemanticTypes.TEMPORAL_DATE) return 'date';
  if (
    temporal === QuerySemanticTypes.TEMPORAL_EPOCH ||
    temporal === QuerySemanticTypes.TEMPORAL_FORMATTED
  )
    return 'datetime';
  if (types.length !== 1) return null;
  switch (types[0]) {
    case QueryValueTypes.BOOLEAN:
      return 'boolean';
    case QueryValueTypes.INTEGER:
    case QueryValueTypes.DECIMAL:
      return 'number';
    case QueryValueTypes.STRING:
      return 'string';
    default:
      return null;
  }
}

/**
 * Standard Wow snapshot and ClickHouse dataset metadata fields whose built-in
 * labels live in the default catalogues (`en` / `zhCN`), so `defineView`
 * labels them cleanly without emitting `definition.field.unlabelled` when the
 * host and descriptor leave them unnamed.
 */
const WOW_SYSTEM_FIELD_LABEL_KEYS: Readonly<Record<string, string>> = {
  aggregateId: 'label.field.aggregateId',
  tenantId: 'label.field.tenantId',
  ownerId: 'label.field.ownerId',
  spaceId: 'label.field.spaceId',
  version: 'label.field.version',
  deleted: 'label.field.deleted',
  firstEventTime: 'label.field.firstEventTime',
  lastEventTime: 'label.field.lastEventTime',
  commitTime: 'label.field.commitTime',
  'firstOperator.id': 'label.field.firstOperator.id',
  'operator.id': 'label.field.operator.id',
  aggregate_id: 'label.field.aggregateId',
  tenant_id: 'label.field.tenantId',
  owner_id: 'label.field.ownerId',
  space_id: 'label.field.spaceId',
  commit_time: 'label.field.commitTime',
};

/**
 * Built-in message keys injected by `defineView` for standard Wow snapshot
 * metadata fields. Bundled in the default UI catalogues (`en` / `zhCN`), so
 * `sayDefinition` and `admit` recognize them as known without host-supplied
 * translations.
 */
export const BUILTIN_SYSTEM_FIELD_LABEL_KEYS: ReadonlySet<string> = new Set(
  Object.values(WOW_SYSTEM_FIELD_LABEL_KEYS),
);

/**
 * Built-in localized text marker for a standard Wow system field path, or
 * `undefined` for ordinary domain fields.
 */
export function systemFieldLabel(path: string): string | undefined {
  const key = Object.prototype.hasOwnProperty.call(
    WOW_SYSTEM_FIELD_LABEL_KEYS,
    path,
  )
    ? WOW_SYSTEM_FIELD_LABEL_KEYS[path]
    : undefined;
  return key === undefined ? undefined : text(key);
}

/**
 * The host's word, else the domain's title (the summary the model declares
 * for the field), else its description, else a built-in Wow system field
 * label, else the path — the fallbacks said, since a reader would see a word
 * the host did not choose (except standard Wow snapshot metadata fields).
 */
function labelOf(
  spec: FieldSpec,
  raw: RawField | undefined,
  path: string,
  findings: Issue[],
): string {
  if (typeof spec.label === 'string' && spec.label.trim() !== '')
    return spec.label;
  const title =
    typeof raw?.title === 'string' && raw.title.trim() !== ''
      ? raw.title
      : undefined;
  const description =
    typeof raw?.description === 'string' && raw.description.trim() !== ''
      ? raw.description
      : undefined;
  if (title !== undefined || description !== undefined) {
    findings.push(
      found('definition.field.unlabelled', { field: path }, 'note'),
    );
    return title ?? description ?? path;
  }
  const builtInKey = Object.prototype.hasOwnProperty.call(
    WOW_SYSTEM_FIELD_LABEL_KEYS,
    path,
  )
    ? WOW_SYSTEM_FIELD_LABEL_KEYS[path]
    : undefined;
  if (builtInKey !== undefined) return text(builtInKey);
  findings.push(found('definition.field.unlabelled', { field: path }, 'note'));
  return path;
}

/**
 * The comparisons a path admits: its own operators, and a match over its
 * entries where it is an element the model filters by (capabilities.md,
 * `ELEMENT_MATCH` comes from `elements[]`).
 */
function operatorsOffered(
  descriptor: QueryModelDescriptor,
  described: DescribedField,
  path: string,
): ReadonlySet<string> {
  if (described.comparable === false) return new Set();
  const offered = new Set(described.operators);
  if (descriptor.elements.some(entry => entry.path === path && entry.filter))
    offered.add(FilterOperators.ELEMENT_MATCH);
  return offered;
}

/**
 * A category's values: the host's listed first, in its order and words,
 * then the rest of the descriptor's under their descriptions; one the host
 * hides left out. Where the descriptor lists none the host's list is the
 * whole of it.
 */
function optionsOf(
  spec: FieldSpec,
  described: DescribedField,
  path: string,
  findings: Issue[],
): FieldOption[] | undefined {
  const listed = listedOptions(spec.options);
  const values = described.enum;
  if (!values)
    return spec.options
      ? listed.flatMap(([value, given]) =>
          given === false ? [] : [option(value, given)],
        )
      : undefined;
  const known = new Map(values.map(entry => [String(entry.value), entry]));
  const said = new Set<string>();
  const options: FieldOption[] = [];
  for (const [value, given] of listed) {
    const key = String(value);
    const entry = known.get(key);
    if (!entry) {
      findings.push(
        found('definition.option.undescribed', { field: path, value: key }),
      );
      continue;
    }
    said.add(key);
    if (given !== false) options.push(option(entry.value, given));
  }
  for (const entry of values)
    if (!said.has(String(entry.value)))
      options.push({
        value: entry.value as FieldOption['value'],
        label: entry.description ?? String(entry.value),
      });
  return options;
}

/**
 * The host's values in the order written: a list as it is, a record in its
 * own order — which JavaScript puts integer-like keys first in, so a
 * category of numbers is written as a list.
 */
function listedOptions(
  given: FieldSpec['options'],
): (readonly [unknown, OptionSpec])[] {
  if (!given) return [];
  if (Array.isArray(given)) return given as (readonly [unknown, OptionSpec])[];
  // Own keys only: a value named like a prototype member is a value.
  return Object.keys(given).map(key => [
    key,
    (given as Readonly<Record<string, OptionSpec>>)[key],
  ]);
}

function option(
  value: unknown,
  given: Exclude<OptionSpec, false>,
): FieldOption {
  return typeof given === 'string'
    ? { value: value as FieldOption['value'], label: given }
    : { value: value as FieldOption['value'], ...given };
}
