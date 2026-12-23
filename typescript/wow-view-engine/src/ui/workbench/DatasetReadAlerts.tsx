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

import { cn } from 'cn';
import { listParam } from '../../model/index.js';
import type { DatasetsState } from '../../react/useDatasets.js';
import type { DatasetMissing } from '../../runtime/datasetResources.js';
import { Alert, AlertDescription } from '../components/alert.js';
import type { useViewMessages } from '../kit/MessagesProvider.js';

/** The services `missing` names, each once: two catalogs may miss the same one. */
export function missingServices(missing: readonly DatasetMissing[]): string[] {
  return [...new Set(missing.map(({ upstream }) => upstream))];
}

/**
 * What the last read of the datasets could not say, above whatever it read:
 * why it failed, and whose datasets may be missing. Nothing after a read that
 * said all.
 */
export function DatasetReadAlerts({
  served: { error, missing },
  messages,
  className,
}: {
  served: Pick<DatasetsState, 'error' | 'missing'>;
  messages: ReturnType<typeof useViewMessages>;
  className?: string;
}) {
  if (!error && missing.length === 0) return null;
  return (
    <div className={cn('fve:flex fve:flex-col fve:gap-2', className)}>
      {error && (
        <Alert variant="destructive" data-slot="dataset-failed">
          <AlertDescription>{messages.issue(error)}</AlertDescription>
        </Alert>
      )}
      {missing.length > 0 && (
        <Alert data-slot="dataset-missing">
          <AlertDescription>
            {messages.label('label.dataset.missing', {
              services: listParam(missingServices(missing)),
            })}
          </AlertDescription>
        </Alert>
      )}
    </div>
  );
}
