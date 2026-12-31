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

import type { FetchExchange, RequestInterceptor } from "@ahoo-wang/fetcher";
import { developmentCaller } from "@ahoo-wang/wow-client";
import {
  isSystemInstanceId,
  type ViewPermissions,
} from "@ahoo-wang/wow-view-engine";
import {
  AUTHORIZATION_REQUEST_INTERCEPTOR_NAME,
  isTokenExpired,
  parseJwtPayload,
  type CoSecJwtPayload,
  type JwtCompositeToken,
  type TokenStorage,
} from "@ahoo-wang/cosec-fetcher";
import { hasLiveRefreshToken } from "./cosec.js";

/**
 * Who calls a platform console service. A deployment (the server's `cosec`
 * profile) reads it from the CoSec access token signed in with (`via: "cosec"`):
 * its subject, its tenant and its roles, which the console reads from the token
 * too. A development run of the service (its `dev` profile) reads it from
 * request headers instead (`Wow-User`, `Wow-Tenant`, `Wow-Roles`,
 * {@link callerHeaders}).
 */
export interface ConsoleCaller {
  user: string;
  tenant: string;
  roles: readonly string[];
  /** `cosec` when the caller is a CoSec token's; a caller of headers otherwise. */
  via?: "cosec";
  /** When a CoSec token's caller stops being one (its `exp`), epoch milliseconds. */
  expiresAt?: number;
}

/** The role that writes shared views and preferences (`ViewStoreRoles.SHARED_WRITER`). */
export const VIEW_STORE_SHARED_WRITER_ROLE = "view-store.shared-writer";

/** The role that writes stored system views (`ViewStoreRoles.SYSTEM_WRITER`). */
export const VIEW_STORE_SYSTEM_WRITER_ROLE = "view-store.system-writer";

/** The platform's tenant, a caller of headers' by default. */
export const DEFAULT_TENANT = "(platform)";

/** CoSec's default tenant, Wow's too: a token's tenant when it names none. */
export const COSEC_DEFAULT_TENANT = "(0)";

/** Roles as a header lists them: comma-separated, blanks dropped. */
export function parseRoles(value: string): string[] {
  return value
    .split(",")
    .map((role) => role.trim())
    .filter((role) => role !== "");
}

/** Whether `caller` has `role`. */
export function hasRole(caller: ConsoleCaller | null, role: string): boolean {
  return caller?.roles.includes(role) ?? false;
}

/**
 * View store UI permissions for a platform console, derived from the caller's
 * view store roles. The view store service authorizes every write; this keeps
 * buttons aligned with what the caller is allowed to do. Personal views stay
 * offered even when `caller()` is `null`; shared, wording, and stored system
 * view writes require the corresponding role.
 */
export function consoleViewStorePermissions(
  caller: () => ConsoleCaller | null,
): (definitionId: string) => ViewPermissions {
  return () => {
    const current = caller();
    const sharedWriter = hasRole(current, VIEW_STORE_SHARED_WRITER_ROLE);
    const systemWriter = hasRole(current, VIEW_STORE_SYSTEM_WRITER_ROLE);
    return {
      createPersonal: true,
      createShared: sharedWriter,
      reorder: true,
      setDefault: true,
      editSystem: systemWriter,
      editDatasetWording: sharedWriter,
      instance: (id) => {
        const editable = !isSystemInstanceId(id);
        return {
          save: editable,
          rename: editable,
          delete: editable,
          changeAudience: editable && sharedWriter,
        };
      },
    };
  };
}

/** A caller read back from storage, or `null` for anything else. */
export function readCaller(value: string | null): ConsoleCaller | null {
  if (!value) return null;
  try {
    const parsed = JSON.parse(value) as Partial<ConsoleCaller>;
    if (typeof parsed.user !== "string" || parsed.user.trim() === "")
      return null;
    return {
      user: parsed.user.trim(),
      tenant:
        typeof parsed.tenant === "string" && parsed.tenant.trim() !== ""
          ? parsed.tenant.trim()
          : DEFAULT_TENANT,
      roles: Array.isArray(parsed.roles)
        ? parsed.roles.filter(
            (role): role is string => typeof role === "string",
          )
        : [],
    };
  } catch {
    return null;
  }
}

/**
 * The caller of the CoSec token `tokens` holds, or `null` without one that is
 * still valid. A token that names no tenant uses `defaultTenant`.
 */
