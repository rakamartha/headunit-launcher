const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');

const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/index.html'), 'utf8');
const section = (start, end) => {
    const s = html.indexOf(start);
    const e = html.indexOf(end, s);
    assert(s >= 0 && e > s, `Anchor not found: ${start} -> ${end}`);
    return html.slice(s, e);
};

// 1. Pastikan seluruh elemen penting USB TPMS ada di markup HTML
[
    'hdr-tpms-pill', 'hdr-tpms-dot', 'hdr-tpms-text',
    'cluster-tpms-overlay', 'cluster-tpms-alert',
    'mini-tpms-fl', 'mini-tpms-fr', 'mini-tpms-rl', 'mini-tpms-rr',
    'center-pill-2', 'pill-tpms-dot', 'tpms-slide-panel',
    'tpms-card-fl', 'tpms-card-fr', 'tpms-card-rl', 'tpms-card-rr',
    'wheel-tpms-fl', 'wheel-tpms-fr', 'wheel-tpms-rl', 'wheel-tpms-rr',
    'tpms-setup-modal', 'tpms-usb-device-list', 'tpms-raw-hex-box', 'settings-tpms-status'
].forEach(id => {
    assert(html.includes(`id="${id}"`), `Missing TPMS element #${id}`);
});

const tpmsCode = section('    // 13. MODUL USB TPMS', '    // Akhir Modul USB TPMS');

function makeEl(id = '') {
    const classes = new Set();
    const attrs = new Map();
    const children = [];
    return {
        id,
        style: {},
        innerText: '',
        textContent: '',
        value: '',
        checked: false,
        children,
        get firstChild() { return children[0] || null; },
        appendChild(c) { children.push(c); return c; },
        removeChild(c) {
            const idx = children.indexOf(c);
            if (idx >= 0) children.splice(idx, 1);
            return c;
        },
        setAttribute(k, v) { attrs.set(k, String(v)); },
        getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
        classList: {
            add: c => classes.add(c),
            remove: c => classes.delete(c),
            toggle: (c, f) => {
                if (f === undefined) classes.has(c) ? classes.delete(c) : classes.add(c);
                else if (f) classes.add(c);
                else classes.delete(c);
            },
            contains: c => classes.has(c)
        }
    };
}

const storage = new Map();
const elements = new Map();
const getEl = id => {
    if (!elements.has(id)) elements.set(id, makeEl(id));
    return elements.get(id);
};
const unitLabels = [makeEl(), makeEl(), makeEl(), makeEl()];
const bridgeCalls = [];
const toasts = [];

const ctx = vm.createContext({
    console: { log() {}, warn() {}, error() {} },
    Date,
    localStorage: {
        getItem: k => storage.has(k) ? storage.get(k) : null,
        setItem: (k, v) => storage.set(k, String(v))
    },
    document: {
        getElementById: getEl,
        createElement: tag => makeEl(tag),
        querySelectorAll: sel => sel === '.tpms-unit-lbl' ? unitLabels : []
    },
    window: {
        AndroidBridge: {
            configureUsbTpms: (...args) => bridgeCalls.push(['configureUsbTpms', ...args]),
            connectUsbTpms: dev => bridgeCalls.push(['connectUsbTpms', dev]),
            disconnectUsbTpms: () => bridgeCalls.push(['disconnectUsbTpms']),
            queryUsbTpms: () => bridgeCalls.push(['queryUsbTpms']),
            swapTpmsTires: (a, b) => bridgeCalls.push(['swapTpmsTires', a, b]),
            startTpmsPair: pos => bridgeCalls.push(['startTpmsPair', pos]),
            stopTpmsPair: () => bridgeCalls.push(['stopTpmsPair']),
            listUsbTpmsDevicesJson: () => JSON.stringify([
                {
                    deviceName: '/dev/bus/usb/001/002',
                    vendorId: '0x1A86',
                    productId: '0x7523',
                    productName: '<img src=x onerror=alert(1)> USB TPMS',
                    chipType: 'CH340/CH341',
                    likelyTpms: true,
                    hasPermission: true
                }
            ])
        }
    },
    showToast: msg => toasts.push(msg),
    queueAutoSyncPayload: force => bridgeCalls.push(['queueAutoSyncPayload', !!force]),
    setInterval: () => 1,
    setTimeout: () => 1
});

