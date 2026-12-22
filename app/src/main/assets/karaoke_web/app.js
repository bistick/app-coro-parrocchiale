(() => {
  'use strict';

  const STORAGE_KEYS = {
    clientId: 'coro_karaoke_client_id',
    displayName: 'coro_karaoke_display_name',
    section: 'coro_karaoke_section',
    token: 'coro_karaoke_session_token',
    fontScale: 'coro_karaoke_font_scale',
    theme: 'coro_karaoke_theme'
  };

  const els = {
    joinScreen: document.getElementById('join-screen'),
    joinForm: document.getElementById('join-form'),
    displayNameInput: document.getElementById('display-name-input'),
    sectionInput: document.getElementById('section-input'),
    tokenInput: document.getElementById('token-input'),
    joinError: document.getElementById('join-error'),
    appShell: document.getElementById('app-shell'),
    connDot: document.getElementById('conn-dot'),
    phaseLabel: document.getElementById('phase-label'),
    songTitle: document.getElementById('song-title'),
    modeBadge: document.getElementById('mode-badge'),
    fontDecBtn: document.getElementById('font-dec-btn'),
    fontIncBtn: document.getElementById('font-inc-btn'),
    themeToggleBtn: document.getElementById('theme-toggle-btn'),
    profileBtn: document.getElementById('profile-btn'),
    progressFill: document.getElementById('progress-fill'),
    lyricsViewport: document.getElementById('lyrics-viewport'),
    lyricsContainer: document.getElementById('lyrics-container'),
    nextBar: document.getElementById('next-bar'),
    nextText: document.getElementById('next-text'),
    overlayScreen: document.getElementById('overlay-screen'),
    overlayPhase: document.getElementById('overlay-phase'),
    overlayTitle: document.getElementById('overlay-title'),
    overlayNext: document.getElementById('overlay-next'),
    overlayHint: document.getElementById('overlay-hint'),
    connBanner: document.getElementById('conn-banner')
  };

  const state = {
    clientId: getOrCreateClientId(),
    displayName: localStorage.getItem(STORAGE_KEYS.displayName) || '',
    section: localStorage.getItem(STORAGE_KEYS.section) || '',
    token: readInitialToken(),
    fontScale: clamp(parseFloat(localStorage.getItem(STORAGE_KEYS.fontScale) || '1') || 1, 0.7, 2.0),
    theme: localStorage.getItem(STORAGE_KEYS.theme) || 'dark',
    ws: null,
    reconnectAttempt: 0,
    reconnectTimer: null,
    pingTimer: null,
    manualProfileOpen: false,
    authRejected: false,
    rttMs: 0,
    wakeLock: null,

    // Session & track state from server
    sessionMode: 'ACTIVE', // ACTIVE | BLACKOUT
    sessionPhase: '',
    nextTrackTitle: '',
    nextPhaseLabel: '',
    track: null, // TrackDataMessage
    lineElements: [],
    spanElements: [],
    lastActiveLineIdx: -1,

    // Playback clock interpolation
    playbackStatus: 'IDLE', // IDLE | LOADING | PLAYING | FADING_OUT
    anchorPositionMs: 0,
    anchorPerfMs: 0,
    playbackRate: 1.0,
    durationMs: 0,
    rafId: null
  };

  function getOrCreateClientId() {
    let id = localStorage.getItem(STORAGE_KEYS.clientId);
    if (!id) {
      if (window.crypto && crypto.randomUUID) {
        id = crypto.randomUUID();
      } else {
        id = 'c-' + Date.now() + '-' + Math.random().toString(16).slice(2, 10);
      }
      localStorage.setItem(STORAGE_KEYS.clientId, id);
    }
    return id;
  }

  function readInitialToken() {
    const params = new URLSearchParams(window.location.search);
    const fromUrl = (params.get('join') || '').trim().toUpperCase();
    if (fromUrl) {
      localStorage.setItem(STORAGE_KEYS.token, fromUrl);
      try {
        window.history.replaceState({}, document.title, window.location.pathname);
      } catch (_) {}
      return fromUrl;
    }
    return (localStorage.getItem(STORAGE_KEYS.token) || '').trim().toUpperCase();
  }

  function clamp(v, min, max) {
    return Math.min(max, Math.max(min, v));
  }

  function applyTheme() {
    const isLight = state.theme === 'light';
    document.body.classList.toggle('theme-light', isLight);
    document.body.classList.toggle('theme-dark', !isLight);
    els.themeToggleBtn.textContent = isLight ? '☀' : '☾';
    const metaTheme = document.querySelector('meta[name="theme-color"]');
    if (metaTheme) metaTheme.setAttribute('content', isLight ? '#fafbfd' : '#090b10');
  }

  function applyFontScale() {
    document.documentElement.style.setProperty('--font-scale', state.fontScale.toFixed(2));
    localStorage.setItem(STORAGE_KEYS.fontScale, state.fontScale.toFixed(2));
  }

  function setConnStatus(mode) {
    els.connDot.classList.remove('online', 'connecting', 'offline');
    els.connDot.classList.add(mode);
    els.connBanner.classList.toggle('hidden', mode === 'online' || state.manualProfileOpen || !els.joinScreen.classList.contains('hidden'));
  }

  function showJoinScreen(errorText) {
    state.manualProfileOpen = true;
    els.appShell.classList.add('hidden');
    els.overlayScreen.classList.add('hidden');
    els.connBanner.classList.add('hidden');
    els.joinScreen.classList.remove('hidden');
    els.displayNameInput.value = state.displayName;
    els.sectionInput.value = state.section;
    els.tokenInput.value = state.token;
    if (errorText) {
      els.joinError.textContent = errorText;
      els.joinError.classList.remove('hidden');
    } else {
      els.joinError.classList.add('hidden');
    }
    releaseWakeLock();
  }

  function showAppShell() {
    state.manualProfileOpen = false;
    els.joinScreen.classList.add('hidden');
    els.appShell.classList.remove('hidden');
    updateOverlayAndFooter();
    requestWakeLock();
  }

  async function requestWakeLock() {
    try {
      if ('wakeLock' in navigator && document.visibilityState === 'visible') {
        if (state.wakeLock) return;
        state.wakeLock = await navigator.wakeLock.request('screen');
        state.wakeLock.addEventListener('release', () => {
          state.wakeLock = null;
        });
      }
    } catch (_) {
      // Safari / risparmio batteria: fallback silenzioso
    }
  }

  function releaseWakeLock() {
    try {
      if (state.wakeLock) {
        state.wakeLock.release();
        state.wakeLock = null;
      }
    } catch (_) {}
  }

  function connectWebSocket() {
    clearTimeout(state.reconnectTimer);
    if (!state.displayName || !state.token) {
      showJoinScreen('');
      return;
    }

    if (state.ws) {
      try { state.ws.close(); } catch (_) {}
      state.ws = null;
    }

    state.authRejected = false;
    setConnStatus('connecting');

    const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const url = `${proto}//${window.location.host}/ws`;
    let ws;
    try {
      ws = new WebSocket(url);
    } catch (_) {
      scheduleReconnect();
      return;
    }
    state.ws = ws;

    ws.addEventListener('open', () => {
      state.reconnectAttempt = 0;
      const hello = {
        type: 'HELLO',
        v: 1,
        clientId: state.clientId,
        token: state.token,
        displayName: state.displayName,
        section: state.section || null,
        role: 'CHOIR'
      };
      ws.send(JSON.stringify(hello));
      startPingLoop();
    });

    ws.addEventListener('message', (event) => {
      try {
        const msg = JSON.parse(event.data);
        handleServerMessage(msg);
      } catch (_) {}
    });

    ws.addEventListener('close', () => {
      stopPingLoop();
      state.ws = null;
      if (!state.authRejected && !state.manualProfileOpen) {
        setConnStatus('offline');
        scheduleReconnect();
      }
    });

    ws.addEventListener('error', () => {
      // close event handles reconnect
    });
  }

  function scheduleReconnect() {
    clearTimeout(state.reconnectTimer);
    const delayMs = Math.min(10000, 600 * Math.pow(1.6, state.reconnectAttempt));
    state.reconnectAttempt++;
    state.reconnectTimer = setTimeout(connectWebSocket, delayMs);
  }

  function startPingLoop() {
    stopPingLoop();
    state.pingTimer = setInterval(() => {
      if (state.ws && state.ws.readyState === WebSocket.OPEN) {
        state.ws.send(JSON.stringify({
          type: 'PING',
          v: 1,
          clientEpochMs: Date.now()
        }));
      }
    }, 5000);
  }

  function stopPingLoop() {
    clearInterval(state.pingTimer);
    state.pingTimer = null;
  }

  function handleServerMessage(msg) {
    switch (msg.type) {
      case 'WELCOME':
        if (msg.accepted) {
          setConnStatus('online');
          showAppShell();
        } else {
          state.authRejected = true;
          stopPingLoop();
          setConnStatus('offline');
          showJoinScreen(msg.reason || 'Accesso non autorizzato. Scansiona il nuovo QR code.');
        }
        break;

      case 'PONG':
        if (typeof msg.clientEpochMs === 'number') {
          const rtt = Date.now() - msg.clientEpochMs;
          if (rtt >= 0 && rtt < 5000) {
            state.rttMs = state.rttMs === 0 ? rtt : state.rttMs * 0.7 + rtt * 0.3;
          }
        }
        break;

      case 'SESSION_STATE':
        state.sessionMode = msg.mode || 'ACTIVE';
        state.sessionPhase = msg.phaseLabel || '';
        state.nextTrackTitle = msg.nextTrackTitle || '';
        state.nextPhaseLabel = msg.nextPhaseLabel || '';
        updateOverlayAndFooter();
        break;

      case 'TRACK_DATA':
        renderTrack(msg);
        break;

      case 'SYNC_TICK':
        applySyncTick(msg);
        break;
    }
  }

  function renderTrack(trackMsg) {
    state.track = trackMsg;
    state.lastActiveLineIdx = -1;
    state.lineElements = [];
    state.spanElements = [];

    els.phaseLabel.textContent = trackMsg.phaseLabel || state.sessionPhase || 'Canto';
    els.songTitle.textContent = trackMsg.title || 'Coro · Testi Live';

    const mode = trackMsg.lyricsMode || 'NONE';
    const badgeLabels = {
      SYLLABLE: 'KAR',
      LINE: 'LRC',
      STATIC: 'TESTO',
      NONE: ''
    };
    const badge = badgeLabels[mode] || '';
    els.modeBadge.textContent = badge;
    els.modeBadge.classList.toggle('hidden', !badge);

    els.lyricsViewport.classList.toggle('static-mode', mode === 'STATIC');
    els.lyricsContainer.innerHTML = '';

    const lines = Array.isArray(trackMsg.lines) ? trackMsg.lines : [];
    if (mode === 'NONE' || lines.length === 0) {
      const box = document.createElement('div');
      box.className = 'no-lyrics-box';
      const p = document.createElement('div');
      p.className = 'no-lyrics-phase';
      p.textContent = trackMsg.phaseLabel || 'Canto in corso';
      const t = document.createElement('div');
      t.className = 'no-lyrics-title';
      t.textContent = trackMsg.title || '';
      const sub = document.createElement('div');
      sub.className = 'no-lyrics-sub';
      sub.textContent = 'Testo non disponibile per questo brano.';
      box.append(p, t, sub);
      els.lyricsContainer.appendChild(box);
      els.lyricsViewport.scrollTop = 0;
      updateOverlayAndFooter();
      return;
    }

    lines.forEach((line, lineIdx) => {
      const div = document.createElement('div');
      div.className = 'lyric-line';
      if (line.isParagraphStart && lineIdx > 0) {
        div.classList.add('paragraph-break');
      }
      if (mode === 'STATIC') {
        div.classList.add('static-line');
        div.textContent = line.text || '';
      } else if (mode === 'SYLLABLE' && Array.isArray(line.spans) && line.spans.length > 0) {
        const spansForLine = [];
        line.spans.forEach((sp) => {
          const spanEl = document.createElement('span');
          spanEl.className = 'lyric-span';
          spanEl.textContent = sp.text || '';
          div.appendChild(spanEl);
          spansForLine.push({ el: spanEl, startMs: sp.startMs, endMs: sp.endMs });
        });
        state.spanElements[lineIdx] = spansForLine;
      } else {
        div.textContent = line.text || '';
      }
      els.lyricsContainer.appendChild(div);
      state.lineElements.push(div);
    });

    if (mode === 'STATIC') {
      els.lyricsViewport.scrollTop = 0;
    }
    updateOverlayAndFooter();
  }

  function applySyncTick(tick) {
    const prevStatus = state.playbackStatus;
    state.playbackStatus = tick.status || 'IDLE';
    state.playbackRate = typeof tick.playbackRate === 'number' ? tick.playbackRate : 1.0;
    if (typeof tick.durationMs === 'number' && tick.durationMs > 0) {
      state.durationMs = tick.durationMs;
    } else if (state.track && state.track.durationMs > 0) {
      state.durationMs = state.track.durationMs;
    }

    const predictedPos = currentInterpolatedPositionMs();
    const serverPos = (tick.positionMs || 0) + (state.rttMs * 0.5 * state.playbackRate);
    const drift = Math.abs(serverPos - predictedPos);

    if (prevStatus !== state.playbackStatus || drift > 280 || state.playbackStatus !== 'PLAYING') {
      state.anchorPositionMs = serverPos;
      state.anchorPerfMs = performance.now();
    } else {
      // Correzione dolce per evitare salti visivi
      state.anchorPositionMs = predictedPos + (serverPos - predictedPos) * 0.35;
      state.anchorPerfMs = performance.now();
    }

    updateOverlayAndFooter();
    ensureAnimationLoop();
  }

  function currentInterpolatedPositionMs() {
    if (state.playbackStatus === 'PLAYING' || state.playbackStatus === 'FADING_OUT') {
      const elapsed = performance.now() - state.anchorPerfMs;
      return Math.max(0, state.anchorPositionMs + elapsed * state.playbackRate);
    }
    return state.anchorPositionMs;
  }

  function updateOverlayAndFooter() {
    const nextCombined = state.nextTrackTitle
      ? (state.nextPhaseLabel ? `${state.nextPhaseLabel}: ${state.nextTrackTitle}` : state.nextTrackTitle)
      : '';

    els.nextBar.classList.toggle('hidden', !nextCombined);
    if (nextCombined) els.nextText.textContent = nextCombined;

    if (!els.joinScreen.classList.contains('hidden')) {
      els.overlayScreen.classList.add('hidden');
      return;
    }

    const isBlackout = state.sessionMode === 'BLACKOUT';
    const isBusy = state.playbackStatus === 'LOADING' ||
      state.playbackStatus === 'PLAYING' ||
      state.playbackStatus === 'FADING_OUT';

    if (isBlackout) {
      els.overlayPhase.textContent = '';
      els.overlayTitle.textContent = 'Schermo oscurato';
      els.overlayNext.classList.add('hidden');
      els.overlayHint.textContent = 'Riattivato automaticamente dalla regia al prossimo canto';
      els.overlayScreen.classList.remove('hidden');
    } else if (!isBusy && (!state.track || state.track.lyricsMode === 'NONE' || state.playbackStatus === 'IDLE')) {
      els.overlayPhase.textContent = state.sessionPhase || '';
      els.overlayTitle.textContent = 'In attesa del prossimo canto';
      if (nextCombined) {
        els.overlayNext.textContent = `Prossimo: ${nextCombined}`;
        els.overlayNext.classList.remove('hidden');
      } else {
        els.overlayNext.classList.add('hidden');
      }
      els.overlayHint.textContent = 'Lo schermo resta pronto in modalità risparmio';
      els.overlayScreen.classList.remove('hidden');
    } else {
      els.overlayScreen.classList.add('hidden');
    }
  }

  function ensureAnimationLoop() {
    if (state.rafId != null) return;
    if (state.playbackStatus === 'PLAYING' || state.playbackStatus === 'FADING_OUT') {
      state.rafId = requestAnimationFrame(onAnimationFrame);
    }
  }

  function onAnimationFrame() {
    state.rafId = null;
    if (state.playbackStatus !== 'PLAYING' && state.playbackStatus !== 'FADING_OUT') {
      return;
    }

    const rawPosMs = currentInterpolatedPositionMs();
    if (state.durationMs > 0) {
      const pct = clamp((rawPosMs / state.durationMs) * 100, 0, 100);
      els.progressFill.style.width = `${pct.toFixed(1)}%`;
    }

    const track = state.track;
    if (track && (track.lyricsMode === 'SYLLABLE' || track.lyricsMode === 'LINE')) {
      const effectivePosMs = rawPosMs + (track.offsetMs || 0);
      updateKaraokeHighlight(track, effectivePosMs);
    }

    state.rafId = requestAnimationFrame(onAnimationFrame);
  }

  function updateKaraokeHighlight(track, posMs) {
    const lines = track.lines || [];
    if (lines.length === 0) return;

    let activeIdx = -1;
    for (let i = 0; i < lines.length; i++) {
      const start = lines[i].startMs;
      if (typeof start === 'number' && start <= posMs) {
        activeIdx = i;
      } else if (typeof start === 'number' && start > posMs) {
        break;
      }
    }

    if (activeIdx !== state.lastActiveLineIdx) {
      state.lastActiveLineIdx = activeIdx;
      for (let i = 0; i < state.lineElements.length; i++) {
        const el = state.lineElements[i];
        el.classList.toggle('active', i === activeIdx);
        el.classList.toggle('past', activeIdx >= 0 && i < activeIdx);
        el.classList.toggle('upcoming', activeIdx < 0 || i > activeIdx);
      }

      if (activeIdx >= 0 && state.lineElements[activeIdx]) {
        const target = state.lineElements[activeIdx];
        const viewportH = els.lyricsViewport.clientHeight;
        const targetTop = target.offsetTop - viewportH * 0.30;
        els.lyricsViewport.scrollTo({
          top: Math.max(0, targetTop),
          behavior: 'smooth'
        });
      }
    }

    if (track.lyricsMode === 'SYLLABLE') {
      for (let i = 0; i < state.spanElements.length; i++) {
        const spans = state.spanElements[i];
        if (!spans) continue;
        const isPastLine = activeIdx >= 0 && i < activeIdx;
        const isFutureLine = activeIdx < 0 || i > activeIdx;
        for (let s = 0; s < spans.length; s++) {
          const sp = spans[s];
          if (isPastLine) {
            sp.el.classList.add('sung');
            sp.el.classList.remove('current');
          } else if (isFutureLine) {
            sp.el.classList.remove('sung', 'current');
          } else {
            const started = posMs >= sp.startMs;
            const ended = typeof sp.endMs === 'number' ? posMs >= sp.endMs : (s < spans.length - 1 ? posMs >= spans[s + 1].startMs : false);
            sp.el.classList.toggle('sung', started && ended);
            sp.el.classList.toggle('current', started && !ended);
          }
        }
      }
    }
  }

  // Event listeners
  els.joinForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const name = els.displayNameInput.value.trim();
    const section = els.sectionInput.value.trim();
    const token = els.tokenInput.value.trim().toUpperCase();
    if (!name || !token) {
      els.joinError.textContent = 'Inserisci nome e codice sessione.';
      els.joinError.classList.remove('hidden');
      return;
    }
    state.displayName = name;
    state.section = section;
    state.token = token;
    localStorage.setItem(STORAGE_KEYS.displayName, name);
    localStorage.setItem(STORAGE_KEYS.section, section);
    localStorage.setItem(STORAGE_KEYS.token, token);
    els.joinError.classList.add('hidden');
    connectWebSocket();
  });

  els.fontDecBtn.addEventListener('click', () => {
    state.fontScale = clamp(state.fontScale - 0.1, 0.7, 2.0);
    applyFontScale();
  });

  els.fontIncBtn.addEventListener('click', () => {
    state.fontScale = clamp(state.fontScale + 0.1, 0.7, 2.0);
    applyFontScale();
  });

  els.themeToggleBtn.addEventListener('click', () => {
    state.theme = state.theme === 'dark' ? 'light' : 'dark';
    localStorage.setItem(STORAGE_KEYS.theme, state.theme);
    applyTheme();
  });

  els.profileBtn.addEventListener('click', () => {
    showJoinScreen('');
  });

  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') {
      if (els.joinScreen.classList.contains('hidden')) {
        requestWakeLock();
        if (!state.ws || state.ws.readyState !== WebSocket.OPEN) {
          connectWebSocket();
        }
      }
    }
  });

  // Avvio
  applyTheme();
  applyFontScale();
  if (state.displayName && state.token) {
    connectWebSocket();
  } else {
    showJoinScreen('');
  }
})();