export function tokenCaller(
  tokens: TokenStorage | null,
  defaultTenant: string = COSEC_DEFAULT_TENANT,
): ConsoleCaller | null {
  if (!tokens?.authenticated) return null;
  const payload = tokens.currentUser;
  if (!payload?.sub) return null;
  return {
    user: payload.sub,
    tenant: payload.tenantId || defaultTenant,
    roles: Array.isArray(payload.roles) ? payload.roles : [],
    via: "cosec",
    ...(typeof payload.exp === "number"
      ? { expiresAt: payload.exp * 1000 }
      : {}),
  };
}

/**
 * Why the console was signed out, to say on the sign-in page: the CoSec
 * token expired, the gateway or the service refused it, or the service is
 * not a development run and reads no caller from headers.
 */
export type SignedOut = "expired" | "refused" | "headers-refused";

/** Configuration for a console's {@link ConsoleCallerStore}. */
export interface CallerStoreOptions {
  /** Local storage key and CoSec token listener name. */
  readonly storageKey: string;
  /** Tenant assigned to a CoSec token that names no `tenantId` claim. */
  readonly tokenDefaultTenant?: string;
}

const CALLER_HEADERS_ATTRIBUTE = "Wow-Console-Caller-Headers";
const BEARER_PREFIX = "Bearer ";

/**
 * The caller in force, and who listens for a change: the CoSec token's when
 * one is signed in (`tokens`, kept where CoSec front ends keep it, so a single
 * sign-on that stored one signs the console in too), else the caller of
 * headers named for a local run, kept on this machine.
 */
export class ConsoleCallerStore {
  private readonly storageKey: string;
  private readonly tokenDefaultTenant: string;
  private headers: ConsoleCaller | null;
  private observedToken: string | null;
  private caller: ConsoleCaller | null;
  private notifiedCaller: ConsoleCaller | null;
  private notifyScheduled = false;
  private why: SignedOut | null = null;
  private notifiedWhy: SignedOut | null = null;
  private readonly listeners = new Set<() => void>();

  constructor(
    options: CallerStoreOptions,
    private readonly storage: Storage | null = safeStorage(),
    private readonly tokens: TokenStorage | null = null,
  ) {
    this.storageKey = options.storageKey;
    this.tokenDefaultTenant =
      options.tokenDefaultTenant ?? COSEC_DEFAULT_TENANT;
    this.headers = readCaller(this.read());
    this.observedToken = this.rawToken();
    this.caller = this.current();
    this.notifiedCaller = this.caller;
    if (this.caller?.via === "cosec") this.keep(null);
    // The token is shared with other tabs and CoSec front ends, and the
    // requests read it from storage: who the console says is calling follows
    // a sign-in or sign-out made there. Run right after KeyStorage's cache
    // handler, and reconcile on read so no request or snapshot observes the
    // new token alongside the earlier caller in between.
    this.tokens?.addListener({
      name: this.storageKey,
      order: -Number.MAX_SAFE_INTEGER + 1,
      handle: () => this.tokensChanged(),
    });
  }

  get = (): ConsoleCaller | null => {
    if (this.reconcileTokens()) this.scheduleNotify();
    return this.caller;
  };

  /** Why the console was last signed out, until a caller is named again. */
  signedOut = (): SignedOut | null => {
    if (this.reconcileTokens()) this.scheduleNotify();
    return this.why;
  };

  /**
   * Signs out after the service answered 401, or after a request was stopped
   * for a shared pair whose access token has expired: when `exchange` is
   * given, only if it carried the credentials still in force; otherwise
   * whoever is in force is let go, and `why` is said on the sign-in page. An
   * expired pair whose refresh token is still live is never dropped here: a
   * sibling CoSec front end renews it, which signs the console in again. An
   * expired token that nothing renews (one pasted here) is dropped, also
   * beside a caller of headers.
   */
  refused(exchange?: FetchExchange): void {
    // What is judged, and dropped, is what is stored now: another tab may have
    // signed in or renewed the pair, its broadcast still on the way.
    const judged = accessOf(this.tokens?.reload());
    // Subscribers hear of an expiry seen here, or by an earlier read, before
    // the refused request fails.
    this.tokensChanged();
    // One of them may have stored another token meanwhile, which nobody
    // refused: it is in force.
    const stored = this.tokens?.reload() ?? null;
    if (stored && accessOf(stored) !== judged) {
      this.tokensChanged();
      return;
    }
    const caller = this.caller;
    const lapsed = stored?.isRefreshNeeded === true;
    const dead = lapsed && !hasLiveRefreshToken(stored);
    const unsent = exchange !== undefined && !exchange.response;
    if (!caller) {
      if (dead) this.drop(judged);
      // The token had expired before the console named anybody by it.
      if (lapsed && !this.why && (unsent || carries(exchange, judged))) {
        this.why = "expired";
        this.flushNotify();
      }
      return;
    }
    if (exchange && !this.matchesRefused(caller, exchange)) return;
    const cosec = caller.via === "cosec";
    if ((dead || (cosec && !lapsed)) && !this.drop(judged)) {
      this.tokensChanged();
      if (cosec || this.caller !== caller) return;
    }
    this.keep(null);
    if (unsent || (cosec && lapsed)) this.why = "expired";
    else this.why = cosec ? "refused" : "headers-refused";
    this.changed();
  }

