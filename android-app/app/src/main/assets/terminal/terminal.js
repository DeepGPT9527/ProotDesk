'use strict';
(() => {
  if (location.origin !== 'https://terminal.prootdesk.local' || location.pathname !== '/terminal/index.html') return;

  const bridge = () => window.ProotDeskTerminalBridge;
  const MAX_PENDING_INPUTS = 32;
  const MAX_PENDING_INPUT_CHARS = 262144;
  const INPUT_ACK_TIMEOUT_MS = 8000;
  const MAX_PENDING_WRITES = 256;

  let failed = false;
  let initialized = false;
  let inputBlocked = false;
  let nextRequestId = 1;
  let inputOrder = 0;
  let pendingInputChars = 0;
  const pendingInputs = new Map();
  let localDrafts = [];
  const inputTimers = new Map();

  // Ownership transfers only after the one-argument callback returns successfully.
  const reportDraft = item => {
    const host = bridge();
    if (!host || typeof host.inputBlocked !== 'function') return false;
    try { host.inputBlocked(item.text); return true; } catch (_) { return false; }
  };
  const saveInputDraft = item => {
    inputBlocked = true;
    if (!reportDraft(item)) localDrafts.push(item);
  };
  const flushLocalDrafts = () => {
    while (localDrafts.length && reportDraft(localDrafts[0])) localDrafts.shift();
  };
  const clearPendingInput = requestId => {
    const item = pendingInputs.get(requestId);
    if (!item) return null;
    pendingInputs.delete(requestId);
    pendingInputChars -= item.text.length;
    const timer = inputTimers.get(requestId);
    if (timer !== undefined) clearTimeout(timer);
    inputTimers.delete(requestId);
    return item;
  };
  const rejectPendingInput = requestId => {
    const item = clearPendingInput(requestId);
    if (item) saveInputDraft(item);
  };
  const fail = () => {
    if (failed) return;
    failed = true;
    for (const requestId of Array.from(pendingInputs.keys())) rejectPendingInput(requestId);
    flushLocalDrafts();
    const host = bridge();
    try { if (host && typeof host.failed === 'function') host.failed(); } catch (_) { /* host unavailable */ }
  };

  window.addEventListener('error', fail);
  window.addEventListener('unhandledrejection', fail);

  const cspDirectives = new Set(['default-src', 'script-src', 'script-src-elem', 'script-src-attr',
    'style-src', 'style-src-elem', 'style-src-attr', 'font-src', 'img-src', 'connect-src',
    'media-src', 'object-src', 'frame-src', 'child-src', 'worker-src', 'base-uri', 'form-action',
    'frame-ancestors', 'sandbox', 'trusted-types', 'require-trusted-types-for']);
  const directiveCategory = value => {
    const name = typeof value === 'string' ? value.split(/\s/, 1)[0] : '';
    return cspDirectives.has(name) ? name : 'other';
  };
  const directiveCounts = () => ({'default-src':0, 'script-src':0, 'script-src-elem':0, 'script-src-attr':0,
    'style-src':0, 'style-src-elem':0, 'style-src-attr':0, 'font-src':0, 'img-src':0, 'connect-src':0,
    'media-src':0, 'object-src':0, 'frame-src':0, 'child-src':0, 'worker-src':0, 'base-uri':0,
    'form-action':0, 'frame-ancestors':0, 'sandbox':0, 'trusted-types':0,
    'require-trusted-types-for':0, 'other':0});
  const blockedDirectiveCounts = directiveCounts(), violatedDirectiveCounts = directiveCounts();
  let cspCount = 0;
  window.addEventListener('securitypolicyviolation', event => {
    cspCount = Math.min(cspCount + 1, Number.MAX_SAFE_INTEGER);
    const blocked = directiveCategory(event.effectiveDirective || event.blockedDirective);
    const violated = directiveCategory(event.violatedDirective);
    blockedDirectiveCounts[blocked] = Math.min(blockedDirectiveCounts[blocked] + 1, Number.MAX_SAFE_INTEGER);
    violatedDirectiveCounts[violated] = Math.min(violatedDirectiveCounts[violated] + 1, Number.MAX_SAFE_INTEGER);
  });

  try {
    const terminalElement = document.getElementById('terminal');
    if (!terminalElement) throw new Error('terminal element missing');
    const term = new Terminal({disableStdin:true,cursorBlink:true,fontSize:13,scrollback:5000,convertEol:false,
      theme:{background:'#0c0e10',foreground:'#e9ebed',cursor:'#8cb0ff',cursorAccent:'#0c0e10',selectionBackground:'rgba(140,176,255,0.30)'},
      linkHandler:{activate:()=>{},hover:()=>{},leave:()=>{}}});
    const fit = new FitAddon.FitAddon();
    term.loadAddon(fit);
    term.open(terminalElement);

    // The WebView is touchable before Android finishes the page handshake.
    let replaying = true;
    let replayStarted = false;
    let highestAcceptedSequence = 0;
    let completedSequence = 0;
    let generation = 0;
    let acceptedWrites = [];
    let pendingWrites = new Map();
    let renderObserved = false;
    let frameObserved = false;
    let scheduledRenderFrame = null;

    const acknowledgeWrite = (entry, writeGeneration) => {
      if (writeGeneration !== generation || entry.generation !== generation || !pendingWrites.has(entry.sequence)) return;
      entry.completed = true;
      while (acceptedWrites.length && acceptedWrites[0].completed) {
        const completed = acceptedWrites.shift();
        pendingWrites.delete(completed.sequence);
        completedSequence = completed.sequence;
      }
    };

    term.onData(data => {
      if (replaying || typeof data !== 'string' || !data) return;
      const item = {text:data, order:inputOrder++};
      const host = bridge();
      if (failed || inputBlocked || !initialized || !host || typeof host.input !== 'function' ||
          pendingInputs.size >= MAX_PENDING_INPUTS || pendingInputChars + data.length > MAX_PENDING_INPUT_CHARS ||
          nextRequestId > Number.MAX_SAFE_INTEGER) {
        saveInputDraft(item);
        return;
      }
      const requestId = nextRequestId++;
      // Register before invoking the bridge: even a synchronous test ACK cannot race registration.
      pendingInputs.set(requestId, item);
      pendingInputChars += data.length;
      let admitted = false;
      try { admitted = host.input(requestId, data) === true; } catch (_) { admitted = false; }
      if (!admitted) {
        rejectPendingInput(requestId);
        return;
      }
      if (pendingInputs.has(requestId)) inputTimers.set(requestId, setTimeout(() => {
        // An expired ACK is unknown. Preserve it and block new sends, never replay.
        rejectPendingInput(requestId);
      }, INPUT_ACK_TIMEOUT_MS));
    });

    term.onResize(({rows,cols}) => {
      if (failed) return;
      const host = bridge();
      try { if (host && typeof host.resize === 'function') host.resize(rows,cols); } catch (_) { fail(); }
    });

    const screenElement = terminalElement.querySelector ? terminalElement.querySelector('.xterm-screen') : null;
    const rectDimensions = element => {
      if (!element) return null;
      const rect = element.getBoundingClientRect ? element.getBoundingClientRect() : null;
      const width = rect ? rect.width : element.clientWidth;
      const height = rect ? rect.height : element.clientHeight;
      return Number.isFinite(width) && Number.isFinite(height) && width > 0 && height > 0 ? {width,height} : null;
    };
    const proposedDimensions = () => {
      try {
        if (!fit || typeof fit.proposeDimensions !== 'function') return null;
        const proposed = fit.proposeDimensions();
        if (!proposed || !Number.isFinite(proposed.cols) || !Number.isFinite(proposed.rows) || proposed.cols <= 0 || proposed.rows <= 0) return null;
        return {cols:proposed.cols,rows:proposed.rows};
      } catch (_) { return null; }
    };
    const dimensionsReady = () => {
      const container = rectDimensions(terminalElement);
      const screen = rectDimensions(screenElement);
      const proposed = proposedDimensions();
      return !!container && !!screen && !!proposed &&
        Number.isFinite(term.rows) && Number.isFinite(term.cols) && term.rows > 0 && term.cols > 0;
    };
    // Collect counts and rendering metadata only; never return terminal text or HTML.
    const elementSnapshot = element => {
      if (!element) return null;
      try {
        const bounds = element.getBoundingClientRect();
        const finite = value => Number.isFinite(value) ? value : null;
        if (typeof window.getComputedStyle !== 'function') throw new Error('computed style unavailable');
        const style = window.getComputedStyle(element);
        return {
          rect: {x:finite(bounds.x), y:finite(bounds.y), width:finite(bounds.width), height:finite(bounds.height)},
          display: style.display,
          visibility: style.visibility,
          opacity: style.opacity,
          foreground: style.color,
          background: style.backgroundColor,
        };
      } catch (_) { throw new Error('element snapshot unavailable'); }
    };
    const domDiagnostics = () => {
      try {
        const select = selector => terminalElement.querySelectorAll ? terminalElement.querySelectorAll(selector) : [];
        const spans = select('.xterm-rows span');
        const sampled = Math.min(spans.length, 4096);
        let nonEmptySpanCount = 0;
        for (let i = 0; i < sampled; i++) {
          if (typeof spans[i].textContent === 'string' && spans[i].textContent.trim().length > 0) nonEmptySpanCount++;
        }
        return {
          rowsElementCount: select('.xterm-rows').length,
          rowClassCount: select('.xterm-row').length,
          rowElementCount: select('.xterm-rows > div').length,
          spanCount: spans.length,
          sampledSpanCount: sampled,
          spanScanTruncated: spans.length > sampled,
          nonEmptySpanCount,
          xterm: elementSnapshot(terminalElement.querySelector ? terminalElement.querySelector('.xterm') : null),
          screen: elementSnapshot(screenElement),
        };
      } catch (_) { return {unavailable:true}; }
    };
    const renderDiagnostics = () => {
      const container = rectDimensions(terminalElement);
      const screen = rectDimensions(screenElement);
      const proposed = proposedDimensions();
      return {
        dimensionsReady: !!container && !!screen && !!proposed && term.rows > 0 && term.cols > 0,
        proposedRows: proposed ? proposed.rows : 0,
        proposedCols: proposed ? proposed.cols : 0,
        rows: Number.isFinite(term.rows) ? term.rows : 0,
        cols: Number.isFinite(term.cols) ? term.cols : 0,
        containerWidth: container ? container.width : 0,
        containerHeight: container ? container.height : 0,
        screenWidth: screen ? screen.width : 0,
        screenHeight: screen ? screen.height : 0,
        renderObserved,
        frameObserved,
        renderedSequence: completedSequence,
        dom: domDiagnostics(),
        csp: {count:cspCount, blockedDirectiveCounts:{...blockedDirectiveCounts}, violatedDirectiveCounts:{...violatedDirectiveCounts}},
      };
    };
    if (typeof term.onRender === 'function') {
      term.onRender(() => {
        renderObserved = true;
        frameObserved = false;
        if (scheduledRenderFrame !== null && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(scheduledRenderFrame);
        const observedGeneration = generation;
        const frame = () => {
          if (observedGeneration !== generation) return;
          scheduledRenderFrame = null;
          frameObserved = true;
        };
        if (typeof requestAnimationFrame === 'function') scheduledRenderFrame = requestAnimationFrame(frame);
        else frame();
      });
    }

    const resize = () => {
      if (failed) return false;
      try {
        fit.fit();
        if (dimensionsReady()) {
          const host = bridge();
          if (host && typeof host.resize === 'function') host.resize(term.rows,term.cols);
        }
        return dimensionsReady();
      } catch (_) { fail(); return false; }
    };
    window.addEventListener('resize', resize);
    if (window.ResizeObserver) new ResizeObserver(resize).observe(terminalElement);

    window.ProotDeskTerminal = {
      ready() {
        if (!initialized || failed || !dimensionsReady()) return false;
        flushLocalDrafts();
        return true;
      },
      beginReplay() {
        replaying = true;
        term.options.disableStdin = true;
        if (!this.reset()) return false;
        replayStarted = true;
        return true;
      },
      endReplay(sequence) {
        if (!replayStarted || failed || sequence !== highestAcceptedSequence || completedSequence !== sequence) return false;
        replayStarted = false;
        replaying = false;
        term.options.disableStdin = false;
        term.focus();
        return true;
      },
      key(data) {
        if (!initialized || failed || inputBlocked || replaying || typeof data !== 'string' || !data) return false;
        // xterm's native keyboard path uses SS3 for application cursor mode.
        if (term.modes && term.modes.applicationCursorKeysMode && /^\x1b\[[ABCDHF]$/.test(data)) {
          data = '\x1bO' + data[2];
        }
        term.input(data, true);
        return !inputBlocked;
      },
      reset() {
        if (!initialized || failed) return false;
        try {
          generation++;
          highestAcceptedSequence = 0;
          completedSequence = 0;
          acceptedWrites = [];
          pendingWrites = new Map();
          renderObserved = false;
          frameObserved = false;
          if (scheduledRenderFrame !== null && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(scheduledRenderFrame);
          scheduledRenderFrame = null;
          term.reset();
          return resize();
        } catch (_) { fail(); return false; }
      },
      inputResult(requestId, outcome) {
        if (!Number.isSafeInteger(requestId) || requestId <= 0) return false;
        if (outcome === 'accepted') return clearPendingInput(requestId) !== null;
        if (outcome === 'failed' || outcome === 'unknown') {
          if (!pendingInputs.has(requestId)) return false;
          rejectPendingInput(requestId);
          return true;
        }
        return false;
      },
      takeInputDraft() {
        const drafts = localDrafts;
        localDrafts = [];
        if (pendingInputs.size) inputBlocked = true;
        for (const requestId of Array.from(pendingInputs.keys())) {
          const item = clearPendingInput(requestId);
          if (item) drafts.push(item);
        }
        return drafts.sort((a,b) => a.order - b.order).map(item => item.text).join('');
      },
      accept(next,base64,trimmed) {
        if (!initialized || failed || !Number.isSafeInteger(next) || next <= 0 || typeof base64 !== 'string') return false;
        if (next <= completedSequence || pendingWrites.has(next)) return true;
        if (next <= highestAcceptedSequence || pendingWrites.size >= MAX_PENDING_WRITES) return false;
        try {
          const bytes = Uint8Array.from(atob(base64), c => c.charCodeAt(0));
          let output = bytes;
          if (trimmed) {
            if (pendingWrites.size > 0) return false;
            term.reset();
            const notice = new TextEncoder().encode('\r\n[较早终端输出已裁剪]\r\n');
            output = new Uint8Array(notice.length + bytes.length);
            output.set(notice, 0);
            output.set(bytes, notice.length);
          }
          const writeGeneration = generation;
          const entry = {sequence:next, generation:writeGeneration, completed:false};
          acceptedWrites.push(entry);
          pendingWrites.set(next, entry);
          try {
            term.write(output, () => acknowledgeWrite(entry, writeGeneration));
          } catch (_) {
            pendingWrites.delete(next);
            acceptedWrites = acceptedWrites.filter(item => item !== entry);
            return false;
          }
          highestAcceptedSequence = next;
          return true;
        } catch (_) { return false; }
      },
      renderedSequence() { return completedSequence; },
      rendererReady() { return dimensionsReady() && renderObserved && frameObserved; },
      diagnostics() { return renderDiagnostics(); },
      focus() { if (failed || !dimensionsReady()) return false; term.focus(); return true; },
      fit: resize,
    };

    initialized = true;
    resize();
  } catch (_) { fail(); }
})();
