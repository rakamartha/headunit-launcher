const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');

const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/index.html'), 'utf8');
const section = (start, end) => {
    const s = html.indexOf(start);
    const e = html.indexOf(end);
    assert(s >= 0 && e > s, `Anchor not found: ${start} -> ${end}`);
    return html.slice(s, e);
};

const prelude = section('    // Checkpoint dan ACK GPS', '    // Escape semua data');
const sessions = section('    // 4. GPS REAL-TIME', '    // =========================================================================\n    // PAIRING AMAN');
const gps = section('    function resetTripDistance(', '    function currentMonthKey(');
const payloadSec = section('    function buildStatePayload(', '    function stateSignature(');
const obd = section('    // 10. MODUL OBD-II ELM327', '    // Akhir Modul OBD-II');

let virtualNow = new Date('2026-12-02T10:00:00Z').getTime();

function makeMockElement(tagName = 'div') {
    const classes = new Set();
    const attrs = new Map();
    const children = [];
    const el = {
        tagName: tagName.toUpperCase(),
        style: {},
        innerText: '',
        textContent: '',
        value: '',
        checked: false,
        clientWidth: 520,
        children,
        get firstChild() { return children[0] || null; },
        appendChild(child) { children.push(child); return child; },
        removeChild(child) {
            const idx = children.indexOf(child);
            if (idx >= 0) children.splice(idx, 1);
            return child;
        },
        setAttribute(k, v) { attrs.set(k, String(v)); },
        getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
        addEventListener() {},
        classList: {
            add: c => classes.add(c),
            remove: c => classes.delete(c),
            toggle: (c, force) => {
                if (force === undefined) {
                    if (classes.has(c)) classes.delete(c); else classes.add(c);
                } else if (force) classes.add(c);
                else classes.delete(c);
            },
            contains: c => classes.has(c)
        }
    };
    return el;
}

function createHarness() {
    const storage = new Map([['gc_gps_offset_v13', '5']]);
    const elements = new Map();
    const fuelChips = [10000, 12400, 13500, 13800].map(p => {
        const el = makeMockElement('button');
        el.setAttribute('data-fuel-price', String(p));
        return el;
    });
    let invalidateCount = 0;
    const timeouts = [];
    const bridgeCalls = [];

    class TestDate extends Date {
        constructor(...args) { super(...(args.length ? args : [virtualNow])); }
        static now() { return virtualNow; }
    }

    const getEl = id => {
        if (!elements.has(id)) elements.set(id, makeMockElement('div'));
        return elements.get(id);
    };

    const bridge = {
        configureObdFuel: (diesel, cc) => bridgeCalls.push(['configureObdFuel', diesel, cc]),
        connectObdBluetooth: addr => bridgeCalls.push(['connectObdBluetooth', addr]),
        connectObdWifi: (h, p) => bridgeCalls.push(['connectObdWifi', h, p]),
        disconnectObd: () => bridgeCalls.push(['disconnectObd']),
        scanObdDtc: () => bridgeCalls.push(['scanObdDtc']),
        hasBluetoothPermission: () => true
    };

    const context = vm.createContext({
        console: { log() {}, warn() {}, error() {} },
        Date: TestDate,
        window: { AndroidBridge: bridge, addEventListener() {} },
        localStorage: {
            getItem: k => storage.has(k) ? storage.get(k) : null,
            setItem: (k, v) => storage.set(k, String(v))
        },
        document: {
            getElementById: getEl,
            createElement: tag => makeMockElement(tag),
            createTextNode: txt => ({ nodeType: 3, textContent: String(txt) }),
            querySelectorAll: sel => sel === '.fuel-chip' ? fuelChips : []
        },
        localDateIso: () => '2026-12-02',
        currentMonthKey: () => '2026-12',
        mapInstance: { invalidateSize: () => { invalidateCount++; }, panTo() {} },
        carMarker: null,
        routePolyline: null,
        routeSegments: [],
        currentLat: -6.2,
        currentLng: 106.8,
        hasFirstGpsFix: false,
        gpsOffset: 5,
        setInterval() { return 1; },
        clearInterval() {},
        setTimeout(fn) { timeouts.push(fn); return timeouts.length; },
        renderTotalKm() {},
        syncOdometerInput() {},
        showToast() {},
        switchTab() {},
        flushTripRouteBacklog() {},
        publishServiceSnapshot() {},
        startupServiceAlertDismissedInSession: false,
        queueAutoSyncPayload() {}
    });

    vm.runInContext(prelude + sessions + gps + payloadSec + obd + '\ninitObdModule();', context);
    return {
        run: code => vm.runInContext(code, context),
        el: getEl,
        fuelChips,
        bridgeCalls,
        getInvalidateCount: () => invalidateCount,
        flushTimeouts: () => { while (timeouts.length) timeouts.shift()(); }
    };
}

