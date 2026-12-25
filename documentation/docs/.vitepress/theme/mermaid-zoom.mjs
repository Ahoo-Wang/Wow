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

export const cycleFocus = (index, size, reverse) => {
    if (size <= 0) return -1
    if (index < 0) return reverse ? size - 1 : 0
    return (index + (reverse ? -1 : 1) + size) % size
}

export const hasPositiveFiniteBox = (box) =>
    Boolean(box) &&
    Number.isFinite(box.width) &&
    Number.isFinite(box.height) &&
    box.width > 0 &&
    box.height > 0

export const canInitializePanZoom = (rect, bbox) =>
    hasPositiveFiniteBox(rect) && hasPositiveFiniteBox(bbox)

export const isCurrentRender = (generation, currentGeneration, unmounted) =>
    !unmounted && generation === currentGeneration
