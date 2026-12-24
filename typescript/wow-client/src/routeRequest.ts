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

/** A path variable of a route's path, `{name}`. */
const VARIABLE = /\{([A-Za-z][A-Za-z0-9]*)}/g;

/**
 * (internal) The path and query of a call of the route `context`.`name`: its
 * path variables filled from the call's own path values, each one encoded
 * segment, and its query parameters as text.
 *
 * @throws TypeError when a path variable is missing or a path cannot carry it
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
  const path = route.path.replace(VARIABLE, (_, variable: string) => {
    const value =
      call.path !== undefined &&
      Object.prototype.hasOwnProperty.call(call.path, variable)
        ? call.path[variable]
        : undefined;
    if (value === undefined) {
      throw new WowRequestError(
        `The service route ${context}.${name} needs its path variable ${variable}.`,
      );
    }
    return pathSegment(
      String(value),
      `The path variable ${variable} of ${context}.${name}`,
    );
  });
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
