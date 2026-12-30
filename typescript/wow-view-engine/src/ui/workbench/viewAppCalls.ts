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

import { ViewStoreError } from '../../model/index.js';
import type { ReadOptions, ViewStore } from '../../store/ViewStore.js';

/**
 * Makes `call` on an app's store once it is known which one it is
 * (`viewAppStore.ts`). The caller is the one who asked: judged at the last
 * moment before `call`, so that a write which waited is never sent for
 * whoever came after them.
 */
export type OnStore = <T>(
  options: ReadOptions | undefined,
  call: (store: ViewStore) => Promise<T>,
) => Promise<T>;

/** Every read and write of a store, each made on the one `on` finds. */
export function callsOver(
  on: OnStore,
): Omit<
  ViewStore,
  'local' | 'permissions' | 'changeAudience' | 'forgetCaller'
> {
  return {
    list: (definitionId, options) =>
      on(options, store => store.list(definitionId, options)),
    get: (id, options) => on(options, store => store.get(id, options)),
    create: (input, options) =>
      on(options, store => store.create(input, options)),
    save: (id, config, revision, options) =>
      on(options, store => store.save(id, config, revision, options)),
    rename: (id, title, revision, options) =>
      on(options, store => store.rename(id, title, revision, options)),
    delete: (id, revision, options) =>
      on(options, store => store.delete(id, revision, options)),
    getPreferences: (definitionId, options) =>
      on(options, store => store.getPreferences(definitionId, options)),
    setPreferences: (definitionId, preferences, options) =>
      on(options, store =>
        store.setPreferences(definitionId, preferences, options),
      ),
  };
}

/** The move to another audience, refused by a store that turns out to have none. */
export function audienceOver(
  on: OnStore,
): NonNullable<ViewStore['changeAudience']> {
  return (id, audience, revision, options) =>
    on(options, async store => {
      if (!store.changeAudience)
        throw new ViewStoreError(
          'UNSUPPORTED',
          'The view store cannot move a view to another audience.',
        );
      return store.changeAudience(id, audience, revision, options);
    });
}
