'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.join(__dirname, '../../main/assets/terminal/terminal.js'), 'utf8');

function page(options = {}) {
  const writes = [], callbacks = [], inputs = [], blockedDrafts = [], sizes = [], events = {}, timers = new Map();
  let failures = 0, resets = 0, term, timerId = 0;
  const bounds = { x:0, y:0, width: options.width ?? 640, height: options.height ?? 480 };
  const screenBounds = { x:0, y:0, width: options.screenWidth ?? 640, height: options.screenHeight ?? 480 };
  const computedStyle = values => ({display:'block', visibility:'visible', opacity:'1', color:'rgb(233, 235, 237)', backgroundColor:'rgb(12, 14, 16)', ...values});
  const screenElement = {getBoundingClientRect:() => screenBounds, computedStyle:computedStyle(options.screenStyle)};
  const xtermElement = {getBoundingClientRect:() => bounds, computedStyle:computedStyle(options.xtermStyle)};
  const spans = options.spans || [{textContent:''}, {textContent:'terminal-secret'}, {textContent:'  '}];
  const terminalElement = {
    getBoundingClientRect:() => bounds,
    querySelector: selector => selector === '.xterm-screen' ? screenElement : selector === '.xterm' ? xtermElement : null,
    querySelectorAll: selector => {
      if (options.throwQuery) throw new Error('query failure');
      return selector === '.xterm-rows' ? [{}] : selector === '.xterm-row' ? [{}, {}] :
        selector === '.xterm-rows > div' ? [{}, {}] : selector === '.xterm-rows span' ? spans : [];
    },
  };
  const proposal = options.proposal || {cols:80, rows:24};
  const frames = new Map();
  let frameId = 0;
  class Terminal {
    constructor(settings) {
      this.options = settings;
      if (options.missingTerminal) throw new Error('init');
      term = this; this.rows = options.rows ?? 24; this.cols = options.cols ?? 80;
    }
    loadAddon() {}
    open() {}
    onData(callback) { this.input = callback; }
    onResize(callback) { this.resize = callback; }
    onRender(callback) { this.render = callback; }
    write(bytes, callback) {
      if (options.rejectWrite) throw new Error('write');
      assert.equal(typeof bytes, 'object');
      writes.push(Buffer.from(bytes).toString());
      callbacks.push(callback);
      if (options.syncWrite) callback();
    }
    reset() { resets++; if (options.rejectReset) throw new Error('reset'); writes.length = 0; }
    focus() {}
  }
  const host = {
    input(id, text) {
      inputs.push([id, text]);
      if (options.inputThrows) throw new Error('host input');
      if (options.syncInputAck) context.ProotDeskTerminal.inputResult(id, 'accepted');
      return !options.rejectInput;
    },
    inputBlocked(text) {
      if (options.rejectBlocked) throw new Error('host draft');
      blockedDrafts.push(text);
    },
    resize: (r, c) => sizes.push([r, c]),
    failed: () => failures++,
  };
  const context = {
    location: { origin: options.origin || 'https://terminal.prootdesk.local', pathname: options.pathname || '/terminal/index.html' },
    document: { getElementById() { return options.missingElement ? null : terminalElement; } },
    getComputedStyle: element => {
      if (options.throwComputedStyle) throw new Error('style failure');
      return element.computedStyle;
    },
    Terminal,
    FitAddon: { FitAddon: class { fit() { if (options.rejectFit) throw new Error('fit'); } proposeDimensions() {
      if (options.noProposeDimensions) return undefined;
      return options.proposeDimensionsThrows ? (() => { throw new Error('metrics'); })() : proposal;
    } } },
    TextEncoder,
    atob: value => {
      if (typeof value !== 'string' || !/^[A-Za-z0-9+/]*={0,2}$/.test(value) || value.length % 4 === 1) throw new Error('base64');
      return Buffer.from(value, 'base64').toString('binary');
    },
    setTimeout: (callback, delay) => { const id = ++timerId; timers.set(id, {callback, delay}); return id; },
    clearTimeout: id => timers.delete(id),
    requestAnimationFrame: callback => { const id = ++frameId; frames.set(id, callback); return id; },
    cancelAnimationFrame: id => frames.delete(id),
    addEventListener: (name, callback) => { events[name] = callback; },
    ProotDeskTerminalBridge: options.noBridge ? undefined : host,
  };
  context.window = context;
  vm.runInNewContext(source, context);
  return { api: context.ProotDeskTerminal, writes, callbacks, inputs, blockedDrafts, sizes, events, term, host, context, bounds, screenBounds, proposal, timers, frames,
    flushFrame() { const current = [...frames.values()]; frames.clear(); current.forEach(callback => callback()); },
    render() { term.render?.(); },
    expire() { const current = [...timers.values()]; timers.clear(); current.forEach(item => item.callback()); },
    failures: () => failures, resets: () => resets };
}
const encode = text => Buffer.from(text).toString('base64');

