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

import { type RequestOptions, send, type WowClientOptions } from './http.js';
import { WowProblemError } from './problem.js';
import { WowRequestError } from './requestError.js';
import { sanitizeCause } from './sanitizeError.js';
import type {
  AggregateManifest,
  CommandManifest,
  ContextManifest,
  Manifest,
  ServiceRouteManifest,
} from './manifestTypes.js';

export type * from './manifestTypes.js';

/** Whether a command creates its aggregate. */
export type Creation = CommandManifest['creation'];

/**
 * A command as a {@link RoutingManifest} lists it: its name, former names and
 * routes, and the property of its body that names its aggregate, for a command
 * whose body does (`idProperty`).
 */
export type RoutingCommand = Pick<CommandManifest, 'name' | 'routes'> &
  Partial<Pick<CommandManifest, 'aliases' | 'idProperty'>>;

/** A service route as a {@link RoutingManifest} lists it: its name and its route. */
export type RoutingServiceRoute = Pick<ServiceRouteManifest, 'name' | 'route'>;

/**
 * What a `CommandClient` reads of a Manifest to send a command: each
 * context's aggregates and their commands with their routes, and the context's
 * own system commands; and what a `ServiceRoutes` reads to call a service
 * route: the context's routes. A whole {@link Manifest} is one; a generated
 * client carries its service's as data (`manifest.ts`), with no schema.
 */
export interface RoutingManifest extends Pick<Manifest, 'format' | 'requires'> {
  readonly contexts: readonly (Pick<ContextManifest, 'name' | 'requires'> & {
    readonly aggregates?: readonly (Pick<
      AggregateManifest,
      'name' | 'requires'
    > & {
      readonly commands?: readonly RoutingCommand[];
    })[];
    readonly commands?: readonly RoutingCommand[];
    readonly routes?: readonly RoutingServiceRoute[];
  })[];
}

/** The format of the Manifest this client reads. */
export const MANIFEST_FORMAT = 1;

/**
 * The markers of a `requires` this client understands, on the Manifest, a
 * context or an aggregate, as the Kotlin reader's `ManifestFeatures`: none
 * yet.
 */
export const MANIFEST_FEATURES: ReadonlySet<string> = new Set<string>();

/**
 * Checks that this client can read `manifest`: its format, and every marker
 * it requires, on the Manifest, on each context and on each aggregate. A
 * marker this client does not understand refuses the whole Manifest, wherever
 * it stands.
 *
 * @param manifest - The Manifest
 * @throws TypeError naming what this client does not understand and where
 */
export function checkManifest<M extends RoutingManifest>(manifest: M): M {
  if (manifest.format !== MANIFEST_FORMAT) {
    throw new WowRequestError(
      `The Manifest is of format ${manifest.format}; this client reads format ${MANIFEST_FORMAT}.`,
    );
  }
  checkRequires('The Manifest', manifest.requires);
  for (const context of manifest.contexts) {
    checkRequires(`The context ${context.name}`, context.requires);
    for (const aggregate of context.aggregates ?? []) {
      checkRequires(
        `The aggregate ${context.name}.${aggregate.name}`,
        aggregate.requires,
      );
    }
  }
  return manifest;
}

/** Refuses the markers of `where` this client does not understand. */
function checkRequires(
  where: string,
  requires: readonly string[] | undefined,
): void {
  const unknown = [
    ...new Set(
      (requires ?? []).filter(marker => !MANIFEST_FEATURES.has(marker)),
    ),
  ].sort();
  if (unknown.length > 0) {
    throw new WowRequestError(
      `${where} requires ${unknown.join(', ')}, which this client does not understand: use a newer @ahoo-wang/wow-client.`,
    );
  }
}

/**
 * How long one read of `GET /wow/manifest` (head and body) may take before it
 * is aborted (30 s; internal, #8437).
 */
export const MANIFEST_TIMEOUT_MS = 30_000;

