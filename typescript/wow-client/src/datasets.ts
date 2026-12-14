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
  DescriptorResult,
  QueryModelDescriptor,
} from './dsl/descriptor.js';
import {
  pastDoubles,
  pastSafeIntegers,
  textNumbersMap,
  type TextNumbers,
} from './exactJson.js';
import { marksNumberAt } from './numberPaths.js';
import { WowProblemError } from './problem.js';
import {
  pathSegment,
  type RequestOptions,
  send,
  type WowClientOptions,
} from './http.js';
import {
  invalidQueryAnswer,
  QueryModelClient,
  readQueryJson,
} from './queries.js';
import type { ShapeField } from './streams.js';
import type { DatasetList } from './wire.js';

/**
 * The datasets of a Wow service: registered at run
 * time, so not in the Manifest. Lists those the caller sees and queries
 * each as a snapshot model is queried.
 *
 * @experimental
 */
export class DatasetClient {
  /** @param options - How the service is reached */
  constructor(private readonly options: WowClientOptions = {}) {}

  /** The datasets the caller sees, by name. */
  async list(options?: RequestOptions): Promise<DatasetList> {
    const answer = await send(this.options, {
      method: 'GET',
      path: '/wow/dataset',
      numbers: {},
      options,
    });
    return readQueryJson<DatasetList>(
      answer,
      'dataset list',
      DATASET_LIST_FIELDS,
    );
  }

  /**
   * The query client of the dataset `context.dataset`. A dataset is
   * registered at run time, so no Manifest declares its rows' exact numbers:
   * its descriptor does. Without `textNumbers`, the client reads a value of
   * an integer field its descriptor declares as its digits, a `string`, when
   * `Number.isSafeInteger` refuses it (past ±(2^53 − 1)), and as the `number`
   * it is otherwise (#8975): one column may hold both, and none is rounded.
   * A value of a decimal field (a `Decimal`, and a float, which a source
   * writes as its shortest text) is its exact text, in plain digits with its
   * scale, where a double does not hold it, and the `number` it is otherwise
   * (#9023). Such a string goes back in a filter as the number it spells; a
   * `MIN`, `MAX` or `SUM` of a decimal field is a `number`. A field
   * declared to hold a string as well is read as JSON reads it, as on
   * earlier versions: a digit string read from it could be either, and one
   * written to it would change what it is compared with. The client
   * takes the fields from each descriptor it reads
   * ({@link QueryModelClient.describe}), and reads the descriptor first when
   * a read comes before any. A read whose descriptor cannot be read fails
   * with that answer, rather than read the rows rounded; where nothing
   * serves the descriptor (a 404 or 405 that names no error code), it reads as
   * earlier versions did, an integer past 2^53 and a decimal past a double
   * rounded. `textNumbers`
   * given, the client reads with those alone, and `{}` reads every number as
   * JSON does.
   *
   * @typeParam R - The row's type.
   * @typeParam FIELDS - The dataset's field paths.
   * @param textNumbers - The exact numbers of each row ({@link TextNumbers})
   *   in place of its descriptor's
   */
  dataset<R = Record<string, unknown>, FIELDS extends string = string>(
    context: string,
    dataset: string,
    textNumbers?: TextNumbers,
  ): QueryModelClient<R, FIELDS> {
    const path = `/wow/dataset/${pathSegment(context, 'The context')}/${pathSegment(dataset, 'The dataset')}/query`;
    return textNumbers === undefined
      ? new DescribedQueryClient<R, FIELDS>(path, this.options)
      : new QueryModelClient<R, FIELDS>(path, this.options, textNumbers);
  }
}

const DATASET_LIST_FIELDS: readonly ShapeField[] = [
  ['datasets', 'array', Array.isArray],
];

/**
 * A dataset's query client whose rows' exact numbers are its descriptor's:
 * taken from each descriptor it reads, and read first when a read comes
 * before any. A describe that answers "not modified" before any descriptor
 * was read leaves them unknown, and the next read reads it whole. Where
 * nothing serves the descriptor (a gateway that routes only the query), the
 * client reads without marks, as earlier versions did.
 */