vm.runInContext(tpmsCode + '\ninitTpmsModule();', ctx);

// 2. Kondisi awal: siaga, overlay 4 sudut otomatis disembunyikan agar cluster bersih
assert(getEl('cluster-tpms-overlay').classList.contains('hidden'), 'cluster overlay must stay hidden before TPMS connects');
assert.equal(getEl('hdr-tpms-text').innerText, 'TPMS \u2022 Siaga');

// 3. Terima paket USB native normal (4 ban OK) -> overlay tampil, semua roda hijau
vm.runInContext(`
    window.onNativeTpmsStatus('CONNECTED', 'Terhubung: CH340/CH341 • 19200 bps', 'CH340 (1A86:7523)');
    window.onNativeTpmsUpdate(JSON.stringify({
        connected: true,
        chip: 'CH340/CH341',
        totalPackets: 4,
        lastPacketAtMs: Date.now(),
        rawHexLog: ['FL 33.0PSI 32C | 55 AA 08 00 42 52 00 E8'],
        tires: {
            fl: { hasData: true, psi: 33.0, tempC: 32, lowBattery: false, airLeak: false, noSignal: false, sensorId: 'A4F2' },
            fr: { hasData: true, psi: 33.2, tempC: 32, lowBattery: false, airLeak: false, noSignal: false, sensorId: 'B19C' },
            rl: { hasData: true, psi: 34.0, tempC: 31, lowBattery: false, airLeak: false, noSignal: false, sensorId: 'C81E' },
            rr: { hasData: true, psi: 34.1, tempC: 31, lowBattery: false, airLeak: false, noSignal: false, sensorId: 'D509' }
        }
    }));
`, ctx);

assert(!getEl('cluster-tpms-overlay').classList.contains('hidden'), 'cluster overlay must appear when TPMS has data');
assert.equal(getEl('hdr-tpms-text').innerText, 'TPMS \u2022 4 Ban OK');
assert.equal(getEl('tpms-val-fl').innerText, '33');
assert.equal(getEl('mini-tpms-rr-psi').innerText, '34 PSI');
assert.equal(getEl('wheel-tpms-fl').getAttribute('fill'), '#10b981');
assert(getEl('tpms-raw-hex-box').textContent.includes('55 AA 08'));

// 4. Konversi satuan Bar & kPa
vm.runInContext("setTpmsUnit('Bar');", ctx);
assert.equal(getEl('tpms-val-fl').innerText, '2,3');
assert.equal(getEl('mini-tpms-fl-psi').innerText, '2,3 Bar');
vm.runInContext("setTpmsUnit('kPa');", ctx);
assert.equal(getEl('tpms-val-fl').innerText, '228');
vm.runInContext("setTpmsUnit('PSI');", ctx);

// 5. Alarm ban kempes & bocor cepat -> banner darurat + header merah berkedip
vm.runInContext("startTpmsDemoScenario('flat');", ctx);
assert(!getEl('cluster-tpms-alert').classList.contains('hidden'), 'flat tire must trigger emergency banner');
assert(getEl('hdr-tpms-pill').classList.contains('warn-pulse'), 'header TPMS pill must pulse on flat tire');
assert.equal(getEl('tpms-badge-rr').innerText, 'KEMPES!');
assert.equal(getEl('wheel-tpms-rr').getAttribute('fill'), '#ef4444');

vm.runInContext("startTpmsDemoScenario('hot');", ctx);
assert.equal(getEl('tpms-badge-fr').innerText, 'PANAS 68°C!');
assert.equal(getEl('wheel-tpms-fr').getAttribute('fill'), '#ef4444');

