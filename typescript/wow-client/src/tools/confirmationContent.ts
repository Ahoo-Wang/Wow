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

import { bodyOf, routeOf } from '../commands.js';
import type { ToolJsonObject, ToolJsonValue } from '../dsl/toolContract.js';
import { requestTarget, type WowClientOptions } from '../http.js';
import type { CommandManifest, RouteManifest } from '../manifestTypes.js';
import { routeRequest } from '../routeRequest.js';
import { toToolJsonValue, utf8ByteLength } from './budget.js';
import { ownValue } from './ownKeys.js';
import { stableFingerprint } from './snapshots.js';

/** Why what a write would send cannot be shown, and so is not sent. */
export interface UnshownWrite {
  readonly ok: false;
  readonly code: 'validation_failed' | 'body_too_large';
  readonly message: string;
}

/**
 * The default bound, in UTF-8 bytes, of a body a write tool's confirmation
 * shows (16 KiB): a body is shown whole or not sent.
 */
export const DEFAULT_MAX_CONFIRMATION_BODY_BYTES = 16_384;

/**
 * The bound a policy sets, or {@link DEFAULT_MAX_CONFIRMATION_BODY_BYTES}.
 *
 * @throws RangeError when the policy sets one that is not a positive integer
 */
export function confirmationBodyBound(configured: number | undefined): number {
  if (configured === undefined) return DEFAULT_MAX_CONFIRMATION_BODY_BYTES;
  if (!Number.isInteger(configured) || configured < 1) {
    throw new RangeError(
      `maxConfirmationBodyBytes must be a positive integer, not ${configured}.`,
    );
  }
  return configured;
}

/**
 * Characters a prompt would draw as nothing or out of their order: controls,
 * zero-width and bidirectional format characters, line and paragraph
 * separators, the byte order mark.
 */
const HIDDEN =
  // eslint-disable-next-line no-control-regex -- control characters are among what it finds
  /[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u2028-\u202e\u2060-\u2069\ufeff]/g;

/**
 * `text` as a prompt shows it: each character it would draw as nothing or
 * out of its order spelled as its `\uXXXX` escape, so what the user reads is
 * every character that is sent.
 */
export function visibleText(text: string): string {
  return text.replace(
    HIDDEN,
    char => `\\u${char.charCodeAt(0).toString(16).padStart(4, '0')}`,
  );
}

/** What a prompt showed of a request, to hold an execute of it to. */
export function shownRequest(
  sent:
    | { readonly endpoint: string; readonly payload?: string }
    | { readonly target: string; readonly body?: string },
): string {
  return 'endpoint' in sent
    ? JSON.stringify([sent.endpoint, sent.payload ?? null])
    : JSON.stringify([sent.target, sent.body ?? null]);
}

/**
 * A body as a confirmation shows it: whole, its keys in one stable order,
 * nothing hidden, since all of it is sent; or, past `maxBytes`, the refusal
 * that keeps it from being sent.
 */
export function confirmationBodyText(
  body: ToolJsonValue,
  maxBytes: number,
):
  | { readonly ok: true; readonly text: string }
  | {
      readonly ok: false;
      readonly code: 'body_too_large';
      readonly message: string;
    } {
  const text = visibleText(stableFingerprint(body));
  const bytes = utf8ByteLength(text);
  if (bytes > maxBytes) {
    return {
      ok: false,
      code: 'body_too_large',
      message: `The body is ${bytes} bytes; a confirmation shows a body of at most ${maxBytes} bytes (maxConfirmationBodyBytes) whole, so it is not sent.`,
    };
  }
  return { ok: true, text };
}

/**
 * What a command sends, as its confirmation shows it: the endpoint the
 * command client sends it to (the route its id selects, the id in it, under
 * the base path), the aggregate id (the request's, or the one its body names
 * in `idProperty`), and the body whole, as the client writes it (`idProperty`
 * filled; none for a `DELETE`).
 */
export function commandSent(input: {
  readonly fullName: string;
  readonly command: CommandManifest;
  readonly aggregateId?: string;
  readonly body: ToolJsonObject;
  readonly client: WowClientOptions;
  readonly maxBodyBytes: number;
}):
  | {
      readonly ok: true;
      readonly endpoint: string;
      readonly aggregateId?: string;
      readonly payload?: string;
    }
  | UnshownWrite {
  const idProperty = input.command.idProperty;
  const request = {
    command: input.fullName,
    aggregateId: input.aggregateId,
    body: input.body,
  };
  let route: { readonly method: string; readonly path: string };
  let body: object | undefined;
  try {
    route = routeOf(
      request,
      input.command.routes,
      idProperty === undefined ? input.aggregateId : undefined,
    );
    body = route.method === 'DELETE' ? undefined : bodyOf(request, idProperty);
  } catch (error) {
    return {
      ok: false,
      code: 'validation_failed',
      message: error instanceof Error ? error.message : String(error),
    };
  }
  const named =
    idProperty === undefined ? undefined : ownValue(input.body, idProperty);
  const aggregateId =
    input.aggregateId ??
    (typeof named === 'string' || typeof named === 'number'
      ? String(named)
      : undefined);
  const payload =
    body === undefined
      ? undefined
      : confirmationBodyText(toToolJsonValue(body), input.maxBodyBytes);
  if (payload !== undefined && !payload.ok) return payload;
  return {
    ok: true,
    endpoint: `${route.method} ${requestTarget(input.client, route.path)}`,
    ...(aggregateId === undefined ? {} : { aggregateId }),
    ...(payload === undefined ? {} : { payload: payload.text }),
  };
}

/**
 * What a service route call sends, as its confirmation shows it: the URL
 * path and query the call goes to (its path variables filled as the route
 * client fills them, under the base path) and the body whole.
 */
export function routeSent(input: {
  readonly context: string;
  readonly name: string;
  readonly route: RouteManifest;
  readonly pathParams?: Readonly<Record<string, string | number | boolean>>;
  readonly query?: Readonly<Record<string, string | number | boolean>>;
  readonly body?: ToolJsonObject;
  readonly client: WowClientOptions;
  readonly maxBodyBytes: number;
}):
  | { readonly ok: true; readonly target: string; readonly body?: string }
  | UnshownWrite {
  let request: ReturnType<typeof routeRequest>;
  try {
    request = routeRequest(input.context, input.name, input.route, {
      path: input.pathParams,
      query: input.query,
    });
  } catch (error) {
    return {
      ok: false,
      code: 'validation_failed',
      message: error instanceof Error ? error.message : String(error),
    };
  }
  const body =
    input.body === undefined
      ? undefined
      : confirmationBodyText(input.body, input.maxBodyBytes);
  if (body !== undefined && !body.ok) return body;
  return {
    ok: true,
    target: requestTarget(input.client, request.path, request.query),
    ...(body === undefined ? {} : { body: body.text }),
  };
}
