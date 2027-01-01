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
import { textNumbersFromDescriptor } from './descriptorNumbers.js';
import type { TextNumbers } from './exactJson.js';
import { servicePath } from './datasetPath.js';
import { marksNumberAt } from './numberPaths.js';
import { WowProblemError } from './problem.js';
import {
  type QueryOptions,
  type ReadFreshness,
  withoutFreshness,
} from './freshness.js';
import {
  entityTag,
  pathSegment,
  type RequestOptions,
  send,
  type WowClientOptions,
  WowHeaders,
} from './http.js';
import { ON_DESCRIBE_ANSWER, QueryModelClient } from './queries.js';
import { invalidQueryAnswer, readQueryJson } from './queryAnswers.js';
import type { ShapeField } from './streams.js';
import type { DatasetEntry, DatasetList } from './wire.js';

/**
 * Options for listing datasets (`GET /wow/dataset`).
 */
export interface DatasetListOptions extends RequestOptions {
  /** Optional discovery tag filter (`?tag=<tag>`). */
  readonly tag?: string;
}

/**
 * Conditional read result of `GET /wow/dataset` (`ETag` / `304`): the dataset
 * list and its current entity tag, or `notModified` when the caller's version
 * is still current.
 */
export type DatasetListResult =
  | {
      readonly notModified: false;
      readonly version?: string;
      readonly list: DatasetList;
    }
  | {
      readonly notModified: true;
      readonly version: string;
    };

/**
 * Identifies a dataset to open with {@link DatasetClient.open}: either a
 * {@link DatasetEntry} (whose authoritative `path` is used verbatim,
 * preserving federated BFF prefixes) or a `{ context, dataset }` pair.
 */
export type DatasetTarget =
  | Pick<DatasetEntry, 'path'>
  | { readonly context: string; readonly dataset: string };

/**
 * Result of {@link DatasetClient.open}: the dataset's capability descriptor,
 * its `ETag` version when provided, and a query client pre-configured via
 * {@link QueryModelClient.withDescriptor}.
 */
export interface DatasetOpenResult<
  R = Record<string, unknown>,
  FIELDS extends string = string,
> {
  readonly descriptor: QueryModelDescriptor;
  readonly version?: string;
  readonly client: QueryModelClient<R, FIELDS>;
}

/**
 * The datasets of a Wow service: registered at run
 * time, so not in the Manifest. Lists those the caller sees and queries
 * each as a snapshot model is queried.
 */
export class DatasetClient {
  /** @param options - How the service is reached */
  constructor(private readonly options: WowClientOptions = {}) {}

