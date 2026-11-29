const fs = require('fs');
const path = require('path');
const vm = require('vm');
const assert = require('assert');
const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/index.html'), 'utf8');
const source = html.slice(html.indexOf('    function bindAppDrawerGestures('), html.indexOf('    function openApp('));
for (const pointer of [true, false]) {
    const handlers = {}, windowHandlers = {}, timers = new Map(), opened = [], menus = [];
    let timerId = 0;
    const button = { dataset: { appPkg: 'com.example.player', appLabel: 'Player "Test"' } };
    const grid = { dataset: {}, contains: b => b === button, addEventListener: (name, fn) => { handlers[name] = fn; } };
    const context = vm.createContext({
        Date, Math, grid,
        setTimeout: fn => { timers.set(++timerId, fn); return timerId; },
        clearTimeout: id => timers.delete(id),
        window: { PointerEvent: pointer, addEventListener: (name, fn) => { windowHandlers[name] = fn; },
            AndroidBridge: { showAppActions: pkg => menus.push(pkg) } },
        showToast() {}, openApp: (pkg, label) => opened.push([pkg, label])
    });
    vm.runInContext(source + '\nbindAppDrawerGestures(grid);bindAppDrawerGestures(grid);', context);
    const event = extra => ({ target: { closest: () => button }, clientX: 10, clientY: 10, button: 0, preventDefault() {}, ...extra });
    const down = pointer ? 'pointerdown' : 'touchstart';
    const move = pointer ? 'pointermove' : 'touchmove';
    const up = pointer ? 'pointerup' : 'touchend';
    const touch = pointer ? {} : { touches: [{ clientX: 10, clientY: 10 }] };
    handlers[down](event(touch));
    windowHandlers[up]();
    handlers.click(event());
    assert.equal(opened.length, 1, 'tap launches app');
    handlers[down](event(touch));
    const timer = [...timers.values()][0]; timers.clear(); timer();
    handlers.contextmenu(event());
    windowHandlers[up]();
    handlers.click(event());
    assert.equal(menus.length, 1, 'hold plus native contextmenu shows menu once');
    assert.equal(opened.length, 1, 'hold must not launch');
    handlers[down](event(touch));
    handlers[move](event(pointer ? { clientX: 60 } : { touches: [{ clientX: 60, clientY: 10 }] }));
    assert.equal(timers.size, 0, 'scroll gesture cancels hold');
    handlers.click(event());
    assert.equal(opened.length, 1, 'drag must not launch');
    handlers[down](event(touch)); windowHandlers[up](); handlers.click(event());
    assert.equal(opened.length, 2, 'next ordinary tap still works');
    handlers.contextmenu(event());
    assert.equal(menus.length, 2, 'right-click also opens menu');
}
console.log('App long press OK: pointer/touch, tap, hold, contextmenu dedup, drag cancellation, subsequent tap.');