function interactivePage(options) {
  const p = page(options);
  assert.equal(p.api.beginReplay(), true);
  assert.equal(p.api.endReplay(0), true);
  return p;
}

test('input stays disabled from page creation through the final history acknowledgement', () => {
  const p = page();
  assert.equal(p.term.options.disableStdin, true);
  p.term.input('early');
  assert.equal(p.api.key('x'), false);
  assert.equal(p.api.endReplay(0), false);
  assert.equal(p.api.ready(), true);
  p.term.input('still early');
  assert.equal(p.api.beginReplay(), true);
  assert.equal(p.api.accept(5, encode('hello'), false), true);
  assert.equal(p.api.endReplay(0), false);
  p.term.input('pending');
  assert.deepEqual(p.inputs, []);
  assert.deepEqual(p.blockedDrafts, []);
  p.callbacks[0]();
  assert.equal(p.api.endReplay(5), true);
  assert.equal(p.term.options.disableStdin, false);
  p.term.input('live');
  assert.deepEqual(p.inputs, [[1, 'live']]);
});

test('input queue admission is not actual Engine acknowledgement', () => {
  const p = interactivePage();
  p.term.input('echo 中文\r');
  assert.deepEqual(p.inputs, [[1, 'echo 中文\r']]);
  assert.equal(p.timers.size, 1);
  assert.equal([...p.timers.values()][0].delay, 8000);
  assert.equal(p.api.takeInputDraft(), 'echo 中文\r');
  assert.equal(p.timers.size, 0);
  assert.equal(p.api.takeInputDraft(), '');
});

test('actual accepted acknowledgement clears pending input without returning a draft', () => {
  const p = interactivePage();
  p.term.input('first\r');
  assert.equal(p.api.inputResult(1, 'accepted'), true);
  assert.equal(p.api.inputResult(1, 'accepted'), false);
  assert.equal(p.timers.size, 0);
  p.expire();
  assert.equal(p.api.takeInputDraft(), '');
  assert.deepEqual(p.blockedDrafts, []);
  p.term.input('second\r');
  assert.deepEqual(p.inputs, [[1, 'first\r'], [2, 'second\r']]);
});

for (const outcome of ['failed', 'unknown']) test(`${outcome} acknowledgement transfers draft once and blocks new sends`, () => {
  const p = interactivePage();
  p.term.input('one\r');
  assert.equal(p.api.inputResult(1, outcome), true);
  assert.equal(p.api.inputResult(1, outcome), false);
  p.api.ready(); p.api.ready(); p.expire();
  p.term.input('two\r');
  assert.deepEqual(p.inputs, [[1, 'one\r']]);
  assert.deepEqual(p.blockedDrafts, ['one\r', 'two\r']);
  assert.equal(p.api.takeInputDraft(), '');
  assert.equal(p.failures(), 0);
});

test('expired input ACK is unknown, transfers once, and never replays after reset', () => {
  const p = interactivePage();
  p.term.input('maybe executed\r');
  p.expire(); p.expire();
  assert.deepEqual(p.blockedDrafts, ['maybe executed\r']);
  assert.equal(p.api.inputResult(1, 'accepted'), false);
  assert.equal(p.api.reset(), true);
  p.term.input('new draft\r');
  assert.deepEqual(p.inputs, [[1, 'maybe executed\r']]);
  assert.deepEqual(p.blockedDrafts, ['maybe executed\r', 'new draft\r']);
  assert.equal(p.failures(), 0);
});

