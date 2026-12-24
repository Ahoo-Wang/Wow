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

import { WowRequestError } from './requestError.js';

// What a browser drops from an address, or reads as a slash, before it looks
// for a host: `/\t/host` and `/\\host` are `//host`.
// eslint-disable-next-line no-control-regex
const HIDDEN = /[\\\u0000-\u001f\u007f]/;

/**
 * A dataset entry's path as the client sends to it: one on the service's own
 * base address, starting with a single `/`. An entry comes from a service's
 * answer, and the request carries the caller's credentials, so a path that
 * names a host of its own (a scheme, `//host`) is refused, and nothing is sent.
 */
export function servicePath(path: unknown, name: string): string {
  if (typeof path !== 'string' || path.trim() === '')
    throw new WowRequestError(`${name} must be a non-empty string.`);
  if (!path.startsWith('/') || path.startsWith('//') || HIDDEN.test(path))
    throw new WowRequestError(
      `${name} must be a path of the service, starting with a single "/": nothing was sent.`,
    );
  return path;
}