  /**
   * Signs out the stored token if its access token is still the `judged` one;
   * `false`, and nothing dropped, when another was stored meanwhile, or a pair
   * that a sibling can still renew.
   */
  private drop(judged: string | null): boolean {
    const stored = this.tokens?.reload();
    if (!stored || accessOf(stored) !== judged) return false;
    if (stored.isRefreshNeeded && hasLiveRefreshToken(stored)) return false;
    this.tokens?.signOut();
    return true;
  }

  /** Whether a CoSec token can be signed in with here. */
  get signsIn(): boolean {
    return this.tokens !== null;
  }

  /**
   * Calls as the caller of headers `caller`, or as nobody with `null`: either
   * way the CoSec token, if any, is signed out.
   */
  set(caller: ConsoleCaller | null): void {
    this.tokens?.signOut();
    this.keep(caller);
    this.why = null;
    this.changed();
  }

  /**
   * Signs in with the CoSec access token `accessToken`; `false`, and nothing
   * changed, when it is not one or has expired: it is judged before it is
   * stored, where it would replace a pair other CoSec front ends share, and
   * once more when all is written. The caller read then is the one in force,
   * so that `true` always names one. The console cannot refresh the token: the
   * user signs in again.
   */
  signIn(accessToken: string): boolean {
    if (!this.tokens) return false;
    const payload = parseJwtPayload<CoSecJwtPayload>(accessToken);
    if (!payload?.sub || isTokenExpired(payload, this.tokens.earlyPeriod))
      return false;
    const previous = this.tokens.reload();
    const previousHeaders = this.headers;
    this.tokens.signIn({ accessToken, refreshToken: accessToken });
    this.keep(null);
    const next = tokenCaller(this.tokens, this.tokenDefaultTenant);
    if (!next) {
      // It expired since it was judged: what it replaced is put back, unless
      // another front end stored a token meanwhile, which is then in force.
      this.keep(previousHeaders);
      if (accessOf(this.tokens.reload()) !== accessToken) this.tokensChanged();
      else if (previous) this.tokens.set(previous);
      else this.tokens.signOut();
      return false;
    }
    this.why = null;
    this.observedToken = accessToken;
    this.caller = next;
    this.notify();
    return true;
  }

  private keep(caller: ConsoleCaller | null): void {
    this.headers = caller;
    try {
      if (caller)
        this.storage?.setItem(this.storageKey, JSON.stringify(caller));
      else this.storage?.removeItem(this.storageKey);
    } catch {
      // Kept for this visit only.
    }
  }

  private current(): ConsoleCaller | null {
    return tokenCaller(this.tokens, this.tokenDefaultTenant) ?? this.headers;
  }

  private rawToken(): string | null {
    return accessOf(this.tokens?.get());
  }

  /** Whether the refused `exchange` was `caller`'s, who is in force now. */
  private matchesRefused(
    caller: ConsoleCaller,
    exchange: FetchExchange,
  ): boolean {
    if (caller.via === "cosec") return carries(exchange, this.rawToken());
    // Stopped before it was sent (`withCoSec`): the expired pair stored beside
    // a caller of headers keeps each of its requests from leaving.
    if (!exchange.response)
      return this.tokens?.get()?.isRefreshNeeded === true;
    return (
      exchange.attributes?.get(CALLER_HEADERS_ATTRIBUTE) === callerKey(caller)
    );
  }

  /** Whether `caller`'s token has run out, `earlyPeriod` ahead of its `exp`. */
  private ranOut(caller: ConsoleCaller): boolean {
    const early = (this.tokens?.earlyPeriod ?? 0) * 1000;
    return (
      caller.expiresAt !== undefined && caller.expiresAt - early <= Date.now()
    );
  }

