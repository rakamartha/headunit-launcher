const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');

const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/index.html'), 'utf8');
const brtSlice = html.slice(html.indexOf('    let isUserDraggingBrightness'), html.indexOf('    let isMuted'));
const autoSlice = html.slice(html.indexOf('    // 9B. KECERAHAN OTOMATIS'), html.indexOf('    // Dipanggil saat pengguna menekan tombol - atau + di layar'));
assert(autoSlice.length > 200, 'Auto brightness section not found');

const storage = new Map();
const elements = new Map();
const writes = [];
const autoWrites = [];
let canWrite = true;
let virtualNow = new Date('2026-12-03T10:15:00').getTime();
class TestDate extends Date {
    constructor(...args) { super(...(args.length ? args : [virtualNow])); }
    static now() { return virtualNow; }
}
const context = vm.createContext({
    Date: TestDate,
    localStorage: {
        getItem: k => storage.has(k) ? storage.get(k) : null,
        setItem: (k, v) => storage.set(k, String(v))
    },
    document: {
        getElementById(id) {
            if (!elements.has(id)) elements.set(id, { value: '90', style: {}, innerText: '' });
            return elements.get(id);
        }
    },
    window: {
        AndroidBridge: {
            canWriteSystemSettings: () => canWrite,
            setSystemBrightness: v => writes.push(v),
            setSystemBrightnessAuto: v => autoWrites.push(v)
        }
    },
    setInterval() { return 1; },
    showToast() {}
});

vm.runInContext(brtSlice + '\n' + autoSlice, context);

// 1. Siang (06:00 - 17:59) -> 100% (uses silent setSystemBrightnessAuto, never triggers prompt!)
context.testDay = new Date('2026-12-03T10:15:00');
assert.equal(vm.runInContext('applyAutoBrightness(true, testDay)', context), true);
assert.equal(autoWrites[autoWrites.length - 1], 100);
assert.equal(writes.length, 0, 'auto brightness must use silent bridge method without WRITE_SETTINGS prompt');
assert.equal(+elements.get('brightness-slider').value, 100);
assert.equal(elements.get('btn-auto-brightness').innerText, 'Siang 100%');

// 2. Malam (18:00 - 05:59) -> 20%
virtualNow = new Date('2026-12-03T20:30:00').getTime();
context.testNight = new Date('2026-12-03T20:30:00');
assert.equal(vm.runInContext('applyAutoBrightness(false, testNight)', context), true);
assert.equal(autoWrites[autoWrites.length - 1], 20);
assert.equal(+elements.get('brightness-slider').value, 20);
assert.equal(elements.get('btn-auto-brightness').innerText, 'Malam 20%');

// 2b. Without WRITE_SETTINGS permission, 3s OS polling must be skipped so brightness does not snap back
canWrite = false;
assert.equal(vm.runInContext('shouldSkipOsBrightnessPolling(testNight)', context), true);
canWrite = true;
assert.equal(vm.runInContext('shouldSkipOsBrightnessPolling(testNight)', context), false);

// 3. Manual slider override pauses auto for current period without fighting user
vm.runInContext('setBrightness(55)', context);
assert.equal(writes[writes.length - 1], 55);
assert.equal(vm.runInContext('applyAutoBrightness(false, testNight)', context), false);
assert.equal(elements.get('btn-auto-brightness').innerText, 'Jeda');

// 4. Next daytime transition (06:00+) automatically resumes 100%
context.nextMorning = new Date('2026-12-04T06:05:00');
assert.equal(vm.runInContext('applyAutoBrightness(false, nextMorning)', context), true);
assert.equal(autoWrites[autoWrites.length - 1], 100);
assert.equal(elements.get('btn-auto-brightness').innerText, 'Siang 100%');

// 5. Early morning (04:30) counts as night -> 20%
context.earlyMorning = new Date('2026-12-04T04:30:00');
assert.equal(vm.runInContext('applyAutoBrightness(false, earlyMorning)', context), true);
assert.equal(autoWrites[autoWrites.length - 1], 20);

console.log('Auto-brightness OK: night (18:00-05:59) 20%, day (06:00-17:59) 100%, silent native call, polling guard, manual override & resume.');
