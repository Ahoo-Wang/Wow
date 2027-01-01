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
 * The client of a service's own routes: routes whose handler is the service's
 * code, neither a command nor a query, listed in its Manifest with their
 * parameters and schemas. A generated client (`routes.ts`) calls each by its
 * name with typed parameters; a hand-written one calls {@link ServiceRoutes.call}.
 *
 * @packageDocumentation
 */

import type { TextNumbers } from './exactJson.js';
import { type ReadFreshness, readFreshnessOf } from './freshness.js';
import {
  type Answer,
  type Call,
  newRequestId,
  type RequestOptions,
  requestTarget,
  send,
  WowHeaders,
  type WowClientOptions,
} from './http.js';
import { ManifestSource, type RoutingManifest } from './manifest.js';
import { WowRequestError } from './requestError.js';
import { withRequestId } from './requestId.js';
import { readResponseText } from './responseText.js';
import { sentFailure } from './sanitizeError.js';
import type { RouteManifest } from './manifestTypes.js';
import { routeRequest } from './routeRequest.js';

/** What a call of a service route sends, besides its route. */
export interface ServiceRouteCall {
  /** The path's variables, by name: each of the route's `{name}`. */
  readonly path?: Readonly<Record<string, string | number | boolean>>;
  /** The query parameters, by name; one left undefined is not sent. */
  readonly query?: Readonly<
    Record<string, string | number | boolean | undefined>
  >;
  /** The body, for a route that takes one. */
  readonly body?: unknown;
}

/** What a call of a service route may carry beside its parameters. */
export interface ServiceRouteOptions extends RequestOptions {
  /**
   * The request id (`Wow-Request-Id`): a retry with the same one passes the
   * same id to the route handler (`RouteCall.requestId`). When absent, the
   * client generates one (`newRequestId`), which a failure carries
   * (`requestIdOf`). Over HTTP it must be non-empty printable ASCII
   * (`0x20..0x7E`) with no space at either end; any other value is refused
   * with a {@link WowRequestError} before anything is sent.
   */
  readonly requestId?: string;
  /**
   * Called once per successful answer, `200` or `204`, with the parsed
   * `Wow-Freshness` header: the worst freshness of what the route read, or
   * `'unknown'` when the header is absent, as for a route that reports none,
   * or unrecognized. It is called after the whole answer is read and before
   * the call resolves, and never on a failure: a refusal, a lost or malformed
   * body, or an abort. The call rejects with what it throws, but never with a
   * {@link WowRequestError}, which would say that nothing was sent.
   */
  readonly onFreshness?: (freshness: ReadFreshness) => void;
}

/**
 * The exact numbers ({@link TextNumbers}) of a service route: of the body it
 * takes and of the JSON it answers.
 */
export interface ServiceRouteNumbers {
  readonly request?: TextNumbers;
  readonly response?: TextNumbers;
}

/** Options of a {@link ServiceRoutes}. */
export interface ServiceRoutesOptions {
  /**
   * The service's Manifest, or the part of it that lists the routes; without
   * it the client reads the service's (`GET /wow/manifest`) once.
   */
  readonly manifest?: RoutingManifest;
  /**
   * The exact numbers of the routes that have any, by `context.route`: a
   * generated client passes those of its Manifest.
   */
  readonly textNumbers?: Readonly<Record<string, ServiceRouteNumbers>>;
}

/**
 * Calls a service's routes by the names its Manifest gives them. The answer
 * is the route's JSON, `undefined` for one that answers `204 No Content`; a
 * refusal rejects with the `WowProblemError` of its code, a parameter
 * that does not read with `wow.route.malformed`. Every call carries a request
 * id (`Wow-Request-Id`), the options' or a generated one, and whatever it
 * rejects with carries that id (`requestIdOf`). An abort of the options'
 * `signal` rejects with an `AbortError` of the call's own, the abort's reason
 * its cause: the route may have run all the same, if it was sent by then. It
 * may have too when the connection is lost before the whole answer is read: the
 * call rejects with that loss, a refusal's as well, but for a `GET` route's,
 * which rejects with the `WowProblemError` of its status.
 */