vm.runInContext("startTpmsDemoScenario('lowbat');", ctx);
assert(getEl('cluster-tpms-alert').classList.contains('hidden'), 'low battery is warning, not red emergency banner');
assert.equal(getEl('tpms-badge-rl').innerText, 'BATERAI LEMAH');
assert.equal(getEl('wheel-tpms-rl').getAttribute('fill'), '#f59e0b');

// 6. Tukar posisi ban (Swap FL <-> RL) + Pairing Sensor memanggil AndroidBridge
vm.runInContext(`
    tpmsState.connected = true;
    startTpmsDemoScenario('normal');
    toggleTpmsSwapMode();
    handleTpmsTireClick('fl');
    handleTpmsTireClick('rl');
    startTpmsSensorPairing('rr');
`, ctx);
assert(bridgeCalls.some(c => c[0] === 'swapTpmsTires' && c[1] === 'fl' && c[2] === 'rl'), 'swapTpmsTires must call native bridge');
assert(bridgeCalls.some(c => c[0] === 'startTpmsPair' && c[1] === 'rr'), 'startTpmsPair must call native bridge');
assert.equal(getEl('tpms-id-fl').innerText, 'ID: C81E', 'FL now holds RL sensor after swap');
assert.equal(getEl('tpms-id-rl').innerText, 'ID: A4F2', 'RL now holds FL sensor after swap');

// 7. Daftar USB device dirender aman sebagai textContent (XSS-safe)
vm.runInContext('refreshUsbTpmsDeviceList();', ctx);
const listBox = getEl('tpms-usb-device-list');
assert.equal(listBox.children.length, 1);
assert.equal(listBox.children[0].children[0].children[0].textContent, '<img src=x onerror=alert(1)> USB TPMS (CH340/CH341)');

// 8. Status jujur saat terputus meski cache masih ada + tombol Segarkan memanggil queryUsbTpms / connectUsbTpms
vm.runInContext(`
    tpmsState.demoActive = false;
    tpmsState.connected = true;
    refreshTpmsNow();
    window.onNativeTpmsStatus('DISCONNECTED', 'USB TPMS diputus.', '');
`, ctx);
assert(bridgeCalls.some(c => c[0] === 'queryUsbTpms'), 'refreshTpmsNow must query active USB TPMS receiver');
assert.equal(getEl('hdr-tpms-text').innerText, 'TPMS \u2022 Terputus', 'cached data while disconnected must NOT fake green 4 Ban OK');
vm.runInContext('refreshTpmsNow();', ctx);
assert(bridgeCalls.some(c => c[0] === 'connectUsbTpms' && c[1] === ''), 'refreshTpmsNow reconnects automatically when disconnected');

// 9. Payload sinkronisasi TPMS ke PangLink (ringkas < 220 byte, memicu auto-sync, blokir data Demo)
const syncSummary = vm.runInContext('buildTpmsSyncSummary()', ctx);
assert(syncSummary && syncSummary.t && syncSummary.t.fl && syncSummary.t.rr, 'real TPMS data must produce compact sync summary');
assert(JSON.stringify(syncSummary).length < 220, 'tpmsHealth payload must stay compact for encrypted ntfy/Ably envelope');
assert(bridgeCalls.some(c => c[0] === 'queueAutoSyncPayload'), 'onNativeTpmsUpdate must queue auto-sync to HP');
const sigBefore = vm.runInContext('tpmsSyncSignature(buildTpmsSyncSummary())', ctx);
vm.runInContext('tpmsState.tires.rr.psi = 35.0;', ctx);
const sigAfter = vm.runInContext('tpmsSyncSignature(buildTpmsSyncSummary())', ctx);
assert.notEqual(sigBefore, sigAfter, 'pressure change must change stateSignature so HP sync fires');
vm.runInContext("startTpmsDemoScenario('flat');", ctx);
assert.equal(vm.runInContext('buildTpmsSyncSummary()', ctx), null, 'demo TPMS data must NEVER be synced to HP');

console.log('USB TPMS OK: auto-hide standby, live 4-tire telemetry, PSI/Bar/kPa conversion, flat/hot/lowbat alerts, swap/pair native bridge, honest disconnected status, compact HP sync, XSS-safe USB list.');
