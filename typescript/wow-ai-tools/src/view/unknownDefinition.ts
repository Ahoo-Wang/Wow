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

import type { ToolJsonObject } from '../core/contract.js';
import { UNLISTED_DATASET_HINT } from '../core/textUtils.js';
import { toolError } from './text.js';
import type { ToolHostContext } from './types.js';

/**
 * The refusal of `definitionId`, which the engine does not hold: `message`
 * says it was not found, unless the host's list of datasets misses a service,
 * since it may be a dataset of theirs.
 */
export async function unknownDefinition(
  host: ToolHostContext,
  definitionId: string,
  message: string,
  extra: Readonly<Record<string, unknown>>,
): Promise<ToolJsonObject> {
  const { missing } = (await host.listDatasets?.()) ?? {};
  if (!missing?.length) return toolError('not_found', message, extra);
  return toolError(
    'failed',
    `No definition "${definitionId}" is registered, but ${missing.map(name => `"${name}"`).join(', ')} gave no listing: it may be a dataset of theirs.`,
    { ...extra, hint: UNLISTED_DATASET_HINT },
  );
}
