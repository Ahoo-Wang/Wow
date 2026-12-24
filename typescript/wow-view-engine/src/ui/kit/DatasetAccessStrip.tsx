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

import type { DatasetAccessDescriptor } from '@ahoo-wang/wow-client/dsl';
import type { FieldDefinition } from '../../model/index.js';
import { useViewMessages } from './MessagesProvider.js';
import { StatusStrip } from './StatusStrip.js';

/**
 * Compact neutral info strip communicating active row-level access scoping or
 * column masking declared on `QueryModelDescriptor.access`.
 */
export function DatasetAccessStrip({
  access,
  fields,
  className,
}: {
  access: DatasetAccessDescriptor | undefined;
  fields?: readonly FieldDefinition[];
  className?: string;
}) {
  const messages = useViewMessages();
  if (!access) return null;
  const masked = access.maskedColumns ?? [];
  const joinMasks = access.joinMasks ?? [];
  const maskedCount = new Set([
    ...masked,
    ...joinMasks.flatMap(entry => entry.columns),
  ]).size;
  if (!access.scoped && maskedCount === 0) return null;

  const labelFor = (path: string) => {
    const found = fields?.find(field => field.name === path);
    return found ? messages.say(found.label) : path;
  };
  const title =
    access.scoped && maskedCount > 0
      ? messages.label('label.dataset.access.scoped-and-masked', {
          count: maskedCount,
        })
      : access.scoped
        ? messages.label('label.dataset.access.scoped')
        : messages.label('label.dataset.access.masked', {
            count: maskedCount,
          });
  const details: string[] = [
    ...masked.map(column =>
      messages.label('label.dataset.access.masked-column', {
        column: labelFor(column),
      }),
    ),
    ...joinMasks.map(entry =>
      messages.label('label.dataset.access.join-mask', {
        source: entry.source,
        columns: entry.columns
          .map(labelFor)
          .join(messages.label('label.filter.join')),
      }),
    ),
  ];

  return (
    <StatusStrip
      tone="info"
      slot="dataset-access-strip"
      title={title}
      details={details.length > 0 ? details : undefined}
      className={className}
    />
  );
}
