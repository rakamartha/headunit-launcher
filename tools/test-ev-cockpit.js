const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');

const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/index.html'), 'utf8');

// 1. Pastikan tidak ada duplikasi id HTML statis di seluruh markup index.html
const markup = html.slice(0, html.indexOf('<script src="sync-secure.js">'));
const idRegex = /\bid="([^"]+)"/g;
const idCounts = new Map();
let m;
while ((m = idRegex.exec(markup)) !== null) {
    idCounts.set(m[1], (idCounts.get(m[1]) || 0) + 1);
}
const dupIds = [...idCounts.entries()].filter(([, c]) => c > 1);
assert.deepEqual(dupIds, [], 'Duplicate HTML IDs found: ' + JSON.stringify(dupIds));

// 2. Pastikan seluruh elemen penting EV Cockpit & preset lama tersedia
[
    'ev-gear-indicator', 'btn-ev-style-quick', 'ev-power-bar',
    'ev-cluster-canvas', 'ev-cluster-sub', 'ev-cluster-badge',
    'ev-mode-btn-auto', 'ev-mode-btn-tesla', 'ev-mode-btn-su7', 'ev-mode-btn-day',
    'theme-btn-0', 'theme-btn-7', 'quick-shortcuts-grid',
    'ev-media-source-popover', 'ev-active-source-pill', 'ev-active-source-label',
    'offline-map-modal', 'btn-offline-map', 'settings-offline-map-status',
    'hdr-tpms-pill', 'cluster-tpms-overlay', 'center-pill-2', 'tpms-slide-panel', 'tpms-setup-modal', 'settings-tpms-status',
    'hdr-weather-btn', 'hdr-weather-icon', 'hdr-weather-temp', 'ev-weather-popover',
    'speed-value', 'center-track', 'center-pill-0', 'center-pill-1', 'live-map'
].forEach(id => {
    assert(idCounts.has(id), 'Missing required EV Cockpit element #' + id);
});

// 3. Ekstrak modul EV Theme, Map Theme, Speed Render, & EV Cluster ke VM terisolasi
const section = (start, end) => {
    const s = html.indexOf(start);
    const e = html.indexOf(end, s);
    assert(s >= 0 && e > s, `Anchor not found: ${start} -> ${end}`);
    return html.slice(s, e);
};

const mapThemeCode = section('    let mapThemeUserOverrideStyle', '    function centerMapOnCar(');
const speedCode = section('    // Render murni:', '    window.onNativeGpsUpdate =');
const themeCode = section('    const THEME_PRESETS = [', '    // =========================================================================\n    // 12. ZERO-CONFIG OTA UPDATE');

function makeEl(id) {
    const classes = new Set();
    const attrs = new Map();
    return {
        id,
        style: {},
        innerText: '',
        innerHTML: '',
        clientWidth: 380,
        clientHeight: 200,
        width: 380,
        height: 200,
        setAttribute(k, v) { attrs.set(k, String(v)); },
        getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
        querySelector() { return null; },
        querySelectorAll() { return []; },
        getContext() {
            const grad = { addColorStop() {} };
            return {
                createLinearGradient: () => grad,
                save() {}, restore() {}, translate() {}, setTransform() {},
                fillRect() {}, beginPath() {}, moveTo() {}, lineTo() {},
                arcTo() {}, quadraticCurveTo() {}, closePath() {}, fill() {}, stroke() {},
                ellipse() {}, arc() {}, rect() {}, roundRect() {},
                globalAlpha: 1, lineWidth: 1, lineCap: 'butt',
                fillStyle: '', strokeStyle: ''
            };
        },
        classList: {
            add: c => classes.add(c),
            remove: c => classes.delete(c),
            toggle: (c, f) => {
                if (f === undefined) classes.has(c) ? classes.delete(c) : classes.add(c);
                else if (f) classes.add(c); else classes.delete(c);
            },
            contains: c => classes.has(c)
        }
    };
}

const storage = new Map();
const elements = new Map();
const gearSpans = ['P', 'R', 'N', 'D'].map(g => {
    const sp = makeEl('gear-' + g);
    sp.setAttribute('data-gear', g);
    return sp;
});
const gearBox = makeEl('ev-gear-indicator');
gearBox.querySelectorAll = () => gearSpans;
elements.set('ev-gear-indicator', gearBox);

const rootProps = new Map();
const rootAttrs = new Map();
const toasts = [];
let rafCalls = 0;

const ctx = vm.createContext({
    console: { log() {}, warn() {}, error() {} },
    Date,
    localStorage: {
        getItem: k => storage.has(k) ? storage.get(k) : null,
        setItem: (k, v) => storage.set(k, String(v))
    },
    document: {
        documentElement: {
            setAttribute: (k, v) => rootAttrs.set(k, String(v)),
            getAttribute: k => rootAttrs.get(k) || null,
            style: {
                setProperty: (k, v) => rootProps.set(k, String(v))
            }
        },
        getElementById: id => {
            if (!elements.has(id)) elements.set(id, makeEl(id));
            return elements.get(id);
        }
    },
    window: {},
    isDarkMap: true,
    lastAppliedThemeIdx: -1,
    currentActiveTab: 'home',
    isDashboardHidden: () => false,
    showToast: msg => toasts.push(msg),
    requestAnimationFrame: () => ++rafCalls,
    cancelAnimationFrame: () => {}
});

