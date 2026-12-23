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
  previewCommandRequest,
  type CommandManifest,
  type RouteManifest,
  type WowClientOptions,
} from '@ahoo-wang/wow-client';
import { previewRouteRequest } from '@ahoo-wang/wow-client/routes';
import { toToolJsonValue } from '../core/budget.js';
import {
  confirmationBodyText,
  type UnshownWrite,
} from '../core/confirmationContent.js';
import type { ToolJsonObject } from '../core/contract.js';
import { ownValue } from '../core/ownKeys.js';

export {
  confirmationBodyBound,
  confirmationBodyText,
  DEFAULT_MAX_CONFIRMATION_BODY_BYTES,
  shownRequest,
  type UnshownWrite,
} from '../core/confirmationContent.js';

/**
 * What a command sends, as its confirmation shows it: the endpoint the
 * command client sends it to (the route its id selects, the id in it, under
 * the base path), the aggregate id (the request's, or the one its body names
 * in `idProperty`), and the body whole, with `idProperty` as the client fills
 * it (none for a `DELETE`). Digits passed for an exact number are shown as the
 * text they came in, and go out as the number they spell.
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
  let preview: ReturnType<typeof previewCommandRequest>;
  try {
    preview = previewCommandRequest(input.client, input.command, {
      command: input.fullName,
      aggregateId: input.aggregateId,
      body: input.body,
    });
  } catch (error) {
    return {
      ok: false,
      code: 'validation_failed',
      message: error instanceof Error ? error.message : String(error),
    };
  }
  const idProperty = input.command.idProperty;
  const named =
    idProperty === undefined ? undefined : ownValue(input.body, idProperty);
  const aggregateId =
    input.aggregateId ??
    (typeof named === 'string' || typeof named === 'number'
      ? String(named)
      : undefined);
  const payload =
    preview.body === undefined
      ? undefined
      : confirmationBodyText(toToolJsonValue(preview.body), input.maxBodyBytes);
  if (payload !== undefined && !payload.ok) return payload;
  return {
    ok: true,
    endpoint: `${preview.method} ${preview.target}`,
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
  let preview: ReturnType<typeof previewRouteRequest>;
  try {
    preview = previewRouteRequest(
      input.client,
      input.context,
      input.name,
      input.route,
      {
        path: input.pathParams,
        query: input.query,
      },
    );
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
    target: preview.target,
    ...(body === undefined ? {} : { body: body.text }),
  };
}
