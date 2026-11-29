const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');
const root = path.resolve(__dirname, '../..');
const dash = fs.readFileSync(path.join(root, 'PangDash-Headunit-Launcher-APK-Project-v25/app/src/main/assets/index.html'), 'utf8');
const phone = fs.readFileSync(path.join(root, 'Greycoat-Companion-App-HP-v5/app/src/main/assets/index.html'), 'utf8');
const slice = (s, a, b) => s.slice(s.indexOf(a), s.indexOf(b));
let now = 1000000;
class FakeDate extends Date { static now() { return now; } }
let toPhone = [], toDash = [], failPhoneStorage = false;
const trips = [{ tripId: 'trip-a', route: 'encoded-route-abc' }, { tripId: 'trip-b', route: 'encoded-route-def' }];
const car = { carId: 'car', pairingSecret: 'secret', tripHistory: [{ tripId: 'trip-a' }, { tripId: 'trip-b' }] };
const session = { carId: 'car', stateTopic: 'state', serviceTopic: 'service' };
const shared = { console, Date: FakeDate, Map, Set, JSON, navigator: { onLine: true },
    PDTransport: { ready: () => true, maxPayloadBytes: () => 3800 },
    PDSync: { seal: async (_s, purpose, payload) => JSON.stringify({ purpose, payload }) } };
const dashCtx = vm.createContext({ ...shared, tripHistoryArr: trips, currentSessionId: 'active', syncSession: session,
    syncQuotaBlockedUntil: 0, AUTO_STATE_PUSH_INTERVAL_MS: 300000,
    postSyncMessage: async (_topic, msg) => { toPhone.push(JSON.parse(msg)); }, markSyncQuotaExhausted() {},
    setInterval() {}, window: { addEventListener() {} }, recoverLiveMap() {},
    rememberNonce: () => false, applyServiceSnapshot() {}, serviceChunkState: null });
vm.runInContext(slice(dash, '    const publishedRouteSignatures =', '    function rememberNonce(') +
    slice(dash, '    function handleServiceEnvelope(', '    let servicePullInFlight'), dashCtx);
const phoneCtx = vm.createContext({ ...shared, car, session, vehiclesMap: { car }, activeCarCode: 'car',
    getSessionForCar: async () => session,
    saveVehiclesToStorage: () => { if (failPhoneStorage) throw Error('disk full'); },
    renderActiveVehicleUI() {},
    postSyncMessage: async (_topic, msg) => { toDash.push(JSON.parse(msg)); }, setInterval() {} });
vm.runInContext(slice(phone, '        const routeRequestTimes =', '        function rememberNonce(') +
    slice(phone, '        function applyIncomingRoute(', '        async function handleSecureMessage('), phoneCtx);
const tick = () => new Promise(resolve => setImmediate(resolve));
async function main() {
    await vm.runInContext('flushTripRouteBacklog()', dashCtx);
    assert.equal(toPhone.length, 2, 'routes published');
    toPhone = []; // HP offline: server publish is not an ACK.
    now += 300001;
    await vm.runInContext('flushTripRouteBacklog()', dashCtx);
    assert.equal(toPhone.length, 2, 'unacknowledged routes retry');
    failPhoneStorage = true;
    phoneCtx.payload = toPhone[0].payload;
    assert.throws(() => vm.runInContext('applyIncomingRoute(payload, session)', phoneCtx));
    await tick();
    assert.equal(toDash.length, 0, 'failed persistence must not acknowledge');
    failPhoneStorage = false;
    for (const m of toPhone) { phoneCtx.payload = m.payload; vm.runInContext('applyIncomingRoute(payload, session)', phoneCtx); }
    await tick();
    assert.equal(toDash.length, 2);
    for (const m of toDash) { dashCtx.env = { payload: m.payload, nonce: 'n' }; vm.runInContext('handleServiceEnvelope(env)', dashCtx); }
    toPhone = []; toDash = [];
    now += 300001;
    await vm.runInContext('flushTripRouteBacklog()', dashCtx);
    assert.equal(toPhone.length, 0, 'matching ACK stops retry');
    car.tripHistory[0].route = '';
    await vm.runInContext('requestMissingRoutes(car)', phoneCtx);
    assert.equal(toDash.length, 1, 'missing route requested');
    dashCtx.env = { payload: toDash[0].payload, nonce: 'n2' };
    vm.runInContext('handleServiceEnvelope(env)', dashCtx);
    await tick();
    assert.equal(toPhone.length, 1, 'request forces resend even after ACK');
    phoneCtx.payload = toPhone[0].payload;
    vm.runInContext('applyIncomingRoute(payload, session)', phoneCtx);
    await tick();
    assert.equal(car.tripHistory[0].route, trips[0].route, 'route recovered');
    const staleAck = { kind: 'route_ack', tripId: 'trip-b', signature: JSON.stringify('outdated-route') };
    trips[1].route = 'changed-encoded-route';
    dashCtx.env = { payload: staleAck, nonce: 'n3' };
    vm.runInContext('handleServiceEnvelope(env)', dashCtx);
    toPhone = [];
    await vm.runInContext('flushTripRouteBacklog()', dashCtx);
    assert(toPhone.some(m => m.payload.tripId === 'trip-b'), 'old ACK must not suppress changed route');
    toDash = [];
    phoneCtx.payload = { tripId: 'trip-before-state', route: 'encoded-route-before-state' };
    vm.runInContext('applyIncomingRoute(payload, session)', phoneCtx);
    await tick();
    assert.equal(car.pendingRoutes['trip-before-state'], 'encoded-route-before-state', 'route persists before trip state');
    assert.equal(toDash.length, 1, 'persisted pending route can be acknowledged');
    failPhoneStorage = true;
    toDash = [];
    phoneCtx.payload = { tripId: 'trip-before-state', route: 'encoded-route-before-state' };
    assert.throws(() => vm.runInContext('applyIncomingRoute(payload, session)', phoneCtx));
    await tick();
    assert.equal(toDash.length, 0, 'failed pending-route write never acknowledges');
    failPhoneStorage = false;
    console.log('Route confirmation OK: offline retry, storage failure, ACK, request recovery, stale ACK.');
}
main().catch(error => { console.error(error); process.exitCode = 1; });