class DescribedQueryClient<R, FIELDS extends string> extends QueryModelClient<
  R,
  FIELDS
> {
  /** The marks of the last descriptor read; `null` until one is. */
  private described: TextNumbers | undefined | null = null;

  override async describe(
    version?: string,
    options?: RequestOptions,
  ): Promise<DescriptorResult> {
    let result: DescriptorResult;
    try {
      result = await super.describe(version, options);
    } catch (error) {
      // Not served before any descriptor was read: read without marks, and
      // do not ask again. Once one was read, a failed re-read keeps its marks.
      if (unserved(error) && this.described === null)
        this.described = undefined;
      throw error;
    }
    if (!result.notModified) {
      // Its fields say which numbers are exact: a descriptor without them
      // cannot be read, as one without a model cannot.
      if (!markable(result.descriptor)) {
        throw invalidQueryAnswer(
          'describe',
          'its fields, their paths or their types are missing.',
        );
      }
      this.described = descriptorNumbers(result.descriptor);
    }
    return result;
  }

  override readsNumberExactly(path: string): boolean {
    return marksNumberAt(this.described ?? undefined, path);
  }

  protected override async recordMarks(
    options?: RequestOptions,
  ): Promise<TextNumbers | undefined> {
    // Each read before the first descriptor reads it, in the read's own
    // scope and cancelled by its own signal.
    if (this.described === null) {
      try {
        await this.describe(undefined, options);
      } catch (error) {
        if (!unserved(error)) throw error;
      }
    }
    return this.described ?? undefined;
  }
}

/**
 * Whether a descriptor read failed because nothing serves it: a 404 or 405
 * with no Wow code, as a gateway answers a method or route it does not pass
 * on. A Wow service answers its own refusals with a code, and those, a 5xx
 * and a failure no server answered still fail the read.
 */
function unserved(error: unknown): boolean {
  return (
    error instanceof WowProblemError &&
    (error.status === 404 || error.status === 405) &&
    error.code === undefined
  );
}

/**
 * Whether `descriptor` holds what its records' marks are read from, as
 * Wow writes it: each field's path and types (and its aliases and scope
 * where it has them), each dynamic entry's pattern and types, each
 * element's path.
 */
function markable(descriptor: unknown): boolean {
  const { fields, dynamic, elements } = descriptor as Record<string, unknown>;
  const text = (value: unknown) => typeof value === 'string';
  const texts = (value: unknown) => Array.isArray(value) && value.every(text);
  const slots = (value: unknown) => Array.isArray(value) && value.every(texts);
  // An absent member may be left out or written `null`: neither fails it.
  const optional = (value: unknown, check: (value: unknown) => boolean) =>
    value === undefined || value === null || check(value);
  const each = (
    value: unknown,
    check: (entry: Record<string, unknown>) => boolean,
  ) =>
    Array.isArray(value) &&
    value.every(
      entry => typeof entry === 'object' && entry !== null && check(entry),
    );
  return (
    each(
      fields,
      field =>
        text(field.path) &&
        texts(field.types) &&
        optional(field.aliases, texts) &&
        optional(field.scope, text),
    ) &&
    optional(dynamic, value =>
      each(
        value,
        entry =>
          text(entry.pattern) &&
          texts(entry.types) &&
          optional(entry.excludedKeys, slots),
      ),
    ) &&
    optional(elements, value => each(value, element => text(element.path)))
  );
}

/**
 * The marks of a member path, built up path by path: whether its own value
 * may be an integer a double would round (past 2^53, {@link pastSafeIntegers})
 * or a decimal a double does not hold ({@link pastDoubles}), its named members
 * and array items (`'*'`), and its dynamic map values (`map`, `{key}`).
 */
interface Node {
  integers: boolean;
  doubles: boolean;
  readonly members: Map<string, Node>;
  map?: Node;
}

const node = (): Node => ({
  integers: false,
  doubles: false,
  members: new Map(),
});