/**
 * The service's Manifest, `GET /wow/manifest`, authorized as any API.
 *
 * A service whose public port serves no Manifest (its
 * `wow.http.manifest.enabled` is off, the default there) answers `404`, and
 * the error says how a client routes without it: the routing Manifest a
 * generated client carries, or the service serving its own.
 *
 * @param client - How the service is reached
 * @param options - Headers and cancellation
 */
export async function fetchManifest(
  client: WowClientOptions = {},
  options?: RequestOptions,
): Promise<Manifest> {
  if (options?.signal?.aborted) throw options.signal.reason;
  const abort = new AbortController();
  let rejectTimeout!: (error: Error) => void;
  const timedOut = new Promise<never>((_, reject) => {
    rejectTimeout = reject;
  });
  timedOut.catch(() => undefined);
  const timer = setTimeout(() => {
    const error = new Error(
      `The service's Manifest (GET /wow/manifest) was not answered within ${MANIFEST_TIMEOUT_MS} ms.`,
    );
    rejectTimeout(error);
    abort.abort(error);
  }, MANIFEST_TIMEOUT_MS);
  (timer as { unref?: () => void }).unref?.();
  const fetched = fetchManifestRaw(client, options, abort);
  fetched.catch(() => undefined);
  try {
    return await Promise.race([fetched, timedOut]);
  } finally {
    clearTimeout(timer);
  }
}

async function fetchManifestRaw(
  client: WowClientOptions,
  options: RequestOptions | undefined,
  abort: AbortController,
): Promise<Manifest> {
  const sending =
    options?.signal === undefined
      ? { abortController: abort }
      : {
          options: {
            ...options,
            signal: AbortSignal.any([options.signal, abort.signal]),
          },
        };
  let answer: Awaited<ReturnType<typeof send>>;
  try {
    answer = await send(client, {
      method: 'GET',
      path: '/wow/manifest',
      numbers: {},
      ...(options === undefined ? {} : { options }),
      ...sending,
    });
  } catch (error) {
    throw unserved(error);
  }
  return checkManifest(await answer.json<Manifest>());
}

/** What a client given no Manifest does when the service serves none. */
const MANIFEST_NOT_SERVED =
  'The service serves no Manifest (GET /wow/manifest answered 404): give the client the routing Manifest a generated client carries (its `manifest` option), or have the service serve its own (`wow.http.manifest.enabled: true`).';

/**
 * The error of a Manifest read that failed with `error`: a `404` says what
 * to do instead (D485 ③), the problem's status and code kept and the
 * service's own answer as its cause; any other is the read's as it came.
 */
function unserved(error: unknown): unknown {
  if (!(error instanceof WowProblemError) || error.status !== 404) return error;
  return new WowProblemError(
    { ...error.problem, detail: MANIFEST_NOT_SERVED },
    { cause: error },
  );
}

interface SharedRead {
  readonly promise: Promise<RoutingManifest>;
  readonly cancel: () => void;
  waiters: number;
  settled: boolean;
}

/**
 * The Manifest a client routes by (internal): the one it was given, or the
 * service's, read once for every caller and read again by the next caller
 * after a read that failed, timed out, or was abandoned by every caller.
 */
export class ManifestSource {
  private fixed: Promise<RoutingManifest> | undefined;
  private shared: SharedRead | undefined;

  /**
   * @param client - How the service is reached
   * @param manifest - The Manifest given; without it the service's is read
   */
  constructor(
    private readonly client: WowClientOptions,
    manifest?: RoutingManifest,
  ) {
    this.fixed =
      manifest === undefined
        ? undefined
        : Promise.resolve(checkManifest(manifest));
  }

