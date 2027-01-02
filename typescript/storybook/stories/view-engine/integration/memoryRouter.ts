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

import { useMemo, useState } from 'react';
import type { ViewLocation, ViewRouter } from '@ahoo-wang/wow-view-engine/ui';

// Step 3, a router of your own: the port is three members, `location`,
// `go` and `href`. This one keeps the address in memory — what the example
// runs on, inside Storybook's frame, with no shareable document URL
// (`href` returns `null`); over a URL-backed router, `location` is where
// it is, `go` is its navigate and `href` is its link address.
export function useMemoryRouter(start: string): ViewRouter {
  const [location, setLocation] = useState<ViewLocation>(() => at(start));
  // A new object when the location moves, the same one while it does not:
  // everything that reads the address reads it again when it is new.
  return useMemo(
    () => ({
      location,
      go: (path, options) => setLocation(at(path, options?.state)),
      href: () => null,
    }),
    [location],
  );
}

function at(path: string, state: unknown = null): ViewLocation {
  const hashAt = path.indexOf('#');
  const beforeHash = hashAt < 0 ? path : path.slice(0, hashAt);
  const hash = hashAt < 0 ? '' : path.slice(hashAt);
  const query = beforeHash.indexOf('?');
  return {
    pathname: query < 0 ? beforeHash : beforeHash.slice(0, query),
    search: query < 0 ? '' : beforeHash.slice(query),
    ...(hash ? { hash } : {}),
    state,
  };
}
