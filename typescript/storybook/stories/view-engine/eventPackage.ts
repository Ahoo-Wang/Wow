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

/**
 * The root package the services' events are declared in. Wow names an event's
 * type by its class, so a definition that names the types has to spell the
 * package of the service it reads. The recorded services answer with this
 * neutral default; set `STORYBOOK_WOW_EVENT_PACKAGE` to the root package of
 * the services a `host` points at, or their events read by class name.
 */
export const EVENT_PACKAGE: string =
  import.meta.env.STORYBOOK_WOW_EVENT_PACKAGE ?? 'com.example';
