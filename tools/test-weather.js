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

// 1. Pastikan seluruh elemen cuaca ada & tidak ada lagi 29°C statis di header
const headerMarkup = html.slice(html.indexOf('<header class='), html.indexOf('</header>'));
assert(!headerMarkup.includes('>29°C<'), 'Static 29°C text must be replaced with live #hdr-weather-temp');
[
    'hdr-weather-btn', 'hdr-weather-icon', 'hdr-weather-temp',
    'ev-weather-popover', 'weather-pop-icon', 'weather-pop-temp',
    'weather-pop-feels', 'weather-pop-cond', 'weather-pop-hum',
    'weather-pop-wind', 'weather-pop-rain', 'weather-pop-meta', 'btn-weather-refresh'
].forEach(id => {
    assert(html.includes(`id="${id}"`), `Missing weather element #${id}`);
});

const weatherCode = section('    // 14. MODUL CUACA', '    // Akhir Modul Cuaca');

function makeEl(id = '') {
    const classes = new Set();
    return {
        id,
        style: {},
        innerText: '',
        innerHTML: '',
        title: '',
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

let virtualNow = new Date('2026-12-08T12:15:00Z').getTime();
class TestDate extends Date {
    constructor(...args) { super(...(args.length ? args : [virtualNow])); }
    static now() { return virtualNow; }
}

const storage = new Map();
const elements = new Map();
const getEl = id => {
    if (!elements.has(id)) elements.set(id, makeEl(id));
    return elements.get(id);
};
getEl('ev-weather-popover').classList.add('hidden');

const fetchCalls = [];
let nextFetchResponse = {
    ok: true,
    status: 200,
    json: async () => ({
        current: {
            temperature_2m: 27.4,
            apparent_temperature: 33.6,
            relative_humidity_2m: 91,
            weather_code: 95,
            wind_speed_10m: 14.2,
            is_day: 0
        },
        hourly: {
            precipitation_probability: [85, 60, 40, 20]
        }
    })
};

const ctx = vm.createContext({
    console: { log() {}, warn() {}, error() {} },
    Date: TestDate,
    Math,
    Number,
    JSON,
    encodeURIComponent,
    localStorage: {
        getItem: k => storage.has(k) ? storage.get(k) : null,
        setItem: (k, v) => storage.set(k, String(v))
    },
    document: {
        getElementById: getEl,
        addEventListener() {}
    },
    window: { addEventListener() {} },
    fetch: async (url) => {
        fetchCalls.push(url);
        if (nextFetchResponse instanceof Error) throw nextFetchResponse;
        return nextFetchResponse;
    },
    gpsLatestDisplayFix: { lat: -6.2297, lng: 106.8096 },
    currentLat: -6.2297,
    currentLng: 106.8096,
    hasFirstGpsFix: true,
    setTimeout: () => 1,
    clearTimeout() {},
    setInterval: () => 1
});

vm.runInContext(weatherCode, ctx);

async function runTests() {
    // 2. WMO weather code mapping (siang/malam, hujan, petir, kabut)
    assert.equal(vm.runInContext("describeWmoWeather(0, 1).label", ctx), 'Cerah');
    assert.equal(vm.runInContext("describeWmoWeather(0, 0).label", ctx), 'Cerah Malam');
    assert.equal(vm.runInContext("describeWmoWeather(61, 1).label", ctx), 'Hujan Ringan');
    assert.equal(vm.runInContext("describeWmoWeather(65, 1).label", ctx), 'Hujan Deras');
    assert.equal(vm.runInContext("describeWmoWeather(95, 0).label", ctx), 'Hujan Petir');

    // 3. Fetch live Open-Meteo & render header + popover + simpan cache
    const ok1 = await vm.runInContext('refreshLiveWeather(true)', ctx);
    assert.equal(ok1, true);
    assert.equal(fetchCalls.length, 1);
    assert(fetchCalls[0].startsWith('https://api.open-meteo.com/v1/forecast?'));
    assert.equal(getEl('hdr-weather-temp').innerText, '27°C');
    assert(getEl('hdr-weather-icon').innerHTML.includes('<svg'));
    assert.equal(getEl('weather-pop-cond').innerText, 'Hujan Petir');
    assert.equal(getEl('weather-pop-feels').innerText, 'Terasa 34°C');
    assert.equal(getEl('weather-pop-hum').innerText, '91%');
    assert.equal(getEl('weather-pop-wind').innerText, '14 km/j');
    assert.equal(getEl('weather-pop-rain').innerText, '85%');
    assert(storage.has('gc_weather_cache_v1'), 'Weather cache must be persisted to localStorage');

    // 4. Throttle: lokasi sama & baru 1 menit -> TIDAK fetch ulang
    virtualNow += 60 * 1000;
    const skipped = await vm.runInContext('refreshLiveWeather(false)', ctx);
    assert.equal(skipped, false);
    assert.equal(fetchCalls.length, 1, 'Must throttle repeated weather calls at same GPS location');

    // 5. Pindah > 8 km setelah jeda 4 menit -> fetch ulang otomatis!
    virtualNow += 4 * 60 * 1000;
    nextFetchResponse = {
        ok: true,
        status: 200,
        json: async () => ({
            current: {
                temperature_2m: 23.2,
                apparent_temperature: 24.0,
                relative_humidity_2m: 78,
                weather_code: 1,
                wind_speed_10m: 9.0,
                is_day: 1
            },
            hourly: { precipitation_probability: [15, 10, 5, 5] }
        })
    };
    const movedOk = await vm.runInContext('refreshLiveWeather(false, -6.9175, 107.6191)', ctx);
    assert.equal(movedOk, true);
    assert.equal(fetchCalls.length, 2, 'Moving > 8 km must trigger fresh weather fetch');
    assert.equal(getEl('hdr-weather-temp').innerText, '23°C');
    assert.equal(getEl('weather-pop-cond').innerText, 'Cerah Berawan');

    // 6. Mode offline: tetap pertahankan angka terakhir & tandai Cache Offline
    virtualNow += 25 * 60 * 1000;
    nextFetchResponse = new Error('Network offline');
    const offlineOk = await vm.runInContext('refreshLiveWeather(false)', ctx);
    assert.equal(offlineOk, false);
    assert.equal(getEl('hdr-weather-temp').innerText, '23°C', 'Offline failure must keep cached temperature');
    assert(getEl('weather-pop-cond').innerText.includes('Cache Offline'));

    // 7. Toggle popover detail cuaca
    vm.runInContext('toggleWeatherPopover()', ctx);
    assert(!getEl('ev-weather-popover').classList.contains('hidden'));
    vm.runInContext('closeWeatherPopover()', ctx);
    assert(getEl('ev-weather-popover').classList.contains('hidden'));

    console.log('Weather GPS OK: Open-Meteo live fetch, WMO Indonesian labels, distance/time throttling, offline cache fallback, and detail popover.');
}

runTests().catch(err => {
    console.error(err);
    process.exit(1);
});
