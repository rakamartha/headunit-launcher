'use strict';
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/index.html'), 'utf8');
const slice = (a, b) => html.slice(html.indexOf(a), html.indexOf(b));

const applySection = slice('    function shouldApplyServiceComponent(', '    function handleServiceEnvelope(');
const deductSection = slice('    // Kurangi sisa KM pada seluruh komponen saat mobil berjalan', '    let pendingResetCompId = null;');
const noteSection = slice('    function saveCurrentServiceNote(', '    function markComponentServicedNow(');
const odoApplySection = slice('    // Simpan kalibrasi odometer dari tab servis.', '    function updateVehicleName(');

let checkpointCalls = [];
let throttledCalls = [];
let directSaves = 0;
let publishCalls = 0;
let timers = [];

const context = vm.createContext({
    Date, Math, Number, String, Array, JSON,
    navigator: { onLine: true },
    syncSession: { serviceTopic: 'svc' },
    SYNC_DEVICE_ID: 'hu1',
    SERVICE_AUTO_PUBLISH_MIN_KM: 10,
    SERVICE_AUTO_PUBLISH_MIN_MS: 300000,
    serviceKmSincePublish: 0,
    lastServicePublishAt: Date.now(),
    servicePublishTimer: null,
    gpsJournalDraining: true,
    selectedServiceCompId: 'oli_mesin',
    serviceComponents: [{
        id: 'oli_mesin', name: 'Oli Mesin', iconKey: 'oli_mesin',
        hasKm: true, intervalKm: 10000, remKm: 5000,
        intervalMonths: 6, remDays: 120, lastService: '', lastServiceDateIso: '',
        note: '', history: [], rev: 1, origin: 'hu1', updatedAt: 1000
    }],
    bumpServiceComponent: comp => { comp.rev = (comp.rev || 0) + 1; comp.updatedAt = Date.now(); },
    saveServiceComponentsToStorage: () => { directSaves++; },
    writeStorageThrottled: (k, v, force) => { throttledCalls.push({ k, force }); },
    saveNativeGpsCheckpoint: force => { checkpointCalls.push(!!force); },
    renderServiceDashboard() {},
    refreshServiceDetailUI() {},
    publishServiceSnapshot: () => { publishCalls++; },
    queueAutoSyncPayload() {},
    syncOdometerInput() {},
    updateOdometerSourceLabel() {},
    showToast() {},
    localStorage: { setItem() {} },
    odometerKm: 40000,
    odometerCalibrated: true,
    obdLastEcuOdoKm: null,
    syncQuotaBlockedUntil: 0,
    setTimeout: fn => { timers.push(fn); return timers.length; },
    clearTimeout() {},
    console
});

vm.runInContext(applySection + '\n' + deductSection + '\n' + noteSection + '\n' + odoApplySection, context);

// 1. Remote service snapshot from PangLink must force checkpoint so restart does not roll back
vm.runInContext(`applyServiceSnapshot({ components: [{ id: 'oli_mesin', remKm: 9900, remDays: 180, rev: 2, origin: 'hp1', updatedAt: 2000 }] })`, context);
assert.strictEqual(context.serviceComponents[0].remKm, 9900);
assert.deepStrictEqual(checkpointCalls, [true], 'applyServiceSnapshot must force GPS checkpoint');

// 2. GPS backlog replay deduction must throttle localStorage writes and skip auto-publish
checkpointCalls = [];
vm.runInContext('deductServiceComponentsKm(12, true)', context);
assert.strictEqual(directSaves, 1, 'deductServiceComponentsKm must not do unthrottled sync localStorage write');
assert.strictEqual(throttledCalls.length, 1);
assert.strictEqual(throttledCalls[0].force, false, 'GPS replay deduction must be throttled');
assert.strictEqual(publishCalls, 0, 'GPS replay deduction must not auto-publish mid-replay');

// 3. Manual odometer deduction (gpsJournalDraining=false, skipAutoPublish=true) flushes storage immediately
context.gpsJournalDraining = false;
vm.runInContext('deductServiceComponentsKm(5, true)', context);
assert.strictEqual(throttledCalls[1].force, true, 'Manual deduction should flush storage');

// 4. Editing service note triggers throttled checkpoint immediately and forced checkpoint on publish timer
vm.runInContext(`saveCurrentServiceNote('Ganti di bengkel A')`, context);
assert.deepStrictEqual(checkpointCalls, [false]);
assert.strictEqual(timers.length, 1);
timers[0]();
assert.deepStrictEqual(checkpointCalls, [false, true], 'Queued service publish must force checkpoint');

// 5. Manual odometer calibration must immediately force native SQLite checkpoint so ACC cut cannot revert it
checkpointCalls = [];
vm.runInContext('applyOdometerValue(42500)', context);
assert.strictEqual(context.odometerKm, 42500);
assert.deepStrictEqual(checkpointCalls, [true], 'applyOdometerValue must force GPS checkpoint immediately');

console.log('Service checkpoint & throttle OK: remote sync checkpointed, note checkpointed, manual odometer checkpointed, GPS deduction throttled.');