  /**
   * The Manifest, for one caller. The read is shared and bounded by
   * {@link MANIFEST_TIMEOUT_MS}, but each caller's wait is its own: it ends
   * with the caller's `signal`, rejecting with its reason while the read goes
   * on for the others; when every waiter gives up, or when the read fails or
   * times out, the shared read is aborted and cleared so the next caller
   * starts fresh. A read that fails rejects each caller with an error of its
   * own, so each carries the request id of its own command.
   *
   * @param signal - Cancels this caller's wait
   */
  read(signal?: AbortSignal): Promise<RoutingManifest> {
    if (signal?.aborted) return Promise.reject(signal.reason);
    if (this.fixed !== undefined) return this.fixed;
    const entry = (this.shared ??= this.startRead());
    entry.waiters++;
    return new Promise((resolve, reject) => {
      let done = false;
      const finish = () => {
        if (done) return false;
        done = true;
        signal?.removeEventListener('abort', abort);
        return true;
      };
      const abort = () => {
        if (!finish()) return;
        entry.waiters--;
        if (entry.waiters === 0 && !entry.settled) {
          if (this.shared === entry) this.shared = undefined;
          entry.cancel();
        }
        reject(signal!.reason);
      };
      signal?.addEventListener('abort', abort, { once: true });
      entry.promise.then(
        manifest => {
          if (!finish()) return;
          resolve(manifest);
        },
        (error: unknown) => {
          if (!finish()) return;
          reject(ownFailure(error));
        },
      );
    });
  }

  private startRead(): SharedRead {
    const abort = new AbortController();
    let rejectTimeout!: (error: Error) => void;
    const timedOut = new Promise<never>((_, reject) => {
      rejectTimeout = reject;
    });
    timedOut.catch(() => undefined);
    const fetched = fetchManifestRaw(this.client, undefined, abort);
    fetched.catch(() => undefined);

    const entry: SharedRead = {
      waiters: 0,
      settled: false,
      cancel: () => {
        entry.settled = true;
        clearTimeout(timer);
        abort.abort(
          new Error(
            "The service's Manifest (GET /wow/manifest) read was abandoned.",
          ),
        );
      },
      promise: Promise.race([fetched, timedOut]).then(
        manifest => {
          entry.settled = true;
          clearTimeout(timer);
          if (this.shared === entry) {
            this.fixed = Promise.resolve(manifest);
            this.shared = undefined;
          }
          return manifest;
        },
        (error: unknown) => {
          entry.settled = true;
          clearTimeout(timer);
          if (this.shared === entry) this.shared = undefined;
          throw error;
        },
      ),
    };
    entry.promise.catch(() => undefined);

    const timer = setTimeout(() => {
      const timeoutError = new Error(
        `No answer within ${MANIFEST_TIMEOUT_MS} ms.`,
      );
      if (this.shared === entry) this.shared = undefined;
      rejectTimeout(timeoutError);
      abort.abort(timeoutError);
    }, MANIFEST_TIMEOUT_MS);
    (timer as { unref?: () => void }).unref?.();

    return entry;
  }
}

/**
 * A caller's own error for a shared Manifest read that failed with `error`:
 * the same problem when the service answered one, the same refusal when it
 * failed with a {@link WowRequestError}, else an error that names the read,
 * under the name and with the cause of what it failed with.
 */
function ownFailure(error: unknown): Error {
  if (error instanceof WowProblemError) {
    return new WowProblemError(error.problem, {
      cause: error,
      ...(error.retryAfterMs === undefined
        ? {}
        : { retryAfterMs: error.retryAfterMs }),
    });
  }
  const sanitized = sanitizeCause(error);
  if (sanitized instanceof WowRequestError) {
    return Object.assign(new WowRequestError(sanitized.message), {
      cause: sanitized,
    });
  }
  // It reads as the read's own error: its name, and its cause where it has
  // one (a fetcher's timeout or abort), so a caller's check written for a
  // request that failed alike (`error.cause?.name === 'FetchTimeoutError'`)
  // holds. `{ cause }` of an `Error` is ES2022; this package targets ES2020.
  const failed = sanitized instanceof Error ? sanitized : undefined;
  return Object.assign(
    new Error(
      `The service's Manifest (GET /wow/manifest) could not be read: ${
        failed?.message ?? String(sanitized)
      }`,
    ),
    {
      name: failed?.name ?? 'Error',
      cause: (failed as { cause?: unknown } | undefined)?.cause ?? sanitized,
    },
  );
}