// 1. Speedometer via OBD-II (exact ECU speed, NO +gpsOffset) + Tunnel immunity
const h = createHarness();
h.run(`
    gpsOffset = 5;
    gpsLatestDisplayFix = { lat: -6.2, lng: 106.8, speed: 52, hasSpeed: true, accuracy: 8, wall: Date.now(), elapsed: 1000, boot: 1 };
    refreshLatestGpsDisplay();
`);
assert.equal(+h.el('speed-value').innerText, 57, 'GPS fallback uses +gpsOffset (52 + 5)');
assert.equal(h.el('gps-badge').innerText, 'GPS REAL-TIME');

h.run(`
    window.onNativeObdUpdate(JSON.stringify({
        speedKmh: 60, rpm: 2050, throttlePct: 18, loadPct: 36,
        coolantC: 88, voltage: 14.1, intakeC: 35, stftPct: 1.2,
        maf: 10.0, fuelLph: 3.3, fuelKmL: 18.2, latencyMs: 42
    }));
`);
assert.equal(+h.el('speed-value').innerText, 60, 'OBD-II drives speedometer directly without +gpsOffset');
assert.equal(h.el('gps-badge').innerText, 'OBD + GPS', 'shows OBD + GPS badge when both are fresh');
assert.equal(h.el('speed-eco-badge').style.color, '#4ade80', 'ECO badge glows green during efficient driving');
assert.equal(h.el('fuel-inst-val').innerText, '18.2', 'instant km/L updated');
assert.equal(h.el('hdr-obd-text').innerText, 'OBD \u2022 88\u00B0C \u2022 14.1V');

// Enter tunnel -> GPS goes stale, OBD speedometer MUST stay at 60 km/h!
h.run('window.onNativeGpsStale();');
assert.equal(+h.el('speed-value').innerText, 60, 'tunnel GPS stale must NOT zero out active OBD-II speedometer');
assert.equal(h.el('gps-badge').innerText, 'OBD REAL-TIME', 'switches badge to OBD REAL-TIME when GPS drops');

// 2. Dynamic ECO colors: Sport (orange) & Idle (gray) + Fuel trip accumulation & Rupiah cost
virtualNow += 2000; // 2s elapsed
h.run(`
    window.onNativeObdUpdate({
        speedKmh: 90, rpm: 4100, throttlePct: 62, loadPct: 84,
        coolantC: 91, voltage: 14.2, maf: 28.0, fuelLph: 9.0, fuelKmL: 10.0
    });
`);
assert.equal(+h.el('speed-value').innerText, 90, 'OBD updates speed to 90');
assert.equal(h.el('session-max').innerText, '90 km/j', 'OBD speed updates session max speed');
assert.equal(h.el('speed-eco-badge').style.color, '#fb923c', 'ECO badge turns orange on aggressive throttle/high RPM');

