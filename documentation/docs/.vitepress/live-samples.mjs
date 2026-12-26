import { fileURLToPath } from 'node:url';
import { syncSamples } from '../../../.github/scripts/docs-samples.mjs';

const REPO_ROOT = fileURLToPath(new URL('../../..', import.meta.url));

/**
 * Resolves `<!-- sample: <path>[#<selector>] -->` blocks from their repository
 * source files during the VitePress Markdown render, so a change to a frozen
 * sample immediately updates the built HTML page without maintaining a second copy.
 */
export function liveSamples(md, root = REPO_ROOT) {
    md.core.ruler.before('block', 'wow-live-samples', state => {
        if (state.src.includes('<!-- sample:')) {
            state.src = syncSamples(state.src, root);
        }
    });
}

/**
 * Vite pre-transform plugin that expands `<!-- sample: ... -->` blocks before
 * `vitepress-plugin-llms` collects Markdown, so generated `.md` endpoints and
 * `llms-full.txt` also include live frozen samples with no second copy in Git.
 */
export function liveSamplesPlugin(root = REPO_ROOT) {
    return {
        name: 'wow-live-samples',
        enforce: 'pre',
        transform(code, id) {
            if (!id.endsWith('.md') || !code.includes('<!-- sample:')) {
                return null;
            }
            const synced = syncSamples(code, root);
            return synced === code ? null : synced;
        },
    };
}
