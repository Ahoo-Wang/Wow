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
 * `@ahoo-wang/wow-ai-tools/view`: headless view-engine AI tools
 * ({@link createViewEngineTools}) and composed client + view toolset factory
 * ({@link composeWowTools}).
 *
 * Free of React and DOM imports so it can be lazy-loaded in browsers when an
 * assistant opens or run headlessly in Node.
 */
export * from './view/index.js';