// Accumulate 200s of steady driving to verify Rata-rata Trip & Est. Biaya Trip
for (let i = 0; i < 100; i++) {
    virtualNow += 2000;
    h.run(`
        window.onNativeObdUpdate({
            speedKmh: 72, rpm: 2100, throttlePct: 19, loadPct: 38,
            coolantC: 89, voltage: 14.1, maf: 11.0, fuelLph: 3.6, fuelKmL: 20.0
        });
    `);
}
const avgTrip = parseFloat(h.el('fuel-avg-val').innerText);
assert(avgTrip > 18.5 && avgTrip < 20.5, `expected ~19.8 km/L average, got ${avgTrip}`);
assert(h.el('fuel-cost-val').innerText.startsWith('Rp '), 'trip cost formatted in Rupiah');
assert(h.el('fuel-rpkm-val').innerText.includes('/ km'), 'Rp/km sublabel rendered');

// Switching fuel price to Pertalite (10.000) immediately lowers trip cost
const pertamaxCost = parseInt(h.el('fuel-cost-val').innerText.replace(/[^\d]/g, ''), 10);
h.run('selectObdFuelPrice(10000);');
const pertaliteCost = parseInt(h.el('fuel-cost-val').innerText.replace(/[^\d]/g, ''), 10);
assert(pertaliteCost < pertamaxCost && pertaliteCost > 0, 'fuel price change recalculates trip cost');

// Idle switches KM/L card to L/jam (idle) and ECO badge to gray standby
virtualNow += 1000;
h.run(`
    window.onNativeObdUpdate({
        speedKmh: 0, rpm: 780, throttlePct: 4, loadPct: 18,
        coolantC: 89, voltage: 14.0, maf: 2.5, fuelLph: 0.85, fuelKmL: 0
    });
`);
assert.equal(h.el('fuel-inst-unit').innerText, 'L/jam (idle)');
assert.equal(h.el('speed-eco-badge').style.color, '#94a3b8', 'ECO badge dims to gray at idle');

// 3. Overheat alert + XSS-safe DTC modal rendering
virtualNow += 1000;
h.run(`
    window.onNativeObdUpdate({
        speedKmh: 40, rpm: 2200, throttlePct: 22, loadPct: 42,
        coolantC: 106, voltage: 14.0, maf: 9.0, fuelLph: 3.0, fuelKmL: 13.3
    });
`);
assert(h.el('hdr-obd-pill').classList.contains('warn-pulse'), 'header pill pulses red on overheat');
assert(h.el('hdr-obd-text').innerText.includes('106'), 'header pill shows overheat temperature');

h.run(`
    window.onNativeObdDtc(JSON.stringify({
        count: 1,
        codes: [{ code: 'P0171', title: '<img src=x onerror=alert(1)>', desc: '<b>Test</b>' }]
    }));
`);
assert.equal(h.el('obd-dtc-title').innerText, 'Check Engine: 1 Kode Error (DTC)');
const dtcBody = h.el('obd-dtc-modal-body');
assert.equal(dtcBody.children.length, 1);
assert.equal(dtcBody.children[0].children[0].textContent, 'P0171 \u2014 <img src=x onerror=alert(1)>', 'DTC rendered strictly as textContent (XSS-safe)');

// 4. Stale OBD watchdog -> automatic fallback to GPS speed
virtualNow += 5000; // > 4000 ms OBD_STALE_MS
h.run(`
    gpsLatestDisplayFix = { lat: -6.2, lng: 106.8, speed: 30, hasSpeed: true, accuracy: 8, wall: Date.now(), elapsed: 999999, boot: 1 };
    obdWatchdogTick();
`);
assert.equal(+h.el('speed-value').innerText, 35, 'OBD timeout seamlessly falls back to GPS speed (30 + 5 offset)');
assert.equal(h.el('gps-badge').innerText, 'GPS REAL-TIME');
assert.equal(h.el('speed-eco-badge').style.color, '#94a3b8', 'ECO resets to standby on OBD timeout');

