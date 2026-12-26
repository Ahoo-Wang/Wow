import assert from 'node:assert/strict'
import {mkdirSync, mkdtempSync, readFileSync, writeFileSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {test} from 'node:test'
import {liveSamples, liveSamplesPlugin} from '../docs/.vitepress/live-samples.mjs'

test('liveSamples and liveSamplesPlugin read frozen sample changes directly from empty or stale fences', () => {
    const fake = mkdtempSync(join(tmpdir(), 'live-samples-'))
    mkdirSync(join(fake, 'backends/mongo/src/test/resources/frozen'), {recursive: true})
    const sample = join(fake, 'backends/mongo/src/test/resources/frozen/rows.json')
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

    const plugin = liveSamplesPlugin(fake)
    const emptyMarkdown =
        '<!-- sample: backends/mongo/src/test/resources/frozen/rows.json#row -->\n\n```json\n```\n'
    const first = {src: emptyMarkdown}
    rules[0].fn(first)
    assert.ok(first.src.includes('"amount": 19.50'), first.src)
    assert.ok(plugin.transform(emptyMarkdown, '/tmp/page.md').includes('"amount": 19.50'))

    writeFileSync(sample, '{\n  "row" : {\n    "amount" : 42.75\n  }\n}\n')
    const second = {src: emptyMarkdown}
    rules[0].fn(second)
    assert.ok(second.src.includes('"amount": 42.75'), second.src)
    assert.ok(!second.src.includes('"amount": 19.50'), second.src)
    const transformed = plugin.transform(emptyMarkdown, '/tmp/page.md')
    assert.ok(transformed.includes('"amount": 42.75'), transformed)
    assert.ok(!transformed.includes('"amount": 19.50'), transformed)
})

test('VitePress config wires liveSamples in markdown.config and liveSamplesPlugin before llmstxt', () => {
    const config = readFileSync(new URL('../docs/.vitepress/config.mts', import.meta.url), 'utf8')
    const pluginIdx = config.indexOf('liveSamplesPlugin()')
    const llmsIdx = config.indexOf('llmstxt(')
    assert.ok(pluginIdx >= 0, 'config.mts must register liveSamplesPlugin()')
    assert.ok(llmsIdx > pluginIdx, 'liveSamplesPlugin() must run before llmstxt()')
    assert.ok(config.includes('md.use(liveSamples)'), 'config.mts must register md.use(liveSamples)')
})

test('protocols.md keeps no second copy of frozen log samples while built HTML, Markdown and llms-full expand them', () => {
    const sampleOnlyTokens = [
        'wow_log__shop__order__shape',
        'cmd-2',
        '19.50',
        '2:t1vip',
        'req-void-1',
        'WithdrawalRefused',
        '43bfa906ccc015f9',
        'wow:b3281c3c-75c1-38a4-8549-5990c7fa0812',
        '1760950800042',
        '0xefd01f60ba992926',
    ]
    for (const sourceRel of ['en/reference/protocols.md', 'zh/reference/protocols.md']) {
        const source = readFileSync(new URL(`../docs/${sourceRel}`, import.meta.url), 'utf8')
        for (const token of sampleOnlyTokens) {
            assert.ok(
                !source.includes(token),
                `${sourceRel} must not duplicate frozen sample token ${token} in Markdown`,
            )
        }
    }
    const builtOutputs = [
        'reference/protocols.html',
        'zh/reference/protocols.html',
        'reference/protocols.md',
        'zh/reference/protocols.md',
        'llms-full.txt',
    ]
    for (const rel of builtOutputs) {
        const content = readFileSync(new URL(`../docs/.vitepress/dist/${rel}`, import.meta.url), 'utf8')
        for (const token of sampleOnlyTokens) {
            assert.ok(content.includes(token), `${rel} missing expanded frozen sample token ${token}`)
        }
    }
})
