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

import type { ViewSource } from '@ahoo-wang/wow-view-engine';
import { ordersDescriptor, read } from '../fixtures/descriptor.js';

/**
 * What the source of `ordersDefinition` says of itself: that it leaves the
 * groups of few records out of its answers, or nothing of that (#10806).
 * What it says anew is another `version` of it. Without `records` no record
 * may be read either, as a Wow server says beside hidden groups: that
 * contradicts a definition which declares a record view.
 */
export function describing(
  hidesGroups: boolean,
  version = 1,
  records = true,
): Pick<ViewSource, 'describe'> {
  const said = ordersDescriptor({ version: `sha256:orders-${version}` });
  return {
    describe: () =>
      Promise.resolve(
        read({
          ...said,
          record: records ? said.record : { ...said.record, paging: [] },
          analysis: { ...said.analysis, ...(hidesGroups && { hidesGroups }) },
        }),
      ),
  };
}