/**
 * The exact numbers of a dataset's records, as its descriptor declares
 * them (internal): each field, and each dynamic key's pattern, whose value
 * types hold an integer or a decimal, at its logical path and at each of
 * its aliases. An integer is read as its text past ±(2^53 − 1)
 * ({@link pastSafeIntegers}, #8975); a decimal where a double does not hold
 * it ({@link pastDoubles}, #9023), which a float a source writes as its
 * shortest text never is. An array of elements is crossed by `'*'`; a map's
 * `{key}` is marked with {@link textNumbersMap} (#9030), so filters and
 * aggregations on a key path stay exact without mistaking an array's items
 * for a map. `undefined` when no field holds either.
 */
export function descriptorNumbers(
  descriptor: QueryModelDescriptor,
): TextNumbers | undefined {
  const arrays = new Set<string>(
    (descriptor.elements ?? []).map(element => element.path),
  );
  for (const field of descriptor.fields) {
    if (typeof field.scope === 'string') arrays.add(field.scope);
  }
  const root = node();
  const nodeAt = (path: string): Node => {
    let at = root;
    let prefix = '';
    for (const segment of path.split('.')) {
      at = segment === '{key}' ? mapStep(at) : step(at, segment);
      prefix = prefix === '' ? segment : `${prefix}.${segment}`;
      if (arrays.has(prefix)) at = step(at, '*');
    }
    return at;
  };
  const mark = (path: string, types: readonly string[]) => {
    const at = nodeAt(path);
    at.integers ||= types.includes('integer');
    at.doubles ||= types.includes('decimal');
  };
  // A field that may also hold a string is left as JSON reads it: a digit
  // string read from it could be either, and one written to it would change
  // what it is compared with.
  const exact = (types: readonly string[]) =>
    (types.includes('integer') || types.includes('decimal')) &&
    !types.includes('string');
  // A map key a pattern excludes at one `{key}` slot is a field of its own,
  // whose marks are its own: none unless it is declared a number, never the
  // pattern's (#9162).
  for (const entry of descriptor.dynamic ?? []) {
    if (!exact(entry.types) || !entry.excludedKeys?.length) continue;
    const segments = entry.pattern.split('.');
    let slot = 0;
    for (let index = 0; index < segments.length; index++) {
      if (segments[index] !== '{key}') continue;
      const keys = entry.excludedKeys[slot++];
      if (!keys?.length) continue;
      const prefix = segments.slice(0, index);
      for (const key of keys) {
        nodeAt([...prefix, key].join('.'));
      }
    }
  }
  for (const field of descriptor.fields) {
    if (!exact(field.types)) continue;
    mark(field.path, field.types);
    // A query may name the field by an alias, which the server reads as its
    // path: a filter's operand or a group's key on it is exact too.
    for (const alias of field.aliases ?? []) mark(alias, field.types);
  }
  for (const entry of descriptor.dynamic ?? []) {
    if (exact(entry.types)) mark(entry.pattern, entry.types);
  }
  return root.members.size === 0 && root.map === undefined
    ? undefined
    : marks(root);
}

function step(at: Node, name: string): Node {
  let next = at.members.get(name);
  if (next === undefined) {
    next = node();
    at.members.set(name, next);
  }
  return next;
}

function mapStep(at: Node): Node {
  if (at.map === undefined) at.map = node();
  return at.map;
}

/**
 * A node's marks: its members' and dynamic map values', and a number of its
 * own read as its text where a double would change it. A leaf's are its
 * items' too: a descriptor's types are an array's items', and an array of
 * arrays of numbers is not one a dataset serves.
 */
function marks(at: Node): TextNumbers {
  if (at.members.size === 0 && at.map === undefined) {
    return at.integers || at.doubles ? own(at, { '*': own(at, {}) }) : {};
  }
  const named = members(at);
  const compound =
    at.map === undefined ? named : textNumbersMap(marks(at.map), named);
  return own(at, compound as Record<string, TextNumbers>);
}

/** `members`, with the kinds of number `at` reads as its text. */
function own(at: Node, members: Record<string, TextNumbers>): TextNumbers {
  const doubles = at.doubles ? pastDoubles(members) : members;
  return at.integers
    ? pastSafeIntegers(doubles as Record<string, TextNumbers>)
    : doubles;
}

function members(at: Node): Record<string, TextNumbers> {
  return Object.fromEntries(
    [...at.members].map(([name, child]) => [name, marks(child)]),
  );
}
