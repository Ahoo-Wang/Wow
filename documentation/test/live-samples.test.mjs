import assert from 'node:assert/strict'
import {mkdirSync, mkdtempSync, readFileSync, writeFileSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {test} from 'node:test'
import {liveSamples} from '../docs/.vitepress/live-samples.mjs'

test('liveSamples reads frozen sample changes directly when rendering Markdown', () => {
    const fake = mkdtempSync(join(tmpdir(), 'live-samples-'))
    mkdirSync(join(fake, 'frozen'), {recursive: true})
    const sample = join(fake, 'frozen/rows.json')
    writeFileSync(sample, '{\n  "row" : {\n    "amount" : 19.50\n  }\n}\n')

    const rules = []
    const md = {
        core: {
            ruler: {
                before(target, name, fn) {
                    rules.push({target, name, fn})
                },
            },
        },
    }
    liveSamples(md, fake)
    assert.equal(rules.length, 1)

    const markdown = '<!-- sample: frozen/rows.json#row -->\n\n```json\n{"stale": true}\n```\n'
    const first = {src: markdown}
    rules[0].fn(first)
    assert.ok(first.src.includes('"amount": 19.50'), first.src)

    writeFileSync(sample, '{\n  "row" : {\n    "amount" : 42.75\n  }\n}\n')
    const second = {src: markdown}
    rules[0].fn(second)
    assert.ok(second.src.includes('"amount": 42.75'), second.src)
    assert.ok(!second.src.includes('"amount": 19.50'), second.src)
})

test('built EN and ZH protocols pages include stored log frozen samples', () => {
    for (const rel of ['reference/protocols.html', 'zh/reference/protocols.html']) {
        const html = readFileSync(new URL(`../docs/.vitepress/dist/${rel}`, import.meta.url), 'utf8')
        assert.ok(html.includes('wow_log__shop__order__shape'), `${rel} missing PostgreSQL DDL sample`)
        assert.ok(html.includes('19.50'), `${rel} missing PostgreSQL/MongoDB row sample`)
        assert.ok(html.includes('access_as_of_epoch'), `${rel} missing MongoDB document sample`)
        assert.ok(html.includes('version_key'), `${rel} missing MongoDB indexes sample`)
        assert.ok(html.includes('wow.rejection.code'), `${rel} missing rejection stream sample`)
    }
})