test('rejected or throwing input admission keeps a draft and uses no severe-failure callback', () => {
  for (const options of [{rejectInput:true}, {inputThrows:true}]) {
    const p = interactivePage(options);
    p.term.input('first\r'); p.term.input('second\r');
    assert.deepEqual(p.inputs, [[1, 'first\r']]);
    assert.deepEqual(p.blockedDrafts, ['first\r', 'second\r']);
    assert.equal(p.api.takeInputDraft(), '');
    assert.equal(p.timers.size, 0);
    assert.equal(p.failures(), 0);
  }
});

test('input draft callback exception retains local ownership and collects exactly once', () => {
  const p = interactivePage({rejectInput:true, rejectBlocked:true});
  p.term.input('first\r'); p.term.input('second\r');
  assert.equal(p.api.takeInputDraft(), 'first\rsecond\r');
  assert.equal(p.api.takeInputDraft(), '');
  assert.deepEqual(p.blockedDrafts, []);
});

test('missing bridge retains unsent drafts and later bridge recovery never sends them', () => {
  const p = interactivePage({noBridge:true});
  p.term.input('unsent\r');
  p.context.ProotDeskTerminalBridge = p.host;
  p.api.ready(); p.api.ready();
  assert.deepEqual(p.blockedDrafts, ['unsent\r']);
  assert.deepEqual(p.inputs, []);
  assert.equal(p.api.takeInputDraft(), '');
});

test('takeInputDraft aggregates local and pending input in original order', () => {
  const p = interactivePage({rejectBlocked:true});
  p.term.input('first'); p.term.input('second');
  p.api.inputResult(2, 'unknown');
  p.term.input('third');
  assert.equal(p.api.takeInputDraft(), 'firstsecondthird');
  p.expire();
  assert.equal(p.api.takeInputDraft(), '');
});

test('collecting pending drafts cancels timers and late ACKs cannot duplicate ownership', () => {
  const p = interactivePage({rejectBlocked:true});
  p.term.input('one'); p.term.input('two');
  assert.equal(p.api.inputResult(2, 'unknown'), true);
  assert.equal(p.api.takeInputDraft(), 'onetwo');
  assert.equal(p.api.inputResult(1, 'accepted'), false);
  assert.equal(p.api.inputResult(2, 'failed'), false);
  p.expire();
  assert.equal(p.api.takeInputDraft(), '');
  assert.deepEqual(p.blockedDrafts, []);
});

test('ACK request IDs are positive safe integers, monotonic across reset, and never reused', () => {
  const p = interactivePage();
  for (const id of [0, -1, 1.5, '1', NaN, Number.MAX_SAFE_INTEGER + 1]) assert.equal(p.api.inputResult(id, 'accepted'), false);
  p.term.input('one');
  assert.equal(p.api.inputResult(1, 'other'), false);
  assert.equal(p.api.inputResult(1, 'accepted'), true);
  p.api.reset(); p.term.input('two');
  assert.deepEqual(p.inputs.map(item => item[0]), [1, 2]);
  assert.equal(p.api.inputResult(2, 'accepted'), true);
});

test('synchronous test ACK cannot race pending registration', () => {
  const p = interactivePage({syncInputAck:true});
  p.term.input('sync');
  assert.equal(p.timers.size, 0);
  assert.equal(p.api.takeInputDraft(), '');
});

test('pending request count is bounded and overflow is preserved without a send', () => {
  const p = interactivePage();
  for (let i = 0; i < 32; i++) p.term.input(String(i) + ',');
  p.term.input('overflow');
  assert.equal(p.inputs.length, 32);
  assert.equal(p.timers.size, 32);
  assert.deepEqual(p.blockedDrafts, ['overflow']);
  p.inputs.forEach(([id]) => assert.equal(p.api.inputResult(id, 'accepted'), true));
  assert.equal(p.api.takeInputDraft(), '');
});

test('pending input character budget permits the boundary and preserves oversized chunks', () => {
  const p = interactivePage();
  p.term.input('x'.repeat(262144));
  p.term.input('y');
  assert.equal(p.inputs.length, 1);
  assert.deepEqual(p.blockedDrafts, ['y']);
  assert.equal(p.api.inputResult(1, 'accepted'), true);
  const q = interactivePage();
  const huge = 'z'.repeat(262145);
  q.term.input(huge);
  assert.equal(q.inputs.length, 0);
  assert.deepEqual(q.blockedDrafts, [huge]);
});

