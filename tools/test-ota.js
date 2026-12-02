'use strict';
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/index.html'), 'utf8');
const start = html.indexOf('    const BUILTIN_GITHUB_REPO =');
const end = html.indexOf('    function switchTab(', start);
assert(start > 0 && end > start, 'OTA section must be present');
const otaSource = html.slice(start, end);

const repo = 'rakamartha/headunit-launcher';
const url = `https://github.com/${repo}/releases/download/v1.4-b163/PangDash-Headunit-Launcher.apk`;
const hash = 'b2'.repeat(32);

function makeOtaSandbox() {
    const calls = [];
    const toasts = [];
    const nodes = new Map();
    const context = vm.createContext({
        URL,
        Date,
        Promise,
        setTimeout: fn => { fn(); return 1; },
        window: {
            AndroidBridge: {
                getOtaRepository: () => repo,
                getAppVersion: () => '1.4',
                getAppVersionCode: () => 162,
                startUpdateDownloadWithHash: (...args) => calls.push(args),
                startUpdateDownload: () => { throw new Error('Unverified legacy download must not run'); }
            }
        },
        navigator: { onLine: true },
        document: {
            getElementById: id => {
                if (!nodes.has(id)) {
                    nodes.set(id, {
                        style: {},
                        innerText: '',
                        classList: { add() {}, remove() {}, toggle() {} }
                    });
                }
                return nodes.get(id);
            }
        },
        fetch: async () => { throw new Error('Unexpected fetch'); },
        showToast: msg => toasts.push(msg),
        console
    });
    vm.runInContext(otaSource, context);
    return { context, calls, toasts, nodes, run: code => vm.runInContext(code, context) };
}

async function main() {
    // 1. Strict URL pinning to own repo
    {
        const s = makeOtaSandbox();
        assert.strictEqual(s.run(`isValidApkDownloadUrl(${JSON.stringify(url)})`), true);
        for (const bad of [
            url.replace('https:', 'http:'),
            url.replace(repo, 'other/repo'),
            url.replace('headunit-launcher', 'app-headunit'),
            url.replace('github.com', 'github.com.evil.example'),
            url.replace('github.com', 'user@github.com'),
            url.replace('v1.4-b163', '..'),
            url.replace('v1.4-b163', '%2e%2e'),
            url + '?redirect=other',
            url + '#frag',
            'https://release-assets.githubusercontent.com/PangDash-Headunit-Launcher.apk'
        ]) {
            assert.strictEqual(s.run(`isValidApkDownloadUrl(${JSON.stringify(bad)})`), false, bad);
        }
        s.context.window.AndroidBridge.getOtaRepository = () => 'fork/pangdash';
        assert.strictEqual(s.run(`isValidApkDownloadUrl(${JSON.stringify(url)})`), false);
        assert.strictEqual(s.run(`isValidApkDownloadUrl(${JSON.stringify(url.replace(repo, 'fork/pangdash'))})`), true);
    }

    // 2. Mandatory SHA-256 before native download
    {
        const s = makeOtaSandbox();
        s.run(`pendingOtaApkUrl = ${JSON.stringify(url)}; pendingOtaSha256 = ''; startOtaDownload();`);
        assert.strictEqual(s.calls.length, 0, 'Missing SHA-256 must block download');
        s.run(`pendingOtaSha256 = '${hash}'; startOtaDownload();`);
        assert.deepStrictEqual(s.calls, [[url, hash]]);
    }

    // 3. Sidecar .sha256 & API digest parsing
    {
        const s = makeOtaSandbox();
        const release = {
            assets: [
                { name: 'PangDash-Headunit-Launcher.apk', browser_download_url: url },
                { name: 'PangDash-Headunit-Launcher.apk.sha256', browser_download_url: url + '.sha256' }
            ]
        };
        s.context.fixture = release;
        s.context.fetch = async req => {
            assert.strictEqual(req, url + '.sha256');
            return { ok: true, text: async () => hash + '  dist_apk/PangDash-Headunit-Launcher.apk\n' };
        };
        assert.strictEqual(await s.run('fetchOtaChecksum(fixture)'), hash);
        release.assets[1].browser_download_url = 'https://evil.example/fake.sha256';
        assert.strictEqual(await s.run('fetchOtaChecksum(fixture)'), '');
        release.assets[0].digest = 'sha256:' + hash;
        assert.strictEqual(await s.run('fetchOtaChecksum(fixture)'), hash);
    }

    // 4. Error vs latest vs update available
    {
        const s = makeOtaSandbox();
        s.context.fetch = async () => ({ ok: false, status: 503 });
        await s.run('checkForOtaUpdates()');
        assert.strictEqual(s.nodes.get('ota-latest-title').innerText, 'Gagal Memeriksa Pembaruan');
        assert.strictEqual(s.nodes.get('ota-card-status-badge').innerText, 'Gagal Memeriksa Pembaruan');

        const release = {
            tag_name: 'v1.4-b163',
            body: 'Perbaikan b163',
            assets: [{ name: 'PangDash-Headunit-Launcher.apk', browser_download_url: url }]
        };
        s.context.fetch = async req => {
            if (req.includes('api.github.com')) return { ok: true, status: 200, json: async () => release };
            return { ok: false, status: 404 };
        };
        await s.run('checkForOtaUpdates()');
        assert.strictEqual(s.nodes.get('ota-latest-title').innerText, 'Gagal Memeriksa Pembaruan', 'Release without SHA-256 must fail closed');

        release.assets[0].digest = 'sha256:' + hash;
        await s.run('checkForOtaUpdates()');
        assert.strictEqual(s.nodes.get('update-version-text').innerText, 'v1.4');
        assert.strictEqual(s.run('pendingOtaSha256'), hash);

        release.tag_name = 'v1.4-b162';
        await s.run('checkForOtaUpdates()');
        assert.strictEqual(s.nodes.get('ota-latest-title').innerText, 'Sudah Versi Terbaru');
    }

    // 5. Service cards must not interpolate comp.id into inline onclick handlers
    assert(!html.includes("openServiceCompDetail('${comp.id}')"), 'Service card must not use inline onclick with comp.id');
    assert(!html.includes("quickResetServiceComponent('${comp.id}')"), 'Reset button must not use inline onclick with comp.id');

    console.log('OTA & XSS hardening OK: URL pinning, mandatory SHA-256, .sha256 sidecar, error state, delegated service actions.');
}

main().catch(err => { console.error(err); process.exitCode = 1; });