vm.runInContext(mapThemeCode + '\n' + speedCode + '\n' + themeCode, ctx);

// 4. Uji EV Adaptive Day/Night (06:00-17:59 -> day + peta terang, 18:00-05:59 -> tesla + peta gelap)
ctx.dayTime = new Date('2026-12-05T10:30:00');
ctx.nightTime = new Date('2026-12-05T20:15:00');
assert.equal(vm.runInContext("applyEvThemeMode('auto', 'boot', dayTime)", ctx), 'day');
assert.equal(rootAttrs.get('data-ev-theme'), 'day');
assert.equal(rootProps.get('--text-primary'), '#0f172a');
assert.equal(ctx.isDarkMap, false, 'day mode must switch live map to light tiles');
assert.equal(elements.get('btn-ev-style-quick').innerText, 'AUTO \u2022 SIANG');

assert.equal(vm.runInContext('refreshEvThemeIfAuto(nightTime)', ctx), true);
assert.equal(rootAttrs.get('data-ev-theme'), 'tesla');
assert.equal(rootProps.get('--text-primary'), '#f8fafc');
assert.equal(ctx.isDarkMap, true, 'night mode must switch live map to dark tiles');
assert.equal(elements.get('btn-ev-style-quick').innerText, 'AUTO \u2022 MALAM');

// 5. Uji pengalih manual gaya EV & 8 preset warna klasik
vm.runInContext("setEvThemeMode('su7')", ctx);
assert.equal(rootAttrs.get('data-ev-theme'), 'su7');
assert.equal(elements.get('btn-ev-style-quick').innerText, 'EV: SU7');
assert.equal(storage.get('gc_ev_theme_mode_v1'), 'su7');

vm.runInContext('applyThemeByIndex(2, false)', ctx);
assert.equal(rootAttrs.get('data-ev-theme'), 'custom');
assert.equal(rootProps.get('--text-primary'), '#ffffff');
assert.equal(elements.get('btn-ev-style-quick').innerText, 'EV: KUSTOM');

// 6. Uji renderSpeedValue tanpa #speed-arc + gear P/D + power bar + zero-idle canvas loop
vm.runInContext('initEvClusterCanvas(); renderSpeedValue(0);', ctx);
assert.equal(elements.get('speed-value').innerText, 0);
assert.equal(elements.get('ev-power-bar').style.width, '4%');
assert.equal(gearSpans[0].classList.contains('active'), true, 'gear P active at 0 km/h');
assert.equal(gearSpans[3].classList.contains('active'), false, 'gear D inactive at 0 km/h');
assert.equal(rafCalls, 0, 'zero RAF idle loop when parked at 0 km/h');

vm.runInContext('renderSpeedValue(70);', ctx);
assert.equal(elements.get('speed-value').innerText, 70);
assert.equal(elements.get('ev-power-bar').style.width, '50%');
assert.equal(gearSpans[0].classList.contains('active'), false, 'gear P inactive while driving');
assert.equal(gearSpans[3].classList.contains('active'), true, 'gear D active while driving');
assert.equal(rafCalls, 1, 'canvas animation starts only when driving');

// 7. Uji hook opsional EYD 2K vision feed (tetap aman jika tidak dipasang)
vm.runInContext("window.onNativeVisionObjects([{type:'car', lane:0, distM:16}])", ctx);
assert.equal(elements.get('ev-cluster-badge').innerText, 'VISION AI');

// 8. Pastikan tidak ada kilasan warna ungu (#070312 / #9333ea) di :root awal maupun MainActivity.kt
const rootCss = html.slice(html.indexOf(':root {'), html.indexOf('html[data-ev-theme="su7"]'));
assert(!rootCss.includes('#070312') && !rootCss.includes('#9333ea'), ':root must default to EV neutral palette, not Cyber Purple');
assert(html.includes('<html lang="id" data-ev-theme="tesla">'), 'html root must pre-set EV theme before first paint');
const mainKt = fs.readFileSync(path.join(__dirname, '../app/src/main/java/com/pangdash/launcher/MainActivity.kt'), 'utf8');
assert(!mainKt.includes('#070312'), 'MainActivity WebView/container must not use legacy purple #070312 background');
const dockHtml = markup.slice(markup.indexOf('<nav class="hu-dock'), markup.indexOf('</nav>'));
assert(!dockHtml.includes('Ubah'), 'Bottom dock must not render the removed Ubah button');

console.log('EV Cockpit OK: zero duplicate IDs, zero purple flash on boot, offline map UI, clean dock without Ubah, adaptive day/night + map sync.');