test('initial ready requires positive fit metrics and visible xterm screen', () => {
  const cases = [
    [{width:0}, p => {p.bounds.width = 640;}],
    [{height:0}, p => {p.bounds.height = 480;}],
    [{screenWidth:0}, p => {p.screenBounds.width = 640;}],
    [{screenHeight:0}, p => {p.screenBounds.height = 480;}],
    [{rows:0}, p => {p.term.rows = 24;}],
    [{cols:0}, p => {p.term.cols = 80;}],
    [{proposal:{cols:0,rows:24}}, p => {p.proposal.cols = 80;}],
    [{proposal:{cols:80,rows:0}}, p => {p.proposal.rows = 24;}],
    [{noProposeDimensions:true}, (p,options) => {options.noProposeDimensions = false;}],
    [{proposeDimensionsThrows:true}, (p,options) => {options.proposeDimensionsThrows = false;}],
  ];
  for (const [options, repair] of cases) {
    const p = page(options);
    assert.equal(p.api.ready(), false);
    assert.equal(p.failures(), 0);
    repair(p, options);
    p.bounds.width = 640; p.bounds.height = 480;
    p.screenBounds.width = 640; p.screenBounds.height = 480;
    p.term.rows = 24; p.term.cols = 80;
    p.api.fit();
    assert.equal(p.api.ready(), true);
    assert.equal(p.failures(), 0);
  }
  const p = page();
  const diagnostic = p.api.diagnostics();
  assert.equal(diagnostic.dimensionsReady, true);
  assert.equal(diagnostic.proposedRows, 24); assert.equal(diagnostic.proposedCols, 80);
  assert.equal(diagnostic.rows, 24); assert.equal(diagnostic.cols, 80);
  assert.equal(diagnostic.containerWidth, 640); assert.equal(diagnostic.containerHeight, 480);
  assert.equal(diagnostic.screenWidth, 640); assert.equal(diagnostic.screenHeight, 480);
  assert.equal(diagnostic.renderObserved, false); assert.equal(diagnostic.frameObserved, false);
  assert.equal(diagnostic.renderedSequence, 0);
  assert.equal(diagnostic.dom.rowsElementCount, 1); assert.equal(diagnostic.dom.rowClassCount, 2);
  assert.equal(diagnostic.dom.rowElementCount, 2); assert.equal(diagnostic.dom.spanCount, 3);
  assert.equal(diagnostic.dom.nonEmptySpanCount, 1);
  assert.equal(diagnostic.dom.xterm.rect.width, 640); assert.equal(diagnostic.dom.xterm.display, 'block');
  assert.equal(diagnostic.dom.screen.visibility, 'visible'); assert.equal(diagnostic.dom.screen.foreground, 'rgb(233, 235, 237)');
  assert.equal(diagnostic.csp.count, 0);
  assert.equal(JSON.stringify(diagnostic).includes('terminal-secret'), false);
});

test('CSP telemetry records only directive categories and never blocked URI', () => {
  const p = page();
  p.events.securitypolicyviolation({effectiveDirective:'script-src-elem', violatedDirective:'script-src', blockedURI:'https://sensitive.example/path'});
  p.events.securitypolicyviolation({effectiveDirective:'style-src-elem', violatedDirective:'style-src', blockedURI:'inline'});
  p.events.securitypolicyviolation({effectiveDirective:'private-policy-https://hidden.example', violatedDirective:'unknown secret-uri', blockedURI:'https://hidden.example/path'});
  const csp = p.api.diagnostics().csp;
  assert.equal(csp.count, 3);
  assert.equal(csp.blockedDirectiveCounts['script-src-elem'], 1);
  assert.equal(csp.blockedDirectiveCounts['style-src-elem'], 1);
  assert.equal(csp.violatedDirectiveCounts['script-src'], 1);
  assert.equal(csp.violatedDirectiveCounts['style-src'], 1);
  assert.equal(csp.blockedDirectiveCounts.other, 1);
  assert.equal(csp.violatedDirectiveCounts.other, 1);
  assert.equal(JSON.stringify(csp).includes('sensitive.example'), false);
  assert.equal(JSON.stringify(csp).includes('hidden.example'), false);
  assert.equal(JSON.stringify(csp).includes('private-policy'), false);
  assert.equal(JSON.stringify(csp).includes('secret-uri'), false);
  assert.equal(JSON.stringify(csp).includes('inline'), false);
});