export class ServiceRoutes {
  private readonly manifest: ManifestSource;
  private readonly numbers: Readonly<Record<string, ServiceRouteNumbers>>;

  /**
   * @param options - How the service is reached
   * @param contract - The service's Manifest, and its routes' exact numbers
   */
  constructor(
    private readonly options: WowClientOptions = {},
    contract: ServiceRoutesOptions = {},
  ) {
    this.manifest = new ManifestSource(options, contract.manifest);
    this.numbers = contract.textNumbers ?? {};
  }

  /**
   * Calls the route `name` of `context` and answers what it answers.
   *
   * @param context - The bounded context whose route it is
   * @param name - The route's name in the Manifest
   * @param call - Its path variables, query parameters and body
   * @param options - The request id, scope or space to act in, headers,
   *   cancellation and freshness observer
   * @throws TypeError when the Manifest lists no such route, or a path
   *   variable is missing
   */
  async call<T = unknown>(
    context: string,
    name: string,
    call: ServiceRouteCall = {},
    options: ServiceRouteOptions = {},
  ): Promise<T | undefined> {
    const requestId = options.requestId ?? newRequestId();
    return withRequestId(requestId, options.signal, async () => {
      const route = (await this.manifest.read(options.signal)).contexts
        .find(item => item.name === context)
        ?.routes?.find(item => item.name === name)?.route;
      if (route === undefined) {
        throw new WowRequestError(
          `The Manifest lists no service route ${name} of ${context}.`,
        );
      }
      const { path, query } = routeRequest(context, name, route, call);
      const numbers = this.numbers[`${context}.${name}`];
      const answer = await send(this.options, {
        method: route.method as Call['method'],
        path,
        ...(query === undefined ? {} : { query }),
        ...(call.body === undefined ? {} : { body: call.body }),
        headers: { [WowHeaders.REQUEST_ID]: requestId },
        numbers: { body: numbers?.request, answer: numbers?.response },
        // The status alone would say that nothing was done, but a route that
        // writes may have: the loss of its refusal is told instead, redacted.
        requireRefusalBody: route.method.toUpperCase() !== 'GET',
        options,
      });
      try {
        if (options.signal?.aborted) {
          dropBody(answer.response, options.signal.reason);
          throw options.signal.reason;
        }
        const value =
          answer.response.status === 204
            ? undefined
            : await readBody<T>(answer, options.signal);
        options.onFreshness?.(readFreshnessOf(answer.response));
        return value;
      } catch (error: unknown) {
        // The route was called: no error of its body or of the observer is a
        // refusal to send, nor one an abort left, which `withRequestId` tells
        // as an abort.
        throw sentFailure(error);
      }
    });
  }
}

/** Cancels an unread response body, ignoring any cancellation error. */
function dropBody(response: Response, reason?: unknown): void {
  response.body?.cancel(reason).catch(() => undefined);
}

/**
 * The JSON body of `answer`, or a rejection once `signal` aborts before the
 * whole body came: a fetcher may leave the body open then, and what comes of
 * it later is no answer to a call its caller left.
 */
async function readBody<T>(
  answer: Answer,
  signal: AbortSignal | undefined,
): Promise<T> {
  if (signal === undefined) return answer.json<T>();
  const text = await readResponseText(answer.response, signal);
  // A copy was read: the body itself is let go, not kept unread.
  dropBody(answer.response);
  return answer.read(text) as T;
}

/** Resolved target URL that a custom service route call would send. */
export interface ServiceRoutePreview {
  /** Resolved request target URL (base path + filled route path + query string). */
  readonly target: string;
}

/**
 * Resolves the request target URL that calling `context`.`name` with `call`
 * would send against `route` without issuing any network call.
 *
 * @throws TypeError when a required path variable is missing or invalid
 */
export function previewRouteRequest(
  client: WowClientOptions,
  context: string,
  name: string,
  route: RouteManifest,
  call: ServiceRouteCall = {},
): ServiceRoutePreview {
  const resolved = routeRequest(context, name, route, call);
  return {
    target: requestTarget(client, resolved.path, resolved.query),
  };
}