// 5. 3-slide switcher (Peta GPS <-> OBD-II <-> Ban/TPMS) & Leaflet invalidateSize on return to slide 0
h.run('goToCenterSlide(1);');
assert.equal(h.el('center-track').style.transform, 'translateX(-33.3333%)');
assert(h.el('center-pill-1').classList.contains('active'));
h.run('stepCenterSlide(1);');
assert.equal(h.el('center-track').style.transform, 'translateX(-66.6667%)');
assert(h.el('center-pill-2').classList.contains('active'));
h.run('goToCenterSlide(0);');
h.flushTimeouts();
assert.equal(h.el('center-track').style.transform, 'translateX(0%)');
assert(h.el('center-pill-0').classList.contains('active'));
assert(h.getInvalidateCount() >= 1, 'returning to Slide 0 invalidates Leaflet map size');

// 6. Monthly fuel summary & buildStatePayload sync
const monthlyTxt = h.el('fuel-monthly-summary').innerText;
assert(monthlyTxt.includes('Bln:') && monthlyTxt.includes('Rp '), 'monthly fuel summary rendered');
h.run(`
    sessionDistKm = 4.2;
    sessionSeconds = 240;
    upsertCurrentSessionToHistory(true);
`);
const syncedPayload = h.run('buildStatePayload()');
assert(syncedPayload.totalMonthlyFuelLiters > 0, 'monthly fuel liters included in HP sync payload');
assert(syncedPayload.totalMonthlyFuelCostRp > 0, 'monthly fuel cost included in HP sync payload');
assert(syncedPayload.tripHistory[0].fuelUsedL > 0, 'trip fuelUsedL recorded in tripHistory');
assert(syncedPayload.tripHistory[0].avgKmL > 0, 'trip avgKmL recorded in tripHistory');

// 7. Reset trip distance also resets trip & monthly fuel
h.run('resetTripDistance();');
assert.equal(h.el('fuel-used-val').innerText, '0,00 L terpakai');
assert.equal(h.el('fuel-cost-val').innerText, 'Rp 0');
assert.equal(h.run('totalMonthlyFuelLiters'), 0);

// 8. Hybrid OBD-II Odometer: native session dist catch-up, zero GPS double-count, PID 01A6, scale %, Demo guard
const h2 = createHarness();
h2.run(`
    odometerKm = 50000;
    odometerCalibrated = true;
    odoScalePct = 0;
    let deductedKm = 0;
    deductServiceComponentsKm = km => { deductedKm += km; };
    window._getDeducted = () => deductedKm;
`);
const tWinStart = virtualNow;
virtualNow += 180000; // 3 minutes elapsed (e.g. while user was in Camera/Maps)
const tWinEnd = virtualNow;
h2.run(`
    window.onNativeObdUpdate({
        speedKmh: 50, rpm: 1900, throttlePct: 18, loadPct: 35,
        fuelLph: 3.0, fuelKmL: 16.7,
        obdSessionId: 7, obdSessionDistKm: 2.50, obdSessionDrivingSec: 180,
        obdWindowStartWall: ${tWinStart}, obdWindowEndWall: ${tWinEnd}
    });
`);
assert(Math.abs(h2.run('odometerKm') - 50002.5) < 0.001, 'native OBD session dist advances odometer accurately');
assert(Math.abs(h2.run('sessionDistKm') - 2.5) < 0.001, 'native OBD session dist advances trip dist');
assert.equal(h2.run('sessionSeconds'), 180, 'native OBD driving seconds counted');
assert(Math.abs(h2.run('window._getDeducted()') - 2.5) < 0.001, 'service components deducted by OBD km');
assert(h2.el('odo-source-label').innerText.includes('OBD-II (ECU)'), 'shows OBD-II ECU odometer source');

// Replaying GPS fixes inside the SAME OBD-covered window must NOT double-count odometer, while still recording route
for (let i = 0; i < 10; i++) {
    const fixWall = tWinStart + i * 2000;
    const fixElap = 500000 + i * 2000;
    const lat = -6.2 + i * 0.0002;
    h2.run(`window.onNativeGpsUpdate(36, ${lat}, 106.8, 0, 5, true, ${fixElap}, 0, true, ${fixWall});`);
}
assert(Math.abs(h2.run('odometerKm') - 50002.5) < 0.001, 'GPS inside OBD window must NOT double-count odometer');
assert(h2.run('sessionRouteSegments.length > 0 && sessionRouteSegments[0].length >= 2'), 'GPS route polyline still recorded while OBD owns distance');