test('span counting is capped and marks truncated samples', () => {
  const p = page({spans:Array.from({length:4097}, () => ({textContent:'sample-text'}))});
  const dom = p.api.diagnostics().dom;
  assert.equal(dom.spanCount, 4097);
  assert.equal(dom.sampledSpanCount, 4096);
  assert.equal(dom.nonEmptySpanCount, 4096);
  assert.equal(dom.spanScanTruncated, true);
  assert.equal(JSON.stringify(dom).includes('sample-text'), false);
});

test('DOM query, span text, and computed style exceptions return unavailable without throwing', () => {
  const throwingSpan = {};
  Object.defineProperty(throwingSpan, 'textContent', {get() { throw new Error('text failure'); }});
  for (const options of [{throwQuery:true}, {spans:[throwingSpan]}, {throwComputedStyle:true}]) {
    const p = page(options);
    let diagnostic;
    assert.doesNotThrow(() => { diagnostic = p.api.diagnostics(); });
    assert.equal(diagnostic.dom.unavailable, true);
  }
});

test('renderer readiness is distinct from write callback consumption', () => {
  const p = page();
  assert.equal(p.api.rendererReady(), false);
  assert.equal(p.api.accept(1, encode('screen'), false), true);
  p.callbacks[0]();
  assert.equal(p.api.renderedSequence(), 1); // xterm processed the write buffer.
  assert.equal(p.api.rendererReady(), false); // No renderer event/frame observed yet.
  p.render();
  assert.equal(p.api.rendererReady(), false);
  assert.equal(p.api.diagnostics().renderObserved, true);
  p.flushFrame();
  assert.equal(p.api.rendererReady(), true);
  assert.equal(p.api.diagnostics().frameObserved, true);
});

test('initialization and fit failures notify severe failure once', () => {
  for (const options of [{missingTerminal:true}, {missingElement:true}, {rejectFit:true}]) {
    const p = page(options);
    assert.equal(p.failures(), 1);
    assert.equal(p.api?.ready() || false, false);
  }
});

test('page reset does not send input or reset monotonically increasing input IDs', () => {
  const p = interactivePage();
  p.term.input('pending');
  assert.equal(p.api.reset(), true);
  assert.deepEqual(p.inputs, [[1, 'pending']]);
  assert.equal(p.api.takeInputDraft(), 'pending');
  assert.equal(p.resets(), 2);
});

test('write admission is not rendering ACK, and duplicate admission never writes twice', () => {
  const p = page();
  assert.equal(p.api.accept(7, encode('中文x'), false), true);
  assert.equal(p.api.accept(7, encode('中文x'), false), true);
  assert.equal(p.api.renderedSequence(), 0);
  assert.deepEqual(p.writes, ['中文x']);
  p.callbacks[0]();
  assert.equal(p.api.renderedSequence(), 7);
  assert.equal(p.api.accept(7, encode('中文x'), false), true);
  assert.deepEqual(p.writes, ['中文x']);
});

test('rendering acknowledgement advances only past completed earlier writes', () => {
  const p = page();
  p.api.accept(1, encode('a'), false); p.api.accept(2, encode('b'), false);
  p.callbacks[1]();
  assert.equal(p.api.renderedSequence(), 0);
  p.callbacks[0]();
  assert.equal(p.api.renderedSequence(), 2);
  p.callbacks[0]();
  assert.equal(p.api.renderedSequence(), 2);
});

test('reset generation ignores late old callbacks even when sequence is reused', () => {
  const p = page();
  p.api.accept(7, encode('old'), false);
  const old = p.callbacks[0];
  p.api.reset();
  p.api.accept(7, encode('new'), false);
  old();
  assert.equal(p.api.renderedSequence(), 0);
  p.callbacks[1]();
  assert.equal(p.api.renderedSequence(), 7);
  old();
  assert.equal(p.api.renderedSequence(), 7);
  assert.deepEqual(p.writes, ['new']);
});

