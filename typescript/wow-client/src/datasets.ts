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
import { pastSafeIntegers, type TextNumbers } from './exactJson.js';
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
   * Such a string goes back in a filter as the number it spells. A field
   * declared to hold a string as well is read as JSON reads it, as on
   * earlier versions: a digit string read from it could be either, and one
   * written to it would change what it is compared with. The client
   * takes the fields from each descriptor it reads
   * ({@link QueryModelClient.describe}), and reads the descriptor first when
   * a read comes before any. A read whose descriptor cannot be read fails
   * with that answer, rather than read the rows rounded; where nothing
   * serves the descriptor (a 404 or 405 that names no error code), it reads as
   * earlier versions did, an integer past 2^53 rounded. `textNumbers`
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
          optional(entry.excludedKeys, texts),
      ),
    ) &&
    optional(elements, value => each(value, element => text(element.path)))
  );
}

/** The value types whose values a double may round: a whole number past 2^53. */
const EXACT_TYPES: ReadonlySet<string> = new Set(['integer']);

/**
 * A number read as its text where a double would round it, or an array of
 * them: a descriptor's types are its items', and an array of arrays of
 * numbers is not one a dataset serves.
 */
const EXACT: TextNumbers = pastSafeIntegers({ '*': pastSafeIntegers() });

/** The marks of a member path, built up path by path. */
interface Node {
  exact: boolean;
  readonly members: Map<string, Node>;
}

const node = (): Node => ({ exact: false, members: new Map() });

/**
 * The exact numbers of a dataset's records, as its descriptor declares
 * them (internal): each field, and each dynamic key's pattern, whose value
 * types hold an integer, at its logical path and at each of its aliases,
 * read as its text past ±(2^53 − 1) ({@link pastSafeIntegers}). An array of
 * elements is crossed by `'*'`, as a map's `{key}` is; an array of numbers
 * is read through its items. `undefined` when no field holds an integer.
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
  /** The node at `path`, each array crossed by its items, but at `array`. */
  const nodeAt = (path: string, array?: string): Node => {
    let at = root;
    let prefix = '';
    for (const segment of path.split('.')) {
      at = step(at, segment === '{key}' ? '*' : segment);
      prefix = prefix === '' ? segment : `${prefix}.${segment}`;
      if (arrays.has(prefix) && prefix !== array) at = step(at, '*');
    }
    return at;
  };
  const mark = (path: string) => {
    nodeAt(path).exact = true;
  };
  // A map key a pattern excludes is a field of its own, whose marks are its
  // own: none unless it is declared an integer, never the pattern's.
  for (const entry of descriptor.dynamic ?? []) {
    const at = entry.pattern.lastIndexOf('{key}');
    const map = entry.pattern.slice(0, Math.max(0, at - 1));
    for (const key of entry.excludedKeys ?? []) {
      nodeAt(
        `${entry.pattern.slice(0, at)}${key}${entry.pattern.slice(at + 5)}`,
      );
      // An element's items, each a map: the marks do not say the element is
      // an array, and a path names the key right after it, so the element
      // names the key too, with the items' own node (#9030).
      if (arrays.has(map)) {
        nodeAt(map, map).members.set(key, nodeAt(`${map}.${key}`));
      }
    }
  }
  // A field that may also hold a string is left as JSON reads it: a digit
  // string read from it could be either, and one written to it would change
  // what it is compared with.
  const exact = (types: readonly string[]) =>
    types.some(type => EXACT_TYPES.has(type)) && !types.includes('string');
  for (const field of descriptor.fields) {
    if (!exact(field.types)) continue;
    mark(field.path);
    // A query may name the field by an alias, which the server reads as its
    // path: a filter's operand or a group's key on it is exact too.
    for (const alias of field.aliases ?? []) mark(alias);
  }
  for (const entry of descriptor.dynamic ?? []) {
    if (exact(entry.types)) mark(entry.pattern);
  }
  return root.members.size === 0 ? undefined : members(root);
}

function step(at: Node, name: string): Node {
  let next = at.members.get(name);
  if (next === undefined) {
    next = node();
    at.members.set(name, next);
  }
  return next;
}

/** A node's marks: its members', and a number of its own read as its text. */
function marks(at: Node): TextNumbers {
  if (at.members.size === 0) return at.exact ? EXACT : {};
  return at.exact ? pastSafeIntegers(members(at)) : members(at);
}

function members(at: Node): Record<string, TextNumbers> {
  return Object.fromEntries(
    [...at.members].map(([name, child]) => [name, marks(child)]),
  );
}
