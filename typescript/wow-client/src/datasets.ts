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
   * Such a string goes back in a filter as the number it spells. The client
   * takes the fields from each descriptor it reads
   * ({@link QueryModelClient.describe}), and reads the descriptor first when
   * a read comes before any. A read whose descriptor cannot be read fails
   * with that answer, rather than read the rows rounded. `textNumbers`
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
 * was read leaves them unknown, and the next read reads it whole.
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
    const result = await super.describe(version, options);
    if (!result.notModified) {
      // Its fields say which numbers are exact: a descriptor without them
      // cannot be read, as one without a model cannot.
      const { fields, dynamic } = result.descriptor as {
        fields?: unknown;
        dynamic?: unknown;
      };
      const typed = (entry: unknown) =>
        Array.isArray((entry as { types?: unknown } | null)?.types);
      if (
        !Array.isArray(fields) ||
        !fields.every(typed) ||
        (dynamic !== undefined &&
          (!Array.isArray(dynamic) ||
            !dynamic.every(
              entry =>
                typed(entry) &&
                typeof (entry as { pattern?: unknown }).pattern === 'string',
            )))
      ) {
        throw invalidQueryAnswer(
          'describe',
          'its fields and their types are missing.',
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
    if (this.described === null) await this.describe(undefined, options);
    return this.described ?? undefined;
  }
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
    if (field.scope !== undefined) arrays.add(field.scope);
  }
  const root = node();
  const nodeAt = (path: string): Node => {
    let at = root;
    let prefix = '';
    for (const segment of path.split('.')) {
      at = step(at, segment === '{key}' ? '*' : segment);
      prefix = prefix === '' ? segment : `${prefix}.${segment}`;
      if (arrays.has(prefix)) at = step(at, '*');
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
    for (const key of entry.excludedKeys ?? []) {
      nodeAt(
        `${entry.pattern.slice(0, at)}${key}${entry.pattern.slice(at + 5)}`,
      );
    }
  }
  for (const field of [
    ...descriptor.fields,
    ...(descriptor.dynamic ?? []).map(entry => ({
      ...entry,
      path: entry.pattern,
    })),
  ]) {
    // A field that may also hold a string is left as JSON reads it: a digit
    // string read from it could be either, and one written to it would
    // change what it is compared with.
    if (
      field.types.some(type => EXACT_TYPES.has(type)) &&
      !field.types.includes('string')
    ) {
      mark(field.path);
      // A query may name the field by an alias, which the server reads as
      // its path: a filter's operand or a group's key on it is exact too.
      for (const alias of 'aliases' in field ? field.aliases : []) {
        mark(alias);
      }
    }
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