test('rejected base64 and rejected xterm write do not consume their sequence', () => {
  const options = {rejectWrite:true};
  const p = page(options);
  assert.equal(p.api.accept(3, '!', false), false);
  assert.equal(p.api.accept(3, encode('abc'), false), false);
  options.rejectWrite = false;
  assert.equal(p.api.accept(3, encode('abc'), false), true);
  p.callbacks[0]();
  assert.equal(p.api.renderedSequence(), 3);
  for (const sequence of [-1, 0, 4.5, '4', NaN, Number.MAX_SAFE_INTEGER + 1]) assert.equal(p.api.accept(sequence, encode('x'), false), false);
});

test('trimmed notice and bytes are one binary write, and one ACK', () => {
  const p = page();
  assert.equal(p.api.accept(9, encode('tail'), true), true);
  assert.equal(p.api.accept(9, encode('tail'), true), true);
  assert.deepEqual(p.writes, ['\r\n[较早终端输出已裁剪]\r\ntail']);
  assert.equal(p.api.renderedSequence(), 0);
  p.callbacks[0]();
  assert.equal(p.api.renderedSequence(), 9);
});

test('bounded output admission allows retry once callbacks release capacity', () => {
  const p = page();
  for (let sequence = 1; sequence <= 256; sequence++) assert.equal(p.api.accept(sequence, encode('x'), false), true);
  assert.equal(p.api.accept(257, encode('x'), false), false);
  p.callbacks[0]();
  assert.equal(p.api.accept(257, encode('x'), false), true);
  assert.equal(p.api.accept(128, encode('ignored'), false), true);
});

test('synchronous xterm callbacks complete safely', () => {
  const p = page({syncWrite:true});
  assert.equal(p.api.accept(5, encode('sync'), false), true);
  assert.equal(p.api.renderedSequence(), 5);
});

test('runtime failure preserves pending and subsequent input without calling Engine again', () => {
  const p = interactivePage();
  p.term.input('pending');
  p.events.error(); p.events.unhandledrejection();
  p.term.input('later');
  assert.equal(p.failures(), 1);
  assert.equal(p.api.ready(), false);
  assert.equal(p.api.accept(1, encode('a'), false), false);
  assert.deepEqual(p.inputs, [[1, 'pending']]);
  assert.deepEqual(p.blockedDrafts, ['pending', 'later']);
});

test('reset failure reports severe failure', () => {
  const p = page({rejectReset:true});
  assert.equal(p.api.reset(), false);
  assert.equal(p.api.ready(), false);
  assert.equal(p.failures(), 1);
});

test('foreign origin and route never expose terminal API or attach handlers', () => {
  for (const options of [{origin:'https://evil.invalid'}, {pathname:'/other'}]) {
    const p = page(options);
    assert.equal(p.api, undefined);
    assert.deepEqual(p.events, {});
    assert.equal(p.failures(), 0);
  }
});


test('replayed terminal queries, shortcuts and late callbacks cannot send guest input', () => {
  const p = page();
  assert.equal(p.api.beginReplay(), true);
  assert.equal(p.api.accept(12, encode('history'), false), true);
  p.term.input('\x1b[1;1R');
  assert.equal(p.api.key('x'), false);
  assert.equal(p.api.endReplay(12), false);
  assert.deepEqual(p.inputs, []);
  p.callbacks[0]();
  assert.equal(p.api.endReplay(12), true);
  assert.equal(p.api.key('x'), true);
  p.term.modes = {applicationCursorKeysMode:true};
  assert.equal(p.api.key('\x1b[D'), true);
  assert.deepEqual(p.inputs, [[1, 'x'], [2, '\x1bOD']]);
  assert.equal(p.api.inputResult(2, 'unknown'), true);
  assert.equal(p.api.key('y'), false);
});

test('output gap waits for the previous chunk and clears stale parser state once', () => {
  const p = page();
  assert.equal(p.api.accept(3, encode('old'), false), true);
  assert.equal(p.api.accept(10, encode('new'), true), false);
  p.callbacks[0]();
  assert.equal(p.api.accept(10, encode('new'), true), true);
  assert.equal(p.api.accept(10, encode('new'), true), true);
  assert.equal(p.resets(), 1);
  assert.deepEqual(p.writes, ['\r\n[较早终端输出已裁剪]\r\nnew']);
});
