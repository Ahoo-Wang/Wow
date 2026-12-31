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

import {
  getHeader,
  type Fetcher,
  type FetchExchange,
  type RequestInterceptor,
  type ResponseInterceptor,
} from "@ahoo-wang/fetcher";
import {
  AUTHORIZATION_REQUEST_INTERCEPTOR_NAME,
  AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER,
  AUTHORIZATION_RESPONSE_INTERCEPTOR_ORDER,
  COSEC_REQUEST_INTERCEPTOR_ORDER,
  CoSecConfigurer,
  CoSecHeaders,
  IGNORE_REFRESH_TOKEN_ATTRIBUTE_KEY,
  isTokenExpired,
  isTrustedRequest,
  parseJwtPayload,
  type CoSecJwtPayload,
  type JwtCompositeToken,
  type TokenRefresher,
  type TokenStorage,
} from "@ahoo-wang/cosec-fetcher";
import { WowRequestError } from "@ahoo-wang/wow-client";

/**
 * The console holds a token the enterprise's CoSec issued, and the platform
 * service issues none, so there is nothing to refresh it with: an expired token
 * is refused, which signs the console out ({@link SignOutOnUnauthorized}). It
 * is still a refresher: the CoSec client puts the token on a request only
 * when one is configured.
 */
export const noRefresh: TokenRefresher = {
  refresh: () =>
    Promise.reject(
      new Error("The console cannot refresh a token; sign in again."),
    ),
};

/**
 * Whether `token` comes with a refresh token that a sibling CoSec front end
 * can still use, by the clock alone: this console's `earlyPeriod` says when
 * the console stops using a pair, not when the pair is dead to the others. A
 * token pasted here stands in for its own refresh token, and nothing renews it.
 */
export function hasLiveRefreshToken(token: JwtCompositeToken | null): boolean {
  if (!token || token.refresh.token === token.access.token) return false;
  return !isTokenExpired(token.refresh.token, 0);
}

const UNAUTHORIZED = 401;
const BEARER_PREFIX = "Bearer ";

/**
 * Calls `onUnauthorized` when the service answers a request 401, whatever
 * CoSec's problem says: the token expired, was revoked, or the service does
 * not take it. A response interceptor, right before the CoSec client's own,
 * so it runs on every 401 the client sees.
 */
export class SignOutOnUnauthorized implements ResponseInterceptor {
  readonly name: string;
  readonly order = AUTHORIZATION_RESPONSE_INTERCEPTOR_ORDER - 1;

  constructor(
    private readonly onUnauthorized: (exchange: FetchExchange) => void,
    name = "ConsoleSignOutOnUnauthorized",
  ) {
    this.name = name;
  }

  intercept(exchange: FetchExchange): void {
    if (exchange.response?.status !== UNAUTHORIZED) return;
    // The console holds no refresh token; keep CoSec's response interceptor
    // from attempting a refresh or replaying a stale 401 request under a
    // newer caller's token.
    exchange.attributes?.set(IGNORE_REFRESH_TOKEN_ATTRIBUTE_KEY, true);
    this.onUnauthorized(exchange);
  }
}

/**
 * Stops `exchange` where `token` is a shared CoSec SSO pair with an expired
 * access token and a live refresh token: the console has no refresh endpoint,
 * so it must neither send the expired token nor delete the refresh token that
 * a sibling CoSec front end on the same origin can still use. `onUnauthorized`
 * is given an exchange without a response, which tells it from a 401. Nothing
 * was sent, which the error thrown says by its type.
 */
function stopExpiredRefreshable(
  exchange: FetchExchange,
  token: JwtCompositeToken | null,
  onUnauthorized: (exchange: FetchExchange) => void,
): void {
  if (!token?.isRefreshNeeded || !hasLiveRefreshToken(token)) return;
  onUnauthorized(exchange);
  throw new WowRequestError(
    "The CoSec access token has expired; sign in again.",
  );
}

/** Whose token was in force when a request started ({@link personOf}). */
const STARTED_BY_ATTRIBUTE = "Wow-Console-Started-By";

/**
 * The user and tenant an access token names, `null` for nobody. A token that
 * names no tenant is of CoSec's default one (`COSEC_DEFAULT_TENANT`, which
 * `caller.ts` holds, and that file imports this one). Roles are left out: a
 * token renewed with others is still the same person's.
 */
function personOf(payload: CoSecJwtPayload | null | undefined): string | null {
  if (!payload?.sub) return null;
  return JSON.stringify([payload.tenantId || "(0)", payload.sub]);
}

/**
 * Stops `exchange` where the token of `payload`, which goes on it, is not of
 * the person whose token was in force when it started
 * ({@link RecordStartedBy}): one caller's request never goes out as another's.
 * Nobody was refused, so nobody is signed out.
 */
