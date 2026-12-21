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

import type { ViewEngine } from '../../runtime/index.js';
import { Skeleton } from '../components/skeleton.js';
import { useViewMessages } from '../kit/MessagesProvider.js';

/**
 * What a quick embed draws while the page has not said what it is narrowed
 * to: which fields it waits for, in the place of the result, and no query.
 */
export function ScopeWaiting({
  engine,
  fields,
}: {
  engine: ViewEngine;
  fields: readonly string[];
}) {
  const messages = useViewMessages();
  // A quick embed's engine holds the one dataset it is over.
  const [definition] = engine.definitions.values();
  const named = fields.map(name => {
    const field =
      definition?.kind === 'data'
        ? definition.fields.find(each => each.name === name)
        : undefined;
    return field?.label ?? name;
  });
  return (
    <div data-slot="embed-scope-waiting">
      <p
        role="status"
        className="fve:mb-2 fve:text-sm fve:text-muted-foreground"
      >
        {messages.label('label.embed.scope-waiting', {
          fields: named.join(messages.label('label.filter.join')),
        })}
      </p>
      <Skeleton aria-hidden="true" className="fve:h-24 fve:w-full" />
    </div>
  );
}