// Disconnect OBD -> GPS seamlessly resumes distance accounting after window
virtualNow += 10000; // > OBD_STALE_MS + margin
h2.run('obdWatchdogTick();');
const afterObdWall = virtualNow;
for (let i = 0; i < 5; i++) {
    const fixWall = afterObdWall + i * 2000;
    const fixElap = 700000 + i * 2000;
    const lat = -6.19 + i * 0.0002;
    h2.run(`window.onNativeGpsUpdate(36, ${lat}, 106.8, 0, 5, true, ${fixElap}, 0, true, ${fixWall});`);
}
assert(h2.run('odometerKm') > 50002.55, 'GPS seamlessly resumes odometer after OBD disconnects');

// Direct ECU Odometer PID 01A6 syncs odometer cleanly & avoids double-adding 010D delta
const beforeA6Odo = h2.run('odometerKm');
virtualNow += 2000;
h2.run(`
    window.onNativeObdUpdate({
        speedKmh: 60, rpm: 2000, throttlePct: 20, loadPct: 35,
        fuelLph: 3.2, fuelKmL: 18.8,
        obdSessionId: 8, obdSessionDistKm: 0.4, obdSessionDrivingSec: 24,
        obdWindowStartWall: ${virtualNow - 24000}, obdWindowEndWall: ${virtualNow},
        ecuOdoKm: 50010.4
    });
`);
assert(Math.abs(h2.run('odometerKm') - 50010.4) < 0.01, 'PID 01A6 locks odometer directly to ECU value without double-adding 010D');
assert(h2.el('odo-source-label').innerText.includes('01A6'), 'shows ECU 01A6 source label');

// Calibration factor (+5%) applies cleanly to 010D distance
h2.run(`
    obdEcuOdoActive = false;
    odoScalePct = 5;
    odometerKm = 60000;
`);
virtualNow += 2000;
h2.run(`
    window.onNativeObdUpdate({
        speedKmh: 60, rpm: 2000, throttlePct: 20, loadPct: 35,
        fuelLph: 3.2, fuelKmL: 18.8,
        obdSessionId: 9, obdSessionDistKm: 1.0, obdSessionDrivingSec: 60,
        obdWindowStartWall: ${virtualNow - 60000}, obdWindowEndWall: ${virtualNow}
    });
`);
assert(Math.abs(h2.run('odometerKm') - 60001.05) < 0.001, '+5% odometer scale factor scales 1.00 km to 1.05 km');

// OBD Demo mode MUST NEVER pollute real odometer or session distance
const odoBeforeDemo = h2.run('odometerKm');
const distBeforeDemo = h2.run('sessionDistKm');
h2.run('toggleObdDemoMode();');
virtualNow += 2000;
h2.run(`
    window.onNativeObdUpdate({
        speedKmh: 95, rpm: 3200, throttlePct: 45, loadPct: 65,
        fuelLph: 8.0, fuelKmL: 11.9,
        obdSessionId: 99, obdSessionDistKm: 5.0, obdSessionDrivingSec: 180,
        ecuOdoKm: 99999.9
    });
`);
assert.equal(h2.run('odometerKm'), odoBeforeDemo, 'OBD Demo mode must never modify real odometer');
assert.equal(h2.run('sessionDistKm'), distBeforeDemo, 'OBD Demo mode must never modify real trip distance');
h2.run('stopObdDemoMode(true);');

console.log('OBD-II OK: ECU speedometer priority, tunnel immunity, GPS fallback, ECO colors, fuel & Rp math, overheat/XSS-safe DTC, hybrid OBD+GPS odometer, PID 01A6, zero double-count, Demo guard.');