function stopChangedCaller(
  exchange: FetchExchange,
  payload: CoSecJwtPayload | null,
): void {
  const startedBy = (exchange.attributes?.get(STARTED_BY_ATTRIBUTE) ??
    null) as string | null;
  if (personOf(payload) === startedBy) return;
  throw new WowRequestError(
    "The caller changed before the request was sent: nothing was sent.",
  );
}

/** Whether `exchange` brings an `Authorization` of its own, and so never carries the pair. */
function bringsAuthorization(exchange: FetchExchange): boolean {
  return (
    getHeader(exchange.request.headers, CoSecHeaders.AUTHORIZATION) !==
    undefined
  );
}

/**
 * Records whose token is in force when a request starts, before any
 * interceptor of the CoSec client yields: the token may be another's by the
 * time it is put on, as when a request sent alongside is stopped for an
 * expired token, and what another tab stored is read ({@link stopChangedCaller}).
 */
class RecordStartedBy implements RequestInterceptor {
  readonly name = "ConsoleRecordStartedBy";
  readonly order = COSEC_REQUEST_INTERCEPTOR_ORDER - 1;

  constructor(private readonly tokens: TokenStorage) {}

  intercept(exchange: FetchExchange): void {
    if (!isTrustedRequest(exchange) || bringsAuthorization(exchange)) return;
    exchange.attributes?.set(
      STARTED_BY_ATTRIBUTE,
      personOf(this.tokens.get()?.access.payload),
    );
  }
}

/**
 * Stops a request before the CoSec client puts another caller's token
 * ({@link stopChangedCaller}) or an expired pair on it
 * ({@link stopExpiredRefreshable}), judged by the pair this page knows of,
 * which is the one the client would put on it. What another tab stored since
 * is not read ahead of its broadcast: it may be another caller's, and would
 * go out on a request that this caller made. The client is told never to
 * refresh, which could only fail here (`noRefresh`), even where the token
 * expires right after. A request that brings an `Authorization` of its own
 * does not carry the pair, and goes on.
 */
class RejectExpiredRefreshableToken implements RequestInterceptor {
  readonly name = "ConsoleRejectExpiredRefreshableToken";
  readonly order = AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER - 1;

  constructor(
    private readonly tokens: TokenStorage,
    private readonly onUnauthorized: (exchange: FetchExchange) => void,
  ) {}

  intercept(exchange: FetchExchange): void {
    if (!isTrustedRequest(exchange) || bringsAuthorization(exchange)) return;
    exchange.attributes?.set(IGNORE_REFRESH_TOKEN_ATTRIBUTE_KEY, true);
    const token = this.tokens.get();
    stopChangedCaller(exchange, token?.access.payload ?? null);
    stopExpiredRefreshable(exchange, token, this.onUnauthorized);
  }
}

/**
 * Stops a request whose caller changed, judged by the token stored now and by
 * the one it carries, or whose pair expired, after
 * {@link RejectExpiredRefreshableToken} let it pass and before the CoSec client
 * put the pair on it.
 */
class RejectTokenExpiredMeanwhile implements RequestInterceptor {
  readonly name = "ConsoleRejectTokenExpiredMeanwhile";
  readonly order = AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER + 1;

  constructor(
    private readonly tokens: TokenStorage,
    private readonly onUnauthorized: (exchange: FetchExchange) => void,
  ) {}

  intercept(exchange: FetchExchange): void {
    if (!exchange.attributes?.has(STARTED_BY_ATTRIBUTE)) return;
    const token = this.tokens.get();
    stopChangedCaller(exchange, token?.access.payload ?? null);
    const attached = exchange.attributes.get(
      AUTHORIZATION_REQUEST_INTERCEPTOR_NAME,
    ) as string | undefined;
    if (attached === undefined) return;
    stopChangedCaller(
      exchange,
      parseJwtPayload<CoSecJwtPayload>(attached.slice(BEARER_PREFIX.length)),
    );
    stopExpiredRefreshable(exchange, token, this.onUnauthorized);
  }
}

/**
 * Sends the CoSec token `tokens` holds with every request of `fetcher`, with
 * the console's device; a request the service answers 401 calls
 * `onUnauthorized`. The client sends them only to the page's origin (its
 * default `sameOriginTrust`), which is where the console calls.
 */
export function withCoSec(
  fetcher: Fetcher,
  tokens: TokenStorage,
  onUnauthorized: (exchange: FetchExchange) => void,
  interceptorName?: string,
): Fetcher {
  new CoSecConfigurer({
    tokenStorage: tokens,
    tokenRefresher: noRefresh,
    refreshRetryDelays: [],
  }).applyTo(fetcher);
  fetcher.interceptors.request.use(new RecordStartedBy(tokens));
  fetcher.interceptors.request.use(
    new RejectExpiredRefreshableToken(tokens, onUnauthorized),
  );
  fetcher.interceptors.request.use(
    new RejectTokenExpiredMeanwhile(tokens, onUnauthorized),
  );
  fetcher.interceptors.response.use(
    new SignOutOnUnauthorized(onUnauthorized, interceptorName),
  );
  return fetcher;
}