  private reconcileTokens(): boolean {
    if (!this.tokens) return false;
    const token = this.rawToken();
    const previous = this.caller;
    // The token storage says when a token stops counting, here as for the
    // requests: ahead of its `exp` where it has an `earlyPeriod`.
    const lapsed = previous?.via === "cosec" && !this.tokens.authenticated;
    if (token === this.observedToken && !lapsed) return false;
    this.observedToken = token;
    const next = this.current();
    if (sameCaller(next, previous)) return false;
    // A token signed in with ends a caller of headers, here as where it was.
    if (next?.via === "cosec") this.keep(null);
    // A token let go once it ran out (the client drops one it cannot
    // refresh) is said to have expired; another tab's sign-out says nothing.
    if (next) this.why = null;
    else if (previous && this.ranOut(previous)) this.why = "expired";
    this.caller = next;
    return true;
  }

  private scheduleNotify(): void {
    if (this.notifyScheduled) return;
    this.notifyScheduled = true;
    queueMicrotask(() => this.flushNotify());
  }

  private flushNotify(): void {
    this.notifyScheduled = false;
    if (
      sameCaller(this.caller, this.notifiedCaller) &&
      this.why === this.notifiedWhy
    )
      return;
    this.notify();
  }

  private tokensChanged(): void {
    this.reconcileTokens();
    this.flushNotify();
  }

  private changed(): void {
    this.observedToken = this.rawToken();
    this.caller = this.current();
    this.notify();
  }

  private notify(): void {
    this.notifiedCaller = this.caller;
    this.notifiedWhy = this.why;
    for (const listener of this.listeners) listener();
  }

  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  private read(): string | null {
    try {
      return this.storage?.getItem(this.storageKey) ?? null;
    } catch {
      return null;
    }
  }
}

/**
 * Has `engine` forget what it read and wrote for a caller once another is in
 * force, or none: the console keeps one engine, and nothing of one caller's
 * is the next one's. A token renewed for the same caller changes nothing.
 */
export function forgetOnChange(
  callers: Pick<ConsoleCallerStore, "get" | "subscribe">,
  engine: { forgetCaller(): void },
): () => void {
  const keyOf = () => {
    const caller = callers.get();
    return caller && callerKey(caller);
  };
  let last = keyOf();
  return callers.subscribe(() => {
    const now = keyOf();
    if (now === last) return;
    last = now;
    engine.forgetCaller();
  });
}

function safeStorage(): Storage | null {
  try {
    return localStorage;
  } catch {
    return null;
  }
}

/**
 * Sends the caller of headers in force as the headers the service reads;
 * a CoSec token's caller goes as its token instead (`withCoSec`).
 */
export function callerHeaders(
  caller: () => ConsoleCaller | null,
): RequestInterceptor {
  let asking: ConsoleCaller | null = null;
  const headers = developmentCaller(() =>
    asking
      ? { user: asking.user, tenant: asking.tenant, roles: asking.roles }
      : null,
  );
  return {
    name: headers.name,
    order: headers.order,
    intercept(exchange: FetchExchange): void {
      const current = caller();
      if (!current || current.via === "cosec") return;
      asking = current;
      try {
        headers.intercept(exchange);
      } finally {
        asking = null;
      }
      exchange.attributes?.set(CALLER_HEADERS_ATTRIBUTE, callerKey(current));
    },
  };
}

function accessOf(token: JwtCompositeToken | null | undefined): string | null {
  return token?.access.token ?? null;
}

/** Whether the CoSec client put the access token `access` on `exchange`. */
function carries(
  exchange: FetchExchange | undefined,
  access: string | null,
): boolean {
  return (
    exchange?.attributes?.get(AUTHORIZATION_REQUEST_INTERCEPTOR_NAME) ===
    `${BEARER_PREFIX}${access}`
  );
}

function sameCaller(
  a: ConsoleCaller | null,
  b: ConsoleCaller | null,
): boolean {
  if (!a || !b) return a === b;
  return (
    callerKey(a) === callerKey(b) &&
    a.via === b.via &&
    a.expiresAt === b.expiresAt
  );
}

/** What a caller is known by: another one reads other records. */
export function callerKey(caller: ConsoleCaller): string {
  return JSON.stringify([caller.tenant, caller.user, caller.roles]);
}
