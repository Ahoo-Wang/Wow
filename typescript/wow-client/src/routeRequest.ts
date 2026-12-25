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

import { pathSegment } from './http.js';
import { WowRequestError } from './requestError.js';
import type { RouteManifest } from './manifestTypes.js';
import type { ServiceRouteCall } from './routes.js';

/** A valid path variable name: letters, digits, underscores, or hyphens. */
const VARIABLE_NAME = /^[A-Za-z_][A-Za-z0-9_-]*$/;

function catchAllPath(value: string, what: string): string {
  const trimmed = value.startsWith('/') ? value.slice(1) : value;
  return trimmed
    .split('/')
    .map(segment => pathSegment(segment, what))
    .join('/');
}

/**
 * Fills every template placeholder in one path `segment` — plain `{order_id}`
 * or `{order-id}`, regex-constrained `{kind:[a-z]+}` (including nested
 * quantifiers such as `{year:[0-9]{4}}`), and catch-all `{*rest}` — leaving
 * unmatched or malformed braces intact for the leftover-brace guard.
 */
function fillSegment(
  segment: string,
  isLastSegment: boolean,
  context: string,
  name: string,
  values: ServiceRouteCall['path'],
): string {
  if (!segment.includes('{')) return segment;
  let out = '';
  let depth = 0;
  let start = -1;
  for (let index = 0; index < segment.length; index++) {
    const ch = segment[index];
    if (ch === '{') {
      if (depth === 0) start = index + 1;
      depth++;
    } else if (ch === '}') {
      if (depth === 0) {
        out += ch;
      } else if (--depth === 0) {
        const body = segment.substring(start, index);
        const catchAll = body.startsWith('*');
        const colon = body.indexOf(':');
        const variable = catchAll
          ? colon >= 0
            ? ''
            : body.slice(1)
          : colon >= 0
            ? body.slice(0, colon)
            : body;
        const validCatchAll =
          !catchAll || (isLastSegment && segment === `{*${variable}}`);
        if (!VARIABLE_NAME.test(variable) || !validCatchAll) {
          out += segment.substring(start - 1, index + 1);
          continue;
        }
        const value =
          values !== undefined &&
          Object.prototype.hasOwnProperty.call(values, variable)
            ? values[variable]
            : undefined;
        if (value === undefined || value === null) {
          throw new WowRequestError(
            `The service route ${context}.${name} needs its path variable ${variable}.`,
          );
        }
        const what = `The path variable ${variable} of ${context}.${name}`;
        out += catchAll
          ? catchAllPath(String(value), what)
          : pathSegment(String(value), what);
      }
    } else if (depth === 0) {
      out += ch;
    }
  }
  if (depth > 0) {
    out += segment.substring(start - 1);
  }
  return out;
}

/**
 * (internal) The path and query of a call of the route `context`.`name`: its
 * path variables filled from the call's own path values, each one encoded
 * segment (or slash-separated encoded segments for a trailing catch-all
 * `{*rest}`), and its query parameters as text.
 *
 * @throws TypeError when a path variable is missing, invalid, or any template
 *   brace remains unfilled
 */
export function routeRequest(
  context: string,
  name: string,
  route: RouteManifest,
  call: ServiceRouteCall,
): {
  readonly path: string;
  readonly query?: Record<string, string | undefined>;
} {
  const segments = route.path.split('/');
  const path = segments
    .map((segment, index) =>
      fillSegment(
        segment,
        index === segments.length - 1,
        context,
        name,
        call.path,
      ),
    )
    .join('/');
  if (path.includes('{') || path.includes('}')) {
    throw new WowRequestError(
      `The service route ${context}.${name} has an unfilled path template in ${route.path}.`,
    );
  }
  const query = call.query
    ? Object.fromEntries(
        Object.entries(call.query).map(([key, value]) => [
          key,
          value === undefined ? undefined : String(value),
        ]),
      )
    : undefined;
  return query === undefined ? { path } : { path, query };
}