  /**
   * The datasets the caller sees, optionally filtered by `options.tag`
   * (`GET /wow/dataset?tag=<tag>`), and the upstreams a federated dataset BFF
   * could not list ({@link DatasetList.missing}).
   */
  async list(options?: DatasetListOptions): Promise<DatasetList> {
    const answer = await send(this.options, {
      method: 'GET',
      path: '/wow/dataset',
      ...(options?.tag ? { query: { tag: options.tag } } : {}),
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
   * Lists the datasets the caller sees, conditionally on a previously held
   * `ETag` `version` (`If-None-Match`): a 304 response answers `notModified`.
   * A listing that misses an upstream has no `version`.
   */
  async listTagged(
    version?: string,
    options?: DatasetListOptions,
  ): Promise<DatasetListResult> {
    const answer = await send(this.options, {
      method: 'GET',
      path: '/wow/dataset',
      ...(options?.tag ? { query: { tag: options.tag } } : {}),
      headers: {
        [WowHeaders.IF_NONE_MATCH]:
          version === undefined ? undefined : `"${version}"`,
      },
      numbers: {},
      options,
      notModified: true,
    });
    const tag = entityTag(answer.response);
    if (answer.response.status === 304) {
      return { notModified: true, version: tag ?? version ?? '' };
    }
    const list = await readQueryJson<DatasetList>(
      answer,
      'dataset list',
      DATASET_LIST_FIELDS,
    );
    return {
      notModified: false,
      ...(tag === undefined || list.missing?.length ? {} : { version: tag }),
      list,
    };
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
   * (#9023). Fields declaring `exactNumber: true` always read as exact text.
   * A `MIN`, `MAX` or `SUM` of an integer or a decimal field is read as a
   * value of the field is, but for an `exactNumber: true` one's, a `number`
   * where one holds it. Such a string goes back in a filter as the number it
   * spells. A field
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

  /**
   * Returns a query client bound directly to `entry.path`, treating `path` as
   * the authoritative route (supporting federated BFF rewritten prefixes such
   * as `/api/datasets/{upstream}/wow/dataset/{context}/{dataset}/query`).
   *
   * @typeParam R - The row's type.
   * @typeParam FIELDS - The dataset's field paths.
   * @param entry - A {@link DatasetEntry} (or `{ path }`) from `list()`
   * @param textNumbers - Explicit exact-number marks in place of descriptor inference
   */
  fromEntry<R = Record<string, unknown>, FIELDS extends string = string>(
    entry: Pick<DatasetEntry, 'path'>,
    textNumbers?: TextNumbers,
  ): QueryModelClient<R, FIELDS> {
    const path = servicePath(entry.path, 'Dataset entry path');
    return textNumbers === undefined
      ? new DescribedQueryClient<R, FIELDS>(path, this.options)
      : new QueryModelClient<R, FIELDS>(path, this.options, textNumbers);
  }

  /**
   * Opens a dataset in one step: fetches its capability descriptor (`describe`)
   * and returns `{ descriptor, version?, client }` where `client` has
   * {@link QueryModelClient.withDescriptor} already applied.
   *
   * @typeParam R - The row's type.
   * @typeParam FIELDS - The dataset's field paths.
   * @param target - A {@link DatasetEntry} (preserving BFF `path`) or `{ context, dataset }`
   * @param options - Request options forwarded to `describe()`
   */
  async open<R = Record<string, unknown>, FIELDS extends string = string>(
    target: DatasetTarget,
    options?: RequestOptions,
  ): Promise<DatasetOpenResult<R, FIELDS>> {
    const raw =
      'path' in target
        ? this.fromEntry<R, FIELDS>(target)
        : this.dataset<R, FIELDS>(target.context, target.dataset);
    const described = await raw.describe(undefined, options);
    if (described.notModified) {
      throw invalidQueryAnswer(
        'describe',
        'received 304 Not Modified without If-None-Match.',
      );
    }
    return {
      descriptor: described.descriptor,
      ...(described.version === undefined
        ? {}
        : { version: described.version }),
      client: raw.withDescriptor(described.descriptor),
    };
  }
}

const DATASET_LIST_FIELDS: readonly ShapeField[] = [
  ['datasets', 'array', Array.isArray],
  [
    'missing',
    'array of strings',
    value =>
      Array.isArray(value) && value.every(name => typeof name === 'string'),
    true,
  ],
];

/**
 * A dataset's query client whose rows' exact numbers are its descriptor's:
 * taken from each descriptor it reads, and read first when a read comes
 * before any. A describe that answers "not modified" of a descriptor other than
 * the one the marks are of leaves them unknown, and the next read reads it
 * whole. Of describes that overlap, the one asked for last decides, in
 * whichever order they are answered. Where nothing ever served the descriptor
 * (a gateway that routes only the query), the client reads without marks, as
 * earlier versions did.
 */
class DescribedQueryClient<R, FIELDS extends string> extends QueryModelClient<
  R,
  FIELDS
> {
  /** The marks of the last descriptor read; `null` while they are unknown. */
  private described: TextNumbers | undefined | null = null;
  /** The version of the descriptor {@link described} is of, when it had one. */
  private version: string | undefined;
  /** How many describes were asked for: each one's turn. */
  private asked = 0;
  /** The latest turn whose answer {@link described} and {@link version} follow. */
  private answered = 0;
  /** Whether a describe was ever answered 200 or 304, one that cannot be read too. */
  private served = false;
  /** How many describes are currently in flight. */
  private inflight = 0;
  /** Wakeups for readers waiting on an in-flight describe to finish. */
  private readonly waiters = new Set<() => void>();

  override async describe(
    version?: string,
    options?: QueryOptions,
  ): Promise<DescriptorResult> {
    let freshness: ReadFreshness | undefined;
    const inner = {
      ...(options?.onFreshness === undefined
        ? options
        : {
            ...withoutFreshness(options),
            onFreshness: (value: ReadFreshness) => {
              freshness = value;
            },
          }),
      [ON_DESCRIBE_ANSWER]: () => this.foundServed(),
    } as QueryOptions;
    const turn = ++this.asked;
    this.inflight++;
    let result: DescriptorResult;
    try {
      result = await super.describe(version, inner);
      if (result.notModified) {
        if (turn > this.answered) {
          this.answered = turn;
          // Current is the version the caller holds, not the one read here.
          if (this.version === undefined || result.version !== this.version) {
            this.described = null;
            this.version = undefined;
          }
        }
      } else {
        // Its fields say which numbers are exact: a descriptor without them
        // cannot be read, as one without a model cannot.
        if (!markable(result.descriptor)) {
          throw invalidQueryAnswer(
            'describe',
            'its fields, their paths or their types are missing.',
          );
        }
        if (turn > this.answered) {
          this.described = textNumbersFromDescriptor(result.descriptor);
          this.version = result.version;
          this.answered = turn;
        }
      }
    } catch (error) {
      // The caller's own reason, which may be another request's 404.
      if (options?.signal?.aborted) throw error;
      // Not served before any describe was answered: read without marks, and
      // do not ask again. Once one was, a 304 or one whose head arrived too, a
      // failed re-read keeps what is known. Its turn is not counted: an earlier
      // one may still bring marks.
      if (unserved(error) && !this.served && this.described === null)
        this.described = undefined;
      throw error;
    } finally {
      this.inflight--;
      this.wakeWaiters();
    }
    if (freshness !== undefined) {
      options?.onFreshness?.(freshness);
    }
    return result;
  }

  /** Wakes every reader waiting on an in-flight describe to finish. */
  private wakeWaiters(): void {
    for (const wake of this.waiters) wake();
    this.waiters.clear();
  }

  /**
   * Notes that something serves the descriptor: no 404, whether it came before
   * or comes after, then has the client read without marks.
   */
  private foundServed(): void {
    this.served = true;
    // With no answer counted, a 404 alone left them so: the next read asks again.
    if (this.answered === 0 && this.described === undefined)
      this.described = null;
  }

  override readsNumberExactly(path: string): boolean {
    return marksNumberAt(this.described ?? undefined, path);
  }

  protected override async recordMarks(
    options?: QueryOptions,
  ): Promise<TextNumbers | undefined> {
    // Each read before the first descriptor reads it, in the read's own
    // scope and cancelled by its own signal, without firing the query's onFreshness.
    // Again when a later describe answered first and left the marks unknown,
    // and never before any concurrent describe still in flight has settled.
    while (
      this.described === null ||
      (this.described === undefined && this.answered === 0 && this.inflight > 0)
    ) {
      if (this.described === undefined) {
        await waitWake(this.waiters, options?.signal);
        continue;
      }
      try {
        const read = await this.describe(undefined, withoutFreshness(options));
        if (read.notModified) {
          throw invalidQueryAnswer(
            'describe',
            'received 304 Not Modified without If-None-Match.',
          );
        }
      } catch (error) {
        // The caller's own reason, which may be another request's 404.
        if (options?.signal?.aborted) throw error;
        // Wait for in-flight describes to settle without starting new ones.
        while (
          unserved(error) &&
          this.described === null &&
          this.inflight > 0
        ) {
          await waitWake(this.waiters, options?.signal);
        }
        // Marks a describe left unknown stay so: to read without would round.
        if (!unserved(error) || this.described === null) throw error;
      }
    }
    return this.described ?? undefined;
  }
}

/**
 * Waits until `waiters` is signalled by any finishing describe, or rejects at
 * once with `signal`'s reason if it aborts first.
 */
async function waitWake(
  waiters: Set<() => void>,
  signal: AbortSignal | undefined,
): Promise<void> {
  if (signal?.aborted) throw signal.reason;
  let wake!: () => void;
  let onAbort: (() => void) | undefined;
  try {
    await new Promise<void>((resolve, reject) => {
      wake = resolve;
      waiters.add(wake);
      if (signal !== undefined) {
        onAbort = () => reject(signal.reason);
        signal.addEventListener('abort', onAbort, { once: true });
      }
    });
  } finally {
    waiters.delete(wake);
    if (onAbort !== undefined) signal?.removeEventListener('abort', onAbort);
  }
}

/**
 * Whether a descriptor read failed because nothing serves it: a 404 or 405
 * with no code, as a gateway answers a method or route it does not pass on.
 * A Wow service answers its own refusals with a code, and those, a 5xx and a
 * failure no server answered still fail the read. So does a gateway's own
 * code: to read without marks rounds an integer past 2^53 with nothing to
 * tell it by.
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
        optional(field.scope, text) &&
        optional(field.exactNumber, value => typeof value === 'boolean'),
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
