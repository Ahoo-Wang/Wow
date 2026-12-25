import assert from 'node:assert/strict'
import {test} from 'node:test'
import {
    canInitializePanZoom,
    cycleFocus,
    hasPositiveFiniteBox,
    isCurrentRender,
} from '../docs/.vitepress/theme/mermaid-zoom.mjs'

test('Mermaid expanded controls cycle focus at either edge', () => {
    assert.equal(cycleFocus(0, 4, true), 3)
    assert.equal(cycleFocus(3, 4, false), 0)
    assert.equal(cycleFocus(-1, 4, false), 0)
    assert.equal(cycleFocus(-1, 4, true), 3)
    assert.equal(cycleFocus(0, 0, false), -1)
})

test('hasPositiveFiniteBox requires strictly positive finite dimensions', () => {
    assert.equal(hasPositiveFiniteBox({width: 636, height: 240}), true)
    assert.equal(hasPositiveFiniteBox({width: 0, height: 240}), false)
    assert.equal(hasPositiveFiniteBox({width: 636, height: 0}), false)
    assert.equal(hasPositiveFiniteBox({width: -10, height: 240}), false)
    assert.equal(hasPositiveFiniteBox({width: Number.NaN, height: 240}), false)
    assert.equal(hasPositiveFiniteBox({width: 636, height: Number.POSITIVE_INFINITY}), false)
    assert.equal(hasPositiveFiniteBox(null), false)
    assert.equal(hasPositiveFiniteBox(undefined), false)
})

test('canInitializePanZoom rejects transient 0x0 or non-finite SVG boxes', () => {
    const validRect = {width: 636, height: 320}
    const validBBox = {width: 520, height: 260}
    assert.equal(canInitializePanZoom(validRect, validBBox), true)
    assert.equal(canInitializePanZoom({width: 0, height: 0}, validBBox), false)
    assert.equal(canInitializePanZoom(validRect, {width: 0, height: 0}), false)
    assert.equal(canInitializePanZoom(validRect, null), false)
    assert.equal(canInitializePanZoom(null, validBBox), false)
    assert.equal(canInitializePanZoom({width: Number.NaN, height: 100}, validBBox), false)
})

test('isCurrentRender ignores stale generations and unmounted components', () => {
    assert.equal(isCurrentRender(2, 2, false), true)
    assert.equal(isCurrentRender(1, 2, false), false)
    assert.equal(isCurrentRender(2, 2, true), false)
})
