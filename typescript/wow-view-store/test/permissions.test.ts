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

import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, expectTypeOf, it, vi } from 'vitest';
import type { ViewPermissions } from '@ahoo-wang/wow-view-engine';
import {
  createRoleViewPermissions,
  VIEW_STORE_ROLES,
  type ViewStoreRole,
} from '../src/index.js';

const ROOT = join(import.meta.dirname, '../../..');
const KOTLIN_ROLES = join(
  ROOT,
  'platform/view-store/view-store-server/src/main/kotlin/me/ahoo/wow/viewstore/server/ViewStoreRoles.kt',
);

describe('VIEW_STORE_ROLES', () => {
  it('matches Kotlin ViewStoreRoles.kt verbatim', () => {
    const source = readFileSync(KOTLIN_ROLES, 'utf8');
    const sharedMatch =
      /const val SHARED_WRITER:\s*String\s*=\s*"([^"]+)"/.exec(source);
    const systemMatch =
      /const val SYSTEM_WRITER:\s*String\s*=\s*"([^"]+)"/.exec(source);
    expect(sharedMatch?.[1]).toBe(VIEW_STORE_ROLES.SHARED_WRITER);
    expect(systemMatch?.[1]).toBe(VIEW_STORE_ROLES.SYSTEM_WRITER);
    expect(VIEW_STORE_ROLES).toEqual({
      SHARED_WRITER: 'view-store.shared-writer',
      SYSTEM_WRITER: 'view-store.system-writer',
    });
    expectTypeOf<ViewStoreRole>().toEqualTypeOf<
      'view-store.shared-writer' | 'view-store.system-writer'
    >();
  });
});

describe('createRoleViewPermissions', () => {
  it('denies all writes when readRoles returns null or undefined (unauthenticated)', () => {
    for (const absent of [null, undefined] as const) {
      const resolve = createRoleViewPermissions(() => absent);
      const perms = resolve('orders');
      expectTypeOf(perms).toEqualTypeOf<ViewPermissions>();
      expect(perms.createPersonal).toBe(false);
      expect(perms.createShared).toBe(false);
      expect(perms.reorder).toBe(false);
      expect(perms.setDefault).toBe(false);
      expect(perms.editSystem).toBe(false);
      expect(perms.editDatasetWording).toBe(false);
      expect(perms.instance('v-1')).toEqual({
        save: false,
        rename: false,
        delete: false,
        changeAudience: false,
      });
      expect(perms.instance('system:default')).toEqual({
        save: false,
        rename: false,
        delete: false,
        changeAudience: false,
      });
    }
  });

  it('allows personal views only for authenticated callers without writer roles', () => {
    for (const empty of [[], new Set<string>(), ['other.role']] as const) {
      const perms = createRoleViewPermissions(() => empty)('orders');
      expect(perms.createPersonal).toBe(true);
      expect(perms.createShared).toBe(false);
      expect(perms.reorder).toBe(true);
      expect(perms.setDefault).toBe(true);
      expect(perms.editSystem).toBe(false);
      expect(perms.editDatasetWording).toBe(false);
      expect(perms.instance('v-1')).toEqual({
        save: true,
        rename: true,
        delete: true,
        changeAudience: false,
      });
      expect(perms.instance('system:default')).toEqual({
        save: false,
        rename: false,
        delete: false,
        changeAudience: false,
      });
    }
  });

  it('grants shared view, audience change, and dataset wording edits for SHARED_WRITER', () => {
    const perms = createRoleViewPermissions(() => [
      VIEW_STORE_ROLES.SHARED_WRITER,
    ])('orders');
    expect(perms.createPersonal).toBe(true);
    expect(perms.createShared).toBe(true);
    expect(perms.reorder).toBe(true);
    expect(perms.setDefault).toBe(true);
    expect(perms.editSystem).toBe(false);
    expect(perms.editDatasetWording).toBe(true);
    expect(perms.instance('v-1')).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: true,
    });
    expect(perms.instance('system:default')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });
  });

  it('grants editSystem only for SYSTEM_WRITER', () => {
    const perms = createRoleViewPermissions(
      () => new Set([VIEW_STORE_ROLES.SYSTEM_WRITER]),
    )('orders');
    expect(perms.createPersonal).toBe(true);
    expect(perms.createShared).toBe(false);
    expect(perms.reorder).toBe(true);
    expect(perms.setDefault).toBe(true);
    expect(perms.editSystem).toBe(true);
    expect(perms.editDatasetWording).toBe(false);
    expect(perms.instance('v-1')).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: false,
    });
    expect(perms.instance('system:default')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });
  });

  it('grants both shared and system permissions when caller holds both roles', () => {
    const perms = createRoleViewPermissions(() => [
      VIEW_STORE_ROLES.SHARED_WRITER,
      VIEW_STORE_ROLES.SYSTEM_WRITER,
    ])('orders');
    expect(perms.createShared).toBe(true);
    expect(perms.editSystem).toBe(true);
    expect(perms.editDatasetWording).toBe(true);
    expect(perms.instance('v-1').changeAudience).toBe(true);
    expect(perms.instance('system:configured')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });
  });

  it('passes definitionId and reads live roles on each invocation', () => {
    let roles: readonly string[] | null = null;
    const readRoles = vi.fn((definitionId: string) =>
      definitionId ? roles : null,
    );
    const resolve = createRoleViewPermissions(readRoles);

    expect(resolve('def-a').createPersonal).toBe(false);
    expect(readRoles).toHaveBeenLastCalledWith('def-a');

    roles = [];
    expect(resolve('def-b').createPersonal).toBe(true);
    expect(resolve('def-b').createShared).toBe(false);
    expect(readRoles).toHaveBeenLastCalledWith('def-b');

    roles = [VIEW_STORE_ROLES.SHARED_WRITER];
    expect(resolve('def-c').createShared).toBe(true);
    expect(readRoles).toHaveBeenLastCalledWith('def-c');
  });
});
