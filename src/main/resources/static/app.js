const audio = document.getElementById('audio');
const audioNext = document.getElementById('audio-next');

const CLIENT_KEY = 'musicweb-client-id';
const MASTER_KEY_KEY = 'musicweb-master-key';
const DEVICE_KEY = 'musicweb-device-name';
const SYNC_OFFSET_KEY = 'musicweb-sync-offset-ms';
const VOLUME_KEY = 'musicweb-volume';
const CROSSFADE_KEY = 'musicweb-crossfade-seconds';

function storedOr(key, fallback) {
  try { return localStorage.getItem(key) || fallback; } catch (_) { return fallback; }
}
function store(key, value) {
  try { localStorage.setItem(key, value); } catch (_) { /* private mode */ }
}
function forget(key) {
  try { localStorage.removeItem(key); } catch (_) { /* private mode */ }
}
function newId() {
  if (window.crypto && crypto.randomUUID) return crypto.randomUUID();
  return 'c-' + Math.random().toString(36).slice(2) + Date.now().toString(36);
}

let clientId = storedOr(CLIENT_KEY, '');
if (!clientId) { clientId = newId(); store(CLIENT_KEY, clientId); }
let masterKey = storedOr(MASTER_KEY_KEY, '');
let deviceName = storedOr(DEVICE_KEY, '');
let syncOffsetMs = Number(storedOr(SYNC_OFFSET_KEY, '0'));
if (!Number.isFinite(syncOffsetMs)) syncOffsetMs = 0;

function defaultDeviceName() {
  const ua = navigator.userAgent;
  const kind = /iPhone/.test(ua) ? 'iPhone'
    : /iPad/.test(ua) ? 'iPad'
    : /Android/.test(ua) ? 'Android'
    : /Windows/.test(ua) ? 'Windows'
    : /Macintosh|Mac OS/.test(ua) ? 'Mac'
    : /Linux/.test(ua) ? 'Linux'
    : 'Device';
  return `${kind} ${clientId.slice(-4)}`;
}
if (!deviceName) { deviceName = defaultDeviceName(); store(DEVICE_KEY, deviceName); }

let library = { tracks: [], playlists: [] };
let downloadProgress = {};
let state = { current: null, playing: false, playToken: null, queue: [],
  positionMillis: 0, durationMillis: 0, updatedAt: Date.now(), buffering: false, seekable: false,
  radioReady: false, timelineSeq: 0, trackStartAtServerMs: 0, switchAtServerMs: 0,
  switchToTrackId: null, streamCutSeq: 0 };
let control = { role: 'SLAVE', serverNow: Date.now(), keyConfigured: false };
let loadedAudioId = null;
/** Play token of the track actually loaded in activeAudio (null while handing off). */
let loadedToken = null;
let suppressAudioEvents = false;
let switchingTrack = false;
/** Set after a crossfade finishes until the server state catches up with the new track. */
let handoff = null;
/** Track id whose crossfade load failed; fall back to a normal switch for it. */
let crossfadeBlockedId = null;
let needPositionFix = false;
let wakeLock = null;
let listenBlocked = false;
let localPaused = false;
let playAttemptAt = 0;
/** Timestamp of the most recent pause (API or native). Prevents tryPlay()
 * from immediately fighting a pause the user just issued. */
let lastPauseAt = 0;
let hiddenResumeTimer = null;
let lastHiddenResumeAt = 0;
let hiddenResumeAttempts = 0;
/** True while activeAudio plays the continuous /api/radio stream. */
let radioActive = false;
/** streamCutSeq of the server broadcast this radio connection is attached to. */
let radioCutLoaded = null;
let radioNonce = 0;
let radioReconnectTimer = null;
let radioFailedCut = null;
let radioRetryNotBefore = 0;
let tearingDownRadio = false;
// Position is extrapolated from a monotonic clock, not wall-clock time, so a
// device with a wrong system clock still syncs to the server correctly.
let stateReceivedAt = performance.now();
let librarySignature = '';
let headerSignature = '';
let queueSignature = null;
let mediaSessionTrackId = null;
let activeView = 'player';
let libraryFilterTimer = null;
const openPlaylists = new Set();

let crossfadeSeconds = Number(storedOr(CROSSFADE_KEY, '6'));
if (![0, 5, 6, 8, 12].includes(crossfadeSeconds)) crossfadeSeconds = 6;
let activeAudio = audio;
let fadeAudio = audioNext;
let fadeRaf = null;
let fadeTimer = null;
let fadeTrackId = null; // track id loading or fading in on fadeAudio
let finishCrossfade = null; // completes the active fade (null until fadeAudio is playing)
let userVolume = 1;

const VIEWS = ['player', 'queue', 'library'];
const qs = id => document.getElementById(id);
const isMaster = () => control.role === 'MASTER';

/** Switches the mobile tab. On desktop every panel is visible, so this is a no-op. */
function showView(name) {
  if (!VIEWS.includes(name)) name = 'player';
  if (name === 'library' && !isMaster()) name = 'queue';
  activeView = name;

  document.querySelectorAll('.panel.view').forEach(panel => {
    panel.classList.toggle('active', panel.dataset.view === name);
  });
  document.querySelectorAll('.tabbar .tab').forEach(tab => {
    const on = tab.dataset.view === name;
    tab.classList.toggle('active', on);
    tab.setAttribute('aria-selected', on ? 'true' : 'false');
    tab.tabIndex = on ? 0 : -1;
  });

  updateMiniPlayer();
  if (name === 'library' && isMaster()) refreshLibraryIfChanged();
}

/** Shows the compact player strip when the user is browsing another tab. */
function updateMiniPlayer() {
  const node = qs('mini-player');
  if (!node) return;
  const track = state.current;
  const show = !!track && activeView !== 'player';
  node.hidden = !show;
  if (!show) return;

  qs('mini-title').textContent = track.title || 'Untitled';
  qs('mini-artist').textContent = track.artist || '';
  const art = qs('mini-art');
  if (art) {
    if (track.artworkUrl) { art.src = track.artworkUrl; art.hidden = false; }
    else { art.removeAttribute('src'); art.hidden = true; }
  }
  const duration = !radioActive && Number.isFinite(audioForCurrent().duration) && audioForCurrent().duration > 0
    ? audioForCurrent().duration * 1000 : (state.durationMillis || 0);
  const position = !radioActive && loadedAudioId && Number.isFinite(audioForCurrent().currentTime)
    ? audioForCurrent().currentTime * 1000 : serverPosition();
  const pct = duration > 0 ? Math.min(100, Math.max(0, (position / duration) * 100)) : 0;
  const bar = qs('mini-progress-bar');
  if (bar) bar.style.width = `${pct}%`;
}

function setListenPrompt(visible) {
  listenBlocked = visible;
  const main = qs('listen-btn');
  const mini = qs('mini-listen');
  if (main) main.hidden = !visible;
  if (mini) mini.hidden = !visible;
}

/**
 * Derives the "Tap to listen" prompt from real playback state instead of only
 * from a rejected play() promise. A newly joined listener (or a tab whose
 * autoplay was silently blocked) therefore always gets the prompt while the
 * station is playing and its own audio is paused.
 */
function updateListenPrompt() {
  const el = audioForCurrent();
  const blocked = !!state.playing && !state.buffering && !!state.current && !!state.playToken
    && !localPaused && el.paused;
  setListenPrompt(blocked);
}

function setConnected(online) {
  const dot = qs('conn-dot');
  if (!dot) return;
  dot.classList.toggle('online', online);
  dot.title = online ? 'Live' : 'Reconnecting…';
  dot.setAttribute('aria-label', dot.title);
}

let toastTimer = null;
function toast(message) {
  const node = qs('toast');
  if (!node) return;
  node.textContent = message;
  node.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { node.hidden = true; }, 4500);
}

function el(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined && text !== null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function button(label, handler, className = 'small secondary') {
  const node = el('button', label, className);
  node.type = 'button';
  node.addEventListener('click', handler);
  return node;
}

function errorMessage(text, fallback) {
  if (!text) return fallback;
  try {
    const data = JSON.parse(text);
    if (data && typeof data.error === 'string' && data.error) return data.error;
    if (data && typeof data.message === 'string' && data.message) return data.message;
  } catch (_) { /* not JSON */ }
  return text.length > 300 ? fallback : text;
}

async function api(path, params = {}, method = 'POST') {
  const values = new URLSearchParams(params);
  // Servlet containers do not reliably parse form bodies on DELETE/GET.
  const usesBody = method === 'POST' || method === 'PUT' || method === 'PATCH';
  const url = usesBody ? path : `${path}?${values.toString()}`;
  const response = await fetch(url, { method, body: usesBody ? values : undefined });
  const text = await response.text();
  if (!response.ok) {
    throw new Error(errorMessage(text, response.statusText || `Request failed (${response.status}).`));
  }
  return text ? JSON.parse(text) : null;
}

/** Disables a button and shows a label while an async action is running. */
async function withBusy(node, busyLabel, task) {
  if (!node || node.disabled) return undefined;
  const original = node.textContent;
  node.disabled = true;
  node.textContent = busyLabel;
  try {
    return await task();
  } finally {
    node.disabled = false;
    node.textContent = original;
  }
}

function askConfirm(message, yesLabel = 'Confirm') {
  const dialog = qs('confirm-dialog');
  const msg = qs('confirm-message');
  const yes = qs('confirm-yes');
  const no = qs('confirm-no');
  if (!dialog || !dialog.showModal) return Promise.resolve(confirm(message));
  msg.textContent = message;
  yes.textContent = yesLabel;
  return new Promise(resolve => {
    let onCancel;
    const cleanup = result => {
      if (onCancel) dialog.removeEventListener('cancel', onCancel);
      if (dialog.open) dialog.close();
      resolve(result);
    };
    onCancel = e => { e.preventDefault(); cleanup(false); };
    yes.onclick = () => cleanup(true);
    no.onclick = () => cleanup(false);
    dialog.addEventListener('cancel', onCancel);
    dialog.showModal();
  });
}

function librarySignatureOf(lib) {
  const tracks = lib.tracks
    .map(t => `${t.id}:${t.cacheStatus || ''}:${t.cachedFileName || ''}:${t.playCount || 0}`)
    .join('|');
  const playlists = lib.playlists.map(p => `${p.id}:${p.name}:${p.trackIds.join(',')}`).join('|');
  return `${tracks}#${playlists}`;
}

async function loadLibrary() {
  library = await api('/api/library', {}, 'GET');
  librarySignature = librarySignatureOf(library);
  renderLibrary();
  renderPlaylists();
}

/**
 * Background cache work changes the library server-side without any player
 * event, so masters poll quietly and only re-render when something changed.
 */
async function refreshLibraryIfChanged() {
  if (!isMaster() || document.visibilityState !== 'visible') return;
  try {
    const next = await api('/api/library', {}, 'GET');
    const signature = librarySignatureOf(next);
    if (signature === librarySignature) return;
    library = next;
    librarySignature = signature;
    renderLibrary();
    renderPlaylists();
  } catch (_) { /* transient; the next poll will retry */ }
}

/**
 * Polls active download percentages while something is queued/downloading.
 * Updates the per-track badges in place instead of re-rendering the library.
 */
async function refreshDownloadProgress(force) {
  if (!isMaster() || document.visibilityState !== 'visible') return;
  const queued = library.tracks.some(t => (t.cacheStatus || '').toUpperCase() === 'QUEUED');
  const active = Object.keys(downloadProgress).length > 0;
  if (!force && !queued && !active) return;
  try {
    const next = (await api('/api/cache/progress', {}, 'GET')) || {};
    const previous = downloadProgress;
    downloadProgress = next;
    let finishedOne = false;
    for (const id of Object.keys(previous)) {
      if (!(id in next)) { finishedOne = true; break; }
    }
    document.querySelectorAll('[data-progress-for]').forEach(node => {
      applyProgressLabel(node, node.dataset.progressFor);
    });
    renderPlaylistProgress();
    if (finishedOne) refreshLibraryIfChanged();
  } catch (_) { /* transient; the next poll will retry */ }
}

// ---- Role UI --------------------------------------------------------------

function applyControl(next) {
  const wasMaster = isMaster();
  control = next || control;
  const master = isMaster();

  document.querySelectorAll('.master-only').forEach(node => { node.hidden = !master; });
  const slaveBox = qs('slave-box');
  if (slaveBox) slaveBox.hidden = master;
  else qs('request-control-btn').hidden = master;
  const sync = qs('sync-control');
  if (sync) sync.hidden = master;
  qs('key-release').hidden = !master;
  // Only the master gets native controls; listeners follow the station and
  // must not be able to pause it (or their own device).
  audio.controls = isMaster();
  // Role changes alter which queue actions exist, so force a re-render.
  queueSignature = null;

  const chip = qs('role-chip');
  chip.textContent = master
    ? 'Master'
    : (control.masterLabel ? `Listening · ${control.masterLabel}` : 'Listening');
  chip.className = 'role-chip' + (master ? ' master' : '');

  if (!master && activeView === 'library') activeView = 'queue';
  showView(activeView);
  renderPlayer();
  // Library is only visible to the master; avoid refetching it on every
  // control event caused by other devices reconnecting.
  if (master && !wasMaster) loadLibrary().catch(console.error);
}

async function register() {
  const result = await api('/api/session/register', {
    clientId, label: deviceName || 'This device', key: masterKey
  });
  applyControl(result);
}

// ---- Rendering ------------------------------------------------------------

function sourceLabel(track) {
  if (track.sourceType === 'LOCAL') return 'Local upload';
  if (track.cachedFileName) return 'Downloaded';
  if (track.sourceType === 'YOUTUBE') return 'YouTube';
  if (track.sourceType === 'SOUNDCLOUD') return 'SoundCloud';
  return track.sourceType || 'Remote';
}

function cacheLabel(status) {
  switch ((status || '').toUpperCase()) {
    case 'READY': return 'Ready offline';
    case 'QUEUED': return 'Queued…';
    case 'FAILED': return 'Download failed';
    case 'LINKED': return 'Matched local file';
    default: return null;
  }
}

function applyProgressLabel(node, trackId) {
  const pct = downloadProgress[trackId];
  node.textContent = Number.isFinite(pct) ? `Downloading… ${pct}%` : 'Queued…';
}

function playlistProgressText(playlist) {
  const ids = new Set(playlist.trackIds);
  const tracks = library.tracks.filter(t => ids.has(t.id));
  const queued = tracks.filter(t => (t.cacheStatus || '').toUpperCase() === 'QUEUED');
  if (!queued.length) return '';
  const known = queued.map(t => downloadProgress[t.id]).filter(Number.isFinite);
  const avg = known.length ? ` · ${Math.round(known.reduce((a, b) => a + b, 0) / known.length)}%` : '';
  return `Downloading ${queued.length} of ${tracks.length} ${tracks.length === 1 ? 'song' : 'songs'}…${avg}`;
}

function renderPlaylistProgress() {
  document.querySelectorAll('[data-playlist-progress]').forEach(node => {
    const playlist = library.playlists.find(p => p.id === node.dataset.playlistProgress);
    node.textContent = playlist ? playlistProgressText(playlist) : '';
    node.hidden = !node.textContent;
  });
}

function badgesFor(track) {
  const wrap = el('div', null, 'badges');
  wrap.append(el('span', sourceLabel(track), track.cachedFileName ? 'badge cached' : 'badge'));
  wrap.append(el('span', `Plays: ${track.playCount}`, 'badge'));
  const cache = cacheLabel(track.cacheStatus);
  if (cache) {
    const badge = el('span', cache, track.cacheStatus === 'FAILED' ? 'badge failed' : 'badge');
    if ((track.cacheStatus || '').toUpperCase() === 'QUEUED') {
      badge.dataset.progressFor = track.id;
      applyProgressLabel(badge, track.id);
    }
    wrap.append(badge);
  }
  return wrap;
}

function command(label, path, params = {}, className = 'small secondary') {
  return button(label, () => {
    api(path, { clientId, ...params }).catch(error => toast(error.message));
  }, className);
}

function trackRow(track, options = {}) {
  const row = el('div', null, 'item');
  const meta = el('div', null, 'meta');
  meta.append(el('div', track.title || 'Untitled', 'title'));
  meta.append(el('div', track.artist || '', 'muted small'));
  meta.append(badgesFor(track));

  if (options.playlistId) {
    const actions = el('div', null, 'row');
    const move = el('div', null, 'move-group');
    const upBtn = button('↑', () => {
      api(`/api/playlists/${options.playlistId}/move`,
        { clientId, fromIndex: options.index, toIndex: options.index - 1 })
        .then(() => loadLibrary()).catch(error => toast(error.message));
    }, 'small secondary');
    const downBtn = button('↓', () => {
      api(`/api/playlists/${options.playlistId}/move`,
        { clientId, fromIndex: options.index, toIndex: options.index + 1 })
        .then(() => loadLibrary()).catch(error => toast(error.message));
    }, 'small secondary');
    upBtn.disabled = options.index === 0;
    downBtn.disabled = options.index >= options.total - 1;
    upBtn.title = 'Move up';
    downBtn.title = 'Move down';
    upBtn.setAttribute('aria-label', `Move ${track.title || 'this song'} up`);
    downBtn.setAttribute('aria-label', `Move ${track.title || 'this song'} down`);
    move.append(upBtn, downBtn);
    actions.append(move);

    actions.append(command('Play', '/api/play-now', { trackId: track.id }));
    actions.append(command('Next', '/api/queue', { trackId: track.id, mode: 'NEXT' }));
    actions.append(button('Remove', async () => {
      try {
        await api(`/api/playlists/${options.playlistId}/tracks/${track.id}`, { clientId }, 'DELETE');
        await loadLibrary();
      } catch (error) {
        toast(error.message);
      }
    }, 'small danger'));
    row.append(meta, actions);
    return row;
  }

  const actions = el('div', null, 'row');
  actions.append(command('Play', '/api/play-now', { trackId: track.id }));
  actions.append(command('Next', '/api/queue', { trackId: track.id, mode: 'NEXT' }));
  actions.append(command('After', '/api/queue', { trackId: track.id, mode: 'AFTER' }));
  actions.append(command('Queue', '/api/queue', { trackId: track.id, mode: 'NORMAL' }));

  if (library.playlists.length) {
    const select = el('select', null, 'small');
    select.append(el('option', 'Add to playlist…'));
    select.firstChild.value = '';
    for (const playlist of library.playlists) {
      const option = el('option', playlist.name);
      option.value = playlist.id;
      select.append(option);
    }
    select.addEventListener('change', async () => {
      if (!select.value) return;
      const target = select.value;
      select.value = '';
      try {
        await api(`/api/playlists/${target}/tracks`, { clientId, trackId: track.id });
        await loadLibrary();
        const playlist = library.playlists.find(p => p.id === target);
        toast(`Added ${track.title ? `“${track.title}” ` : 'song '}to “${playlist ? playlist.name : 'playlist'}”.`);
      } catch (error) {
        toast(error.message);
      }
    });
    actions.append(select);
  }
  row.append(meta, actions);
  return row;
}

function renderList(container, rows, emptyText) {
  container.replaceChildren();
  if (!rows.length) {
    container.append(el('div', emptyText, 'empty'));
    return;
  }
  for (const row of rows) container.append(row);
}

function renderLibrary() {
  const container = qs('library');
  const filterInput = qs('library-filter');
  const filter = (filterInput?.value || '').trim().toLowerCase();
  const downloaded = library.tracks.filter(t => t.sourceType === 'LOCAL' || t.cachedFileName || t.cacheStatus === 'READY');
  const visible = filter
    ? downloaded.filter(t => `${t.title || ''} ${t.artist || ''}`.toLowerCase().includes(filter))
    : downloaded;

  const count = qs('library-count');
  if (count) {
    count.textContent = filter
      ? `${visible.length} of ${downloaded.length} songs`
      : `${downloaded.length} ${downloaded.length === 1 ? 'song' : 'songs'}`;
  }

  renderList(container, visible.map(t => trackRow(t)),
    filter ? 'No downloaded songs match that filter.' : 'No downloaded songs yet. Play or cache songs to see them here.');
}

function populatePlaylistTracks(details, tracks, playlistId) {
  if (details.dataset.loaded) return;
  details.dataset.loaded = '1';
  const inner = details.querySelector('.list');
  if (!inner) return;
  inner.replaceChildren(...tracks.map((track, index) =>
    trackRow(track, { playlistId, index, total: tracks.length })));
}

function renderPlaylists() {
  const container = qs('playlists');
  const importSelect = qs('import-playlist');
  const previous = importSelect.value;
  importSelect.replaceChildren();

  const tracksById = new Map(library.tracks.map(t => [t.id, t]));
  const rows = library.playlists.map(playlist => {
    importSelect.append(Object.assign(el('option', playlist.name), { value: playlist.id }));
    const row = el('div', null, 'item');
    const meta = el('div', null, 'meta');
    meta.append(el('div', playlist.name, 'title'));
    // Keep playlist order (library.tracks is in insertion order, not playlist order).
    const tracks = playlist.trackIds.map(id => tracksById.get(id)).filter(Boolean);
    meta.append(el('div', `${tracks.length} ${tracks.length === 1 ? 'song' : 'songs'}`, 'muted small'));
    const progressText = playlistProgressText(playlist);
    const progressEl = el('div', progressText || null, 'muted small');
    progressEl.dataset.playlistProgress = playlist.id;
    progressEl.hidden = !progressText;
    meta.append(progressEl);

    const actions = el('div', null, 'row');
    actions.append(command('Queue all', `/api/playlists/${playlist.id}/queue`, { mode: 'NORMAL' }));
    actions.append(command('Next all', `/api/playlists/${playlist.id}/queue`, { mode: 'NEXT' }));

    const downloadBtn = button('Download', () => withBusy(downloadBtn, 'Downloading…', async () => {
      await api(`/api/playlists/${playlist.id}/download`, { clientId });
      toast('Download started — progress shows beside each song.');
      await refreshLibraryIfChanged();
      await refreshDownloadProgress(true);
    }).catch(error => toast(error.message)), 'small secondary');
    actions.append(downloadBtn);

    const deleteBtn = button('Delete', () => withBusy(deleteBtn, 'Deleting…', async () => {
      if (!await askConfirm(`Delete playlist “${playlist.name}”? Songs stay in your library.`, 'Delete')) return;
      await api(`/api/playlists/${playlist.id}`, { clientId }, 'DELETE');
      await loadLibrary();
    }).catch(error => toast(error.message)), 'small danger');
    actions.append(deleteBtn);

    row.append(meta, actions);
    const wrapper = el('div', null, 'playlist-block');
    wrapper.append(row);
    if (tracks.length) {
      // Collapsed by default: a 100-song playlist should not turn the whole
      // library into an endless scroll. Track rows are built lazily on first open.
      const details = el('details', null, 'playlist-tracks');
      const summary = el('summary', `Show ${tracks.length} ${tracks.length === 1 ? 'song' : 'songs'}`);
      details.append(summary);
      const inner = el('div', null, 'list');
      details.append(inner);
      details.addEventListener('toggle', () => {
        if (details.open) {
          openPlaylists.add(playlist.id);
          populatePlaylistTracks(details, tracks, playlist.id);
        } else {
          openPlaylists.delete(playlist.id);
        }
      });
      if (openPlaylists.has(playlist.id)) {
        details.open = true;
        populatePlaylistTracks(details, tracks, playlist.id);
      }
      wrapper.append(details);
    } else {
      wrapper.append(el('div', 'No songs yet.', 'empty'));
    }
    return wrapper;
  });

  if (previous && library.playlists.some(p => p.id === previous)) importSelect.value = previous;
  renderList(container, rows, 'No playlists yet.');
}

function setState(next) {
  state = next;
  stateReceivedAt = performance.now();
}

function serverPosition() {
  const elapsed = Math.max(0, performance.now() - stateReceivedAt);
  // Radio joins the live stream directly; the per-device offset only applies
  // to per-track playback, where the client controls the audio clock.
  const offset = isMaster() || radioActive ? 0 : syncOffsetMs;
  return (state.positionMillis || 0) + elapsed + offset;
}

function formatTime(millis) {
  if (!Number.isFinite(millis) || millis < 0) millis = 0;
  const total = Math.floor(millis / 1000);
  return `${Math.floor(total / 60)}:${String(total % 60).padStart(2, '0')}`;
}

function syncOffsetLabel() {
  const seconds = (syncOffsetMs / 1000).toFixed(1);
  return `${syncOffsetMs > 0 ? '+' : ''}${seconds}s`;
}

function setSyncOffset(ms) {
  syncOffsetMs = Math.max(-10000, Math.min(10000, Math.round(ms / 100) * 100));
  store(SYNC_OFFSET_KEY, String(syncOffsetMs));
  const label = qs('sync-offset-value');
  if (label) label.textContent = syncOffsetLabel();
  renderProgress();
  correctPosition(true);
}

function audioForCurrent() {
  // During crossfade keep reporting the outgoing track for stable progress/UI.
  return activeAudio;
}

// ---- Continuous radio stream ---------------------------------------------

function streamCut() {
  return state.streamCutSeq ?? 0;
}

function canUseRadio() {
  if (!state || !state.playing || state.buffering || !state.current || !state.radioReady) return false;
  if (radioFailedCut !== null && radioFailedCut === streamCut()
      && Date.now() < radioRetryNotBefore) return false;
  return true;
}

/** Whether the active audio element is playing the song the server reports. */
function audioMatchesTrack() {
  if (radioActive) return !!state.current;
  return !!loadedAudioId && loadedAudioId === state.current?.id;
}

function cancelRadioReconnect() {
  if (radioReconnectTimer) { clearTimeout(radioReconnectTimer); radioReconnectTimer = null; }
}

function stopRadio() {
  cancelRadioReconnect();
  radioActive = false;
  radioCutLoaded = null;
  loadedAudioId = null;
  loadedToken = null;
  tearingDownRadio = true;
  suppressAudioEvents = true;
  try {
    audio.pause();
    audio.removeAttribute('src');
    audio.load();
  } finally {
    tearingDownRadio = false;
  }
  setTimeout(() => { suppressAudioEvents = false; }, 300);
  audio.volume = userVolume;
}

function startRadio() {
  if (!state || !state.current) return;
  cancelRadioReconnect();
  if (fadeRaf || fadeTrackId || finishCrossfade) cancelCrossfade();
  suppressAudioEvents = true;
  switchingTrack = true;
  if (activeAudio !== audio) {
    // Radio always plays on the main element so native controls stay attached.
    suppressAudioEvents = true;
    activeAudio.pause();
    audioNext.pause();
    audioNext.removeAttribute('src');
    audioNext.load();
    audioNext.volume = 0;
    activeAudio = audio;
    fadeAudio = audioNext;
  }
  audio.volume = userVolume;
  radioNonce += 1;
  audio.pause();
  // The server fans every connection out of one shared broadcast, so the
  // stream URL carries no track/epoch: it stays open across skips and natural
  // track changes. It is only reopened when the server cuts the broadcast
  // (pause/resume, seek, stop, immediate fallback), signalled by streamCutSeq.
  audio.src = `/api/radio?n=${radioNonce}`;
  audio.load();
  radioActive = true;
  radioCutLoaded = streamCut();
  radioFailedCut = null;
  radioRetryNotBefore = 0;
  loadedAudioId = null;
  loadedToken = null;
  handoff = null;
  needPositionFix = false;
  setTimeout(() => { suppressAudioEvents = false; switchingTrack = false; }, 1000);
  console.log('[music] radio stream starting cut=%s track=%s switchAt=%s',
    radioCutLoaded, state.current?.id, state.switchAtServerMs || 0);
  tryPlay(true);
  updateMediaSession();
}

function scheduleRadioReconnect(delay = 400) {
  if (radioReconnectTimer || !radioActive) return;
  radioReconnectTimer = setTimeout(async () => {
    radioReconnectTimer = null;
    if (!radioActive) return;
    // The shared stream closed (server restart, idle timeout or network drop).
    // Re-read the authoritative state and rejoin at the live edge.
    try {
      const next = await api('/api/state', {}, 'GET');
      if ((next.updatedAt || 0) >= (state.updatedAt || 0)) setState(next);
    } catch (_) { /* use the latest pushed state */ }
    if (!radioActive) return;
    if (state.playing && state.buffering) {
      scheduleRadioReconnect(800); // next track is still preparing
      return;
    }
    if (state.playing && canUseRadio() && state.current) {
      startRadio();
      return;
    }
    renderPlayer();
  }, delay);
}

function correctPosition(force) {
  if (radioActive) return; // live stream cannot be seeked; state drives the UI
  if (isMaster() || !state.seekable || !state.current || !loadedAudioId) return;
  const el = audioForCurrent();
  const target = serverPosition() / 1000;
  const drift = Math.abs(el.currentTime - target);
  if (force || drift > 2) {
    try { el.currentTime = Math.max(0, target); } catch (_) { /* metadata not ready */ }
  }
}

function cancelCrossfade() {
  if (fadeRaf) { cancelAnimationFrame(fadeRaf); fadeRaf = null; }
  if (fadeTimer) { clearTimeout(fadeTimer); fadeTimer = null; }
  finishCrossfade = null;
  fadeTrackId = null;
  suppressAudioEvents = true;
  fadeAudio.pause();
  fadeAudio.removeAttribute('src');
  fadeAudio.load();
  fadeAudio.volume = 0;
  activeAudio.volume = userVolume;
  setTimeout(() => { suppressAudioEvents = false; }, 300);
}

function startCrossfade(nextTrack) {
  if (radioActive || !crossfadeSeconds || !nextTrack || !state.playToken || fadeTrackId) return;
  // Next track must be cached/local to have a stable stream URL.
  const nextId = nextTrack.id;
  fadeTrackId = nextId;
  fadeAudio.volume = 0;
  fadeAudio.src = `/api/stream/${encodeURIComponent(nextId)}`;
  fadeAudio.load();
  const begin = () => {
    if (fadeTrackId !== nextId || !state.playing || localPaused) return;
    const from = activeAudio;
    const to = fadeAudio;
    const ms = crossfadeSeconds * 1000;
    const oldId = loadedAudioId;
    // Token of the outgoing audio, not necessarily the latest server state:
    // the server may already have advanced into the incoming track.
    const oldToken = loadedToken || state.playToken;
    let startedAt = 0;
    let hold = Promise.resolve();
    const finish = () => {
      if (fadeTrackId !== nextId) return;
      if (fadeRaf) { cancelAnimationFrame(fadeRaf); fadeRaf = null; }
      if (fadeTimer) { clearTimeout(fadeTimer); fadeTimer = null; }
      finishCrossfade = null;
      from.pause();
      from.volume = 0;
      to.volume = userVolume;
      activeAudio = to;
      fadeAudio = from;
      loadedAudioId = nextId;
      fadeTrackId = null;
      switchingTrack = false;
      setTimeout(() => { suppressAudioEvents = false; }, 300);
      if (isMaster() && oldToken && state.playToken === oldToken && state.current?.id === oldId) {
        // The next track has already been audible during the fade; tell the
        // server to start its clock at that offset so listeners stay in sync.
        const playedMillis = Number.isFinite(to.currentTime)
          ? Math.max(0, Math.round(to.currentTime * 1000)) : 0;
        // Until the matching server state arrives, renderPlayer must not treat
        // the still-old state as authoritative and switch back to the old track.
        loadedToken = null;
        handoff = { token: oldToken, fromId: oldId, toId: nextId, at: Date.now() };
        hold.then(() => api('/api/player/finished', { clientId, token: oldToken, positionMillis: playedMillis })).catch(() => {});
      } else if (state.current?.id === nextId) {
        // Server already advanced into the incoming track; just adopt its token.
        loadedToken = state.playToken || null;
      } else {
        loadedToken = null;
      }
    };
    const step = now => {
      if (fadeTrackId !== nextId) { fadeRaf = null; return; }
      const t = Math.min(1, (now - startedAt) / ms);
      from.volume = Math.cos(t * Math.PI / 2) * userVolume;
      to.volume = Math.sin(t * Math.PI / 2) * userVolume;
      if (t < 1) { fadeRaf = requestAnimationFrame(step); return; }
      fadeRaf = null;
      finish();
    };
    to.play().then(() => {
      if (fadeTrackId !== nextId) { to.pause(); return; }
      // The fade is still valid if the server is either still on the outgoing
      // track (preemptive fade) or has already advanced into the incoming one.
      const stillOnOutgoing = state.playToken === oldToken && state.current?.id === oldId
        && state.queue[0]?.track?.id === nextId;
      const alreadyOnIncoming = state.current?.id === nextId;
      if (!state.playing || localPaused || (!stillOnOutgoing && !alreadyOnIncoming)) {
        cancelCrossfade();
        return;
      }
      startedAt = performance.now();
      suppressAudioEvents = true;
      // Tell the server to hold its natural end-of-track advance once playback
      // has actually started, so a slow stream load cannot outlast the hold.
      if (isMaster() && oldToken) {
        hold = api('/api/player/crossfade', { clientId, token: oldToken, holdMillis: ms + 2000 }).catch(() => {});
      }
      finishCrossfade = finish;
      // rAF pauses in hidden tabs; finish now so audio and the server stay in sync.
      if (document.visibilityState !== 'visible') { finish(); return; }
      fadeRaf = requestAnimationFrame(step);
      fadeTimer = setTimeout(() => { finish(); }, ms + 250);
    }).catch(() => {
      if (fadeTrackId === nextId) {
        fadeTrackId = null;
        finishCrossfade = null;
        if (fadeTimer) { clearTimeout(fadeTimer); fadeTimer = null; }
        to.pause();
        to.volume = 0;
        from.volume = userVolume;
        setTimeout(() => { suppressAudioEvents = false; }, 300);
      }
    });
  };
  if (fadeAudio.readyState >= 2) begin();
  else fadeAudio.addEventListener('canplay', begin, { once: true });
}

function updateMediaSession() {
  if (!('mediaSession' in navigator)) return;
  const track = state.current;
  if ('MediaMetadata' in window && track && track.id !== mediaSessionTrackId) {
    mediaSessionTrackId = track.id;
    const artwork = track.artworkUrl ? [{ src: track.artworkUrl }] : [];
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title || 'Untitled',
      artist: track.artist || 'Music Web',
      album: 'Music Web',
      artwork,
    });
  } else if (!track && mediaSessionTrackId !== null) {
    mediaSessionTrackId = null;
    navigator.mediaSession.metadata = null;
  }
  // Keeps the OS media notification alive through track switches, which also
  // stops mobile browsers from discarding the tab between songs.
  navigator.mediaSession.playbackState = !track ? 'none'
    : ((state.playing && !localPaused) ? 'playing' : 'paused');
}

function seekBy(seconds) {
  if (!isMaster() || !state.seekable || !state.current || !state.playToken) return;
  if (!radioActive && !loadedAudioId) return;
  cancelCrossfade();
  const base = radioActive ? serverPosition() / 1000 : audioForCurrent().currentTime;
  const target = Math.max(0, base + seconds);
  api('/api/player/seek', { clientId, token: state.playToken, positionMillis: Math.round(target * 1000) })
    .catch(() => {});
}

function setupMediaSession() {
  if (!('mediaSession' in navigator)) return;
  const handlers = {
    play: () => {
      if (isMaster()) api('/api/player/play', { clientId }).catch(() => {});
      else {
        localPaused = false;
        correctPosition(true);
        tryPlay(true);
        updateMediaSession();
      }
    },
    pause: () => {
      if (isMaster()) {
        // Explicit user pause (lockscreen/headset controls): don't let the
        // hidden-tab resume logic fight it before the server state arrives.
        lastPauseAt = Date.now();
        api('/api/player/pause', { clientId }).catch(() => {});
      } else {
        // Listeners cannot pause; immediately resume so the station keeps playing.
        localPaused = false;
        correctPosition(true);
        tryPlay(true);
        updateMediaSession();
      }
    },
    nexttrack: () => {
      if (isMaster()) api('/api/player/skip', { clientId }).catch(() => {});
    },
    seekbackward: details => seekBy(-(details.seekOffset || 10)),
    seekforward: details => seekBy(details.seekOffset || 10),
    seekto: details => {
      if (isMaster() && Number.isFinite(details.seekTime) && state.playToken) {
        cancelCrossfade();
        api('/api/player/seek', { clientId, token: state.playToken, positionMillis: Math.round(details.seekTime * 1000) })
          .catch(() => {});
      }
    },
  };
  for (const [action, handler] of Object.entries(handlers)) {
    try { navigator.mediaSession.setActionHandler(action, handler); } catch (_) { /* unsupported */ }
  }
}

function renderPlayer() {
  const track = state.current;
  const signature = [
    track?.id || '', track?.title || '', track?.artist || '',
    track?.playCount ?? 0, track?.cacheStatus || '', track?.cachedFileName || '',
    track?.artworkUrl || '', state.playing, state.buffering, state.durationMillis || 0,
  ].join('|');
  if (signature !== headerSignature) {
    headerSignature = signature;
    qs('now-title').textContent = track ? track.title : 'Nothing playing';
    qs('now-artist').textContent = track ? (track.artist || '') : '';
    const art = qs('now-art');
    if (art) {
      if (track?.artworkUrl) { art.src = track.artworkUrl; art.hidden = false; }
      else { art.removeAttribute('src'); art.hidden = true; }
    }
    const badges = qs('now-badges');
    badges.replaceChildren();
    if (track) badges.append(badgesFor(track));
    qs('preparing').hidden = !state.buffering;
    qs('time-total').textContent = formatTime(state.durationMillis);
    document.title = track ? `${track.title} · Music Web` : 'Music Web';
    updateMiniPlayer();
  }

  // Never point the element at a song that is still downloading.
  const trackId = track ? track.id : null;
  const playbackId = track && !state.buffering && state.playToken ? track.id : null;
  // A completed crossfade briefly outruns the server state (the /finished POST
  // and its SSE broadcast are still in flight). Ignore that stale snapshot so
  // the freshly faded-in audio is not paused and switched back to the old song.
  if (handoff && (Date.now() - handoff.at > 8000 || state.playToken !== handoff.token
      || state.current?.id !== handoff.fromId)) {
    handoff = null;
  }
  if (playbackId && playbackId === loadedAudioId) {
    loadedToken = state.playToken;
  }

  // Radio mode: one shared /api/radio broadcast plays across song boundaries.
  // Natural track changes, scheduled skips and queue edits keep the same
  // connection; only a server-side broadcast cut (pause/resume, seek, stop,
  // immediate fallback) changes streamCutSeq and warrants reopening at the
  // live edge.
  if (radioFailedCut !== null && radioFailedCut !== streamCut()) {
    radioFailedCut = null;
    radioRetryNotBefore = 0;
  }
  const radioWanted = canUseRadio();
  let radioRestarted = false;
  if (radioActive) {
    if (!track) {
      stopRadio();
    } else if (radioCutLoaded !== streamCut()) {
      if (radioWanted) {
        startRadio();
        radioRestarted = true;
      } else if (state.playing && !state.buffering && !state.radioReady) {
        // New song has no radio-ready file: fall back to per-track playback.
        stopRadio();
      } else if (!audioForCurrent().paused) {
        // Preparing next track or paused: stop stale audio, keep the source
        // loaded so native play still works while the station is paused.
        audioForCurrent().pause();
      }
    } else if (state.playing && !state.buffering && !state.radioReady) {
      // The continuous stream ran out at a song that could not be mixed ahead.
      stopRadio();
    } else if (!state.playing && !state.buffering && !audioForCurrent().paused) {
      audioForCurrent().pause();
    }
  } else if (radioWanted) {
    startRadio();
    radioRestarted = true;
  }

  if (!radioActive) {
    // Per-track playback (fallback for uncached/live tracks, or when the
    // radio stream failed or is disabled).
    if (!track) {
      handoff = null;
      cancelCrossfade();
      if (activeAudio.hasAttribute('src')) {
        suppressAudioEvents = true;
        activeAudio.pause();
        activeAudio.removeAttribute('src');
        activeAudio.load();
        setTimeout(() => { suppressAudioEvents = false; }, 300);
      }
      loadedAudioId = null;
      loadedToken = null;
    } else if (!handoff && playbackId !== loadedAudioId) {
      const curSrc = activeAudio.getAttribute('src') || '';
      // Use trackId (not playbackId) so a crossfade handoff still matches while
      // the server briefly reports buffering=true for the track we already loaded.
      const alreadyThere = curSrc.includes(encodeURIComponent(trackId));
      const fadingIn = fadeTrackId === trackId;
      if (fadingIn) {
        // Crossfade into this track is loading or running; finish() owns the swap.
      } else if (alreadyThere) {
        loadedAudioId = trackId;
        loadedToken = state.playToken || null;
        if (state.seekable && !state.buffering) {
          // Follow the authoritative position after a buffering/crossfade handoff.
          try { activeAudio.currentTime = Math.max(0, serverPosition() / 1000); } catch (_) { /* metadata not ready */ }
        }
      } else if (state.buffering) {
        // The new track is still being prepared and the element is not on it yet.
        // Leave the current element alone until it is ready; this avoids a
        // pause/resume hiccup during the crossfade handoff.
      } else {
        const dur = Number.isFinite(activeAudio.duration) ? activeAudio.duration : 0;
        const remaining = dur > 0 ? dur - activeAudio.currentTime : Infinity;
        const nearEnd = remaining <= crossfadeSeconds + 1.5;
        const canFade = crossfadeSeconds > 0 && state.playing && !localPaused
          && activeAudio.hasAttribute('src') && !activeAudio.paused && !state.buffering
          && document.visibilityState === 'visible' && nearEnd
          && crossfadeBlockedId !== playbackId;
        if (canFade) {
          // Preemptive near-end transition; otherwise prefer a clean switch.
          suppressAudioEvents = true;
          switchingTrack = true;
          startCrossfade(track);
          setTimeout(() => { suppressAudioEvents = false; }, 1000);
          setTimeout(() => { switchingTrack = false; }, crossfadeSeconds * 1000 + 1000);
        } else {
          cancelCrossfade();
          suppressAudioEvents = true;
          switchingTrack = true;
          activeAudio.pause();
          if (playbackId) {
            activeAudio.src = `/api/stream/${encodeURIComponent(playbackId)}`;
            activeAudio.load();
            needPositionFix = true;
          }
          loadedAudioId = playbackId;
          loadedToken = playbackId ? state.playToken : null;
          setTimeout(() => { suppressAudioEvents = false; }, 1000);
          setTimeout(() => { if (!activeAudio.paused) switchingTrack = false; }, 4000);
        }
      }
    }
  }

  const cur = audioForCurrent();
  if (radioActive) {
    const live = !radioRestarted && radioCutLoaded === streamCut() && state.playing
      && !state.buffering && state.radioReady && !!state.current;
    if (live && cur.ended) {
      // The server closed the shared stream; reconnect and rejoin live.
      scheduleRadioReconnect(400);
    } else if (live && cur.paused && !localPaused) {
      tryPlay();
    } else if (!live && radioRestarted) {
      // startRadio() already kicked off play() for the fresh connection.
    } else if (!state.playing && !state.buffering && !cur.paused) {
      cur.pause();
    }
  } else if (playbackId && state.playing && cur.paused && !localPaused) {
    console.log('[music] renderPlayer resuming paused track=%s master=%s', state.current?.id, isMaster());
    tryPlay();
  } else if (playbackId && !state.playing && !cur.paused) {
    console.log('[music] renderPlayer pausing audio track=%s master=%s', state.current?.id, isMaster());
    lastPauseAt = Date.now();
    cur.pause();
  }
  if (!state.playing) {
    localPaused = false;
    if (fadeRaf || fadeTrackId) cancelCrossfade();
  }
  if (state.buffering && (fadeRaf || fadeTrackId)) cancelCrossfade();
  updateListenPrompt();
  updateMediaSession();
  renderQueue();
}

function tryPlay(force) {
  if (force) localPaused = false;
  // Don't fight a pause the user just issued (native controls, UI, or page hide).
  if (!force && Date.now() - lastPauseAt < 1500) {
    console.log('[music] tryPlay suppressed: paused %dms ago', Date.now() - lastPauseAt);
    updateListenPrompt();
    return;
  }
  if (!force && listenBlocked && Date.now() - playAttemptAt < 3000) return;
  playAttemptAt = Date.now();
  const el = audioForCurrent();
  if (!el.hasAttribute('src')) return;
  if (radioActive && el.ended) {
    // A finished radio stream needs a fresh connection, not play().
    scheduleRadioReconnect(400);
    return;
  }
  console.log('[music] tryPlay force=%s localPaused=%s master=%s track=%s',
    force, localPaused, isMaster(), state.current?.id);
  const attempt = el.play();
  if (!attempt || typeof attempt.then !== 'function') {
    console.log('[music] tryPlay play() returned no promise (autoplay not supported)');
    updateListenPrompt();
    return;
  }
  attempt.then(() => {
    console.log('[music] tryPlay play() resolved');
    updateListenPrompt();
  }).catch(() => {
    console.log('[music] tryPlay play() rejected (autoplay blocked)');
    updateListenPrompt();
  });
}

function renderQueue() {
  const count = state.queue.length;
  const badge = qs('queue-badge');
  if (badge) {
    badge.textContent = count > 99 ? '99+' : String(count);
    badge.hidden = count === 0;
  }
  const countLabel = qs('queue-count');
  if (countLabel) countLabel.textContent = count === 1 ? '1 song' : `${count} songs`;

  const now = qs('queue-now');
  if (now) {
    if (state.current) {
      now.hidden = false;
      now.replaceChildren(
        el('span', 'Now playing', 'queue-now-label'),
        el('span', state.current.title || 'Untitled', 'queue-now-title'),
      );
    } else {
      now.hidden = true;
      now.replaceChildren();
    }
  }

  const nextUp = qs('next-up');
  if (nextUp) {
    const nextTrack = state.queue[0]?.track;
    nextUp.hidden = !nextTrack;
    nextUp.textContent = nextTrack ? `Next: ${nextTrack.title || 'Untitled'}` : '';
  }

  const signature = state.queue.map(entry => entry.entryId).join(',');
  if (signature === queueSignature) return;
  queueSignature = signature;

  const container = qs('queue');
  const master = isMaster();
  const rows = state.queue.map((entry, index) => {
    const track = entry.track;
    const row = el('div', null, 'item queue-item');
    row.append(el('span', String(index + 1), 'queue-index'));

    const meta = el('div', null, 'meta');
    meta.append(el('div', track.title || 'Untitled', 'title'));
    const duration = Number(track.durationMillis) > 0 ? formatTime(track.durationMillis) : '';
    const detail = [track.artist || '', duration].filter(Boolean).join(' · ');
    if (detail) meta.append(el('div', detail, 'muted small'));
    row.append(meta);

    if (master) {
      const actions = el('div', null, 'queue-actions');
      const move = el('div', null, 'move-group');
      const upBtn = button('↑', () => {
        api('/api/queue/move', { clientId, from: index, to: index - 1 }).catch(error => toast(error.message));
      }, 'small secondary');
      const downBtn = button('↓', () => {
        api('/api/queue/move', { clientId, from: index, to: index + 1 }).catch(error => toast(error.message));
      }, 'small secondary');
      upBtn.disabled = index === 0;
      downBtn.disabled = index >= state.queue.length - 1;
      upBtn.title = 'Move up'; downBtn.title = 'Move down';
      upBtn.setAttribute('aria-label', `Move ${track.title || 'this song'} up in queue`);
      downBtn.setAttribute('aria-label', `Move ${track.title || 'this song'} down in queue`);
      move.append(upBtn, downBtn);

      const playBtn = button('▶', () => {
        api('/api/play-now', { clientId, trackId: track.id }).catch(error => toast(error.message));
      }, 'small secondary');
      playBtn.setAttribute('aria-label', `Play ${track.title || 'this song'} now`);
      playBtn.title = 'Play now';

      const removeBtn = button('×', () => {
        api(`/api/queue/${encodeURIComponent(entry.entryId)}`, { clientId }, 'DELETE')
          .catch(error => toast(error.message));
      }, 'small danger');
      removeBtn.setAttribute('aria-label', `Remove ${track.title || 'this song'} from the queue`);
      removeBtn.title = 'Remove from queue';

      actions.append(move, playBtn, removeBtn);
      row.append(actions);
    }
    return row;
  });
  renderList(container, rows, master
    ? 'Queue is empty. Add songs from the Library tab.'
    : 'Queue is empty.');
}

function renderProgress() {
  const el = audioForCurrent();
  const duration = radioActive
    ? (state.durationMillis || 0)
    : (Number.isFinite(el.duration) && el.duration > 0 ? el.duration * 1000 : state.durationMillis);
  // The radio audio clock is stream time, not track time; the server clock is
  // authoritative for per-track position in both modes.
  const position = radioActive
    ? Math.max(0, Math.min(serverPosition(), duration || serverPosition()))
    : (loadedAudioId && Number.isFinite(el.currentTime) ? el.currentTime * 1000 : serverPosition());
  qs('time-current').textContent = formatTime(position);
  qs('time-total').textContent = formatTime(duration);
  const pct = duration > 0 ? Math.max(0, Math.min(100, (position / duration) * 100)) : 0;
  qs('progress-bar').style.width = `${pct}%`;
  const miniBar = qs('mini-progress-bar');
  if (miniBar) miniBar.style.width = `${pct}%`;

  if ('mediaSession' in navigator && navigator.mediaSession.setPositionState) {
    if (radioActive && duration > 0) {
      try {
        navigator.mediaSession.setPositionState({
          duration: duration / 1000,
          position: Math.min(Math.max(position / 1000, 0), duration / 1000),
          playbackRate: 1,
        });
      } catch (_) { /* some browsers reject while metadata is loading */ }
    } else if (!radioActive && loadedAudioId && Number.isFinite(el.duration) && el.duration > 0) {
      try {
        navigator.mediaSession.setPositionState({
          duration: el.duration,
          position: Math.min(Math.max(el.currentTime, 0), el.duration),
          playbackRate: el.playbackRate || 1,
        });
      } catch (_) { /* some browsers reject while metadata is loading */ }
    }
  }
}

// ---- Forms and buttons ----------------------------------------------------

qs('search-form').addEventListener('submit', event => {
  event.preventDefault();
  const query = qs('search-query').value.trim();
  if (!query) return toast('Enter a song name or link to search.');
  const sourceType = qs('search-source').value;
  withBusy(qs('search-btn'), 'Searching…', async () => {
    const results = await api('/api/search', { clientId, query, sourceType });
    const container = qs('search-results');
    container.replaceChildren(...results.map(track => trackRow(track)));
    if (!results.length) container.append(el('div', 'No results found.', 'empty'));
    qs('search-summary').hidden = false;
    qs('search-count').textContent = results.length === 1 ? '1 result' : `${results.length} results`;
    await loadLibrary();
  }).catch(error => toast(error.message));
});

qs('search-clear').addEventListener('click', () => {
  qs('search-results').replaceChildren();
  qs('search-summary').hidden = true;
  qs('search-query').value = '';
  qs('search-query').focus();
});

qs('upload-form').addEventListener('submit', event => {
  event.preventDefault();
  const input = qs('upload-file');
  const file = input.files && input.files[0];
  if (!file) return toast('Choose an audio file first.');
  const body = new FormData();
  body.append('clientId', clientId);
  body.append('file', file);
  withBusy(qs('upload-btn'), 'Uploading…', async () => {
    const response = await fetch('/api/upload', { method: 'POST', body });
    const text = await response.text();
    if (!response.ok) {
      throw new Error(errorMessage(text, response.statusText || `Upload failed (${response.status}).`));
    }
    let track = null;
    try { track = text ? JSON.parse(text) : null; } catch (_) { /* ignore */ }
    input.value = '';
    await loadLibrary();
    toast(`Uploaded “${track && track.title ? track.title : file.name}”.`);
  }).catch(error => toast(error.message));
});

qs('library-filter').addEventListener('input', () => {
  clearTimeout(libraryFilterTimer);
  libraryFilterTimer = setTimeout(renderLibrary, 150);
});

qs('playlist-form').addEventListener('submit', event => {
  event.preventDefault();
  const name = qs('playlist-name').value.trim();
  if (!name) return;
  withBusy(qs('playlist-create-btn'), 'Creating…', async () => {
    await api('/api/playlists', { clientId, name });
    qs('playlist-name').value = '';
    await loadLibrary();
  }).catch(error => toast(error.message));
});

qs('import-form').addEventListener('submit', event => {
  event.preventDefault();
  const id = qs('import-playlist').value;
  if (!id) return toast('Create a playlist first.');
  const query = qs('import-query').value.trim();
  if (!query) return toast('Enter a playlist link to import.');
  const sourceType = qs('import-source').value;
  withBusy(qs('import-btn'), 'Importing…', async () => {
    await api(`/api/playlists/${id}/import`, { clientId, query, sourceType });
    qs('import-query').value = '';
    await loadLibrary();
  }).catch(error => toast(error.message));
});

qs('skip-btn').addEventListener('click', () => { cancelCrossfade(); api('/api/player/skip', { clientId }).catch(error => toast(error.message)); });
qs('stop-btn').addEventListener('click', async () => {
  if (!await askConfirm('Stop playback and clear the queue?', 'Stop')) return;
  cancelCrossfade();
  api('/api/player/stop', { clientId }).catch(error => toast(error.message));
});
qs('listen-btn').addEventListener('click', () => tryPlay(true));
qs('mini-listen').addEventListener('click', () => tryPlay(true));
qs('mini-open').addEventListener('click', () => showView('player'));

qs('queue-clear').addEventListener('click', async () => {
  if (!await askConfirm('Clear all songs waiting in the queue?', 'Clear')) return;
  withBusy(qs('queue-clear'), 'Clearing…', () =>
    api('/api/queue/clear', { clientId }).catch(error => toast(error.message)));
});

function fillPlaylistTargetSelect() {
  const select = qs('playlist-save-target');
  const previous = select.value;
  select.replaceChildren(el('option', 'Choose a playlist…'));
  select.firstChild.value = '';
  for (const playlist of library.playlists) {
    const option = el('option', playlist.name);
    option.value = playlist.id;
    select.append(option);
  }
  if (previous && library.playlists.some(p => p.id === previous)) select.value = previous;
}

qs('queue-save-playlist').addEventListener('click', () => {
  if (!state.queue.length) return toast('Queue is empty.');
  fillPlaylistTargetSelect();
  qs('playlist-save-name').value = '';
  qs('playlist-save-name').disabled = false;
  qs('playlist-save-target').value = '';
  qs('playlist-save-message').textContent = '';
  qs('playlist-save-dialog').showModal();
  qs('playlist-save-name').focus();
});

qs('playlist-save-target').addEventListener('change', event => {
  const target = event.target.value;
  const name = qs('playlist-save-name');
  name.disabled = !!target;
  if (target) name.value = '';
  qs('playlist-save-message').textContent = '';
});

qs('playlist-save-cancel').addEventListener('click', () => qs('playlist-save-dialog').close());

qs('playlist-save-form').addEventListener('submit', event => {
  event.preventDefault();
  const target = qs('playlist-save-target').value;
  const name = qs('playlist-save-name').value.trim();
  const trackIds = state.queue.map(entry => entry.track.id);
  if (!target && !name) {
    qs('playlist-save-message').textContent = 'Enter a name or choose an existing playlist.';
    return;
  }
  withBusy(qs('playlist-save-confirm'), 'Saving…', async () => {
    try {
      if (target) {
        await api(`/api/playlists/${target}/tracks/bulk`, { clientId, trackIds });
        const playlist = library.playlists.find(p => p.id === target);
        toast(`Added ${trackIds.length} songs to “${playlist ? playlist.name : 'playlist'}”.`);
      } else {
        await api('/api/queue/save-playlist', { clientId, name });
        toast(`Saved ${trackIds.length} songs to “${name}”.`);
      }
      qs('playlist-save-dialog').close();
      await loadLibrary();
    } catch (error) {
      qs('playlist-save-message').textContent = error.message;
    }
  });
});

document.querySelectorAll('.tabbar .tab').forEach(tab => {
  tab.addEventListener('click', () => showView(tab.dataset.view));
});

document.querySelector('.tabbar').addEventListener('keydown', event => {
  const tabs = [...document.querySelectorAll('.tabbar .tab')].filter(t => !t.hidden);
  const index = tabs.indexOf(document.activeElement);
  if (index === -1) return;
  let next;
  if (event.key === 'ArrowRight') next = tabs[(index + 1) % tabs.length];
  else if (event.key === 'ArrowLeft') next = tabs[(index - 1 + tabs.length) % tabs.length];
  else if (event.key === 'Home') next = tabs[0];
  else if (event.key === 'End') next = tabs[tabs.length - 1];
  else return;
  event.preventDefault();
  next.focus();
  showView(next.dataset.view);
});

qs('request-control-btn').addEventListener('click', async () => {
  try { applyControl(await api('/api/session/request', { clientId })); }
  catch (error) { toast(error.message); }
});

qs('sync-minus-1').addEventListener('click', () => setSyncOffset(syncOffsetMs - 1000));
qs('sync-minus').addEventListener('click', () => setSyncOffset(syncOffsetMs - 100));
qs('sync-plus').addEventListener('click', () => setSyncOffset(syncOffsetMs + 100));
qs('sync-plus-1').addEventListener('click', () => setSyncOffset(syncOffsetMs + 1000));
qs('sync-reset').addEventListener('click', () => setSyncOffset(0));
qs('sync-now').addEventListener('click', () => correctPosition(true));
qs('sync-offset-value').textContent = syncOffsetLabel();

const storedVolume = Number(storedOr(VOLUME_KEY, '1'));
userVolume = Number.isFinite(storedVolume) ? Math.min(1, Math.max(0, storedVolume)) : 1;
audio.volume = userVolume;
audioNext.volume = 0;
qs('volume').value = String(userVolume);
qs('volume').addEventListener('input', event => {
  userVolume = Number(event.target.value);
  store(VOLUME_KEY, event.target.value);
  if (fadeRaf) return; // fade loop owns volumes during crossfade
  activeAudio.volume = userVolume;
  fadeAudio.volume = 0;
});

const crossfadeSelect = qs('crossfade');
crossfadeSelect.value = String(crossfadeSeconds);
crossfadeSelect.addEventListener('change', event => {
  crossfadeSeconds = Number(event.target.value) || 0;
  store(CROSSFADE_KEY, String(crossfadeSeconds));
});


qs('key-btn').addEventListener('click', () => {
  qs('device-name').value = deviceName;
  qs('master-key').value = masterKey;
  qs('key-message').textContent = '';
  qs('key-dialog').showModal();
});

qs('key-form').addEventListener('submit', async event => {
  event.preventDefault();
  const key = qs('master-key').value.trim();
  if (!key) { qs('key-message').textContent = 'Enter the owner key.'; return; }
  const saveBtn = qs('key-save');
  await withBusy(saveBtn, 'Checking…', async () => {
    try {
      const result = await api('/api/session/claim', { clientId, key });
      masterKey = key;
      deviceName = qs('device-name').value.trim() || defaultDeviceName();
      store(MASTER_KEY_KEY, masterKey);
      store(DEVICE_KEY, deviceName);
      applyControl(result);
      qs('key-message').textContent = 'You are the master on this device.';
      qs('key-dialog').close();
    } catch (error) {
      qs('key-message').textContent = error.message;
    }
  });
});

qs('key-close').addEventListener('click', () => qs('key-dialog').close());

qs('key-clear').addEventListener('click', () => {
  forget(MASTER_KEY_KEY);
  masterKey = '';
  qs('key-message').textContent = 'Key forgotten on this device.';
});

qs('key-release').addEventListener('click', async () => {
  try {
    applyControl(await api('/api/session/release', { clientId }));
    qs('key-message').textContent = 'Control released.';
  } catch (error) {
    qs('key-message').textContent = error.message;
  }
});

function maybeStartCrossfade() {
  if (radioActive || !isMaster() || fadeRaf || fadeTrackId || !crossfadeSeconds || !state.playing || localPaused) return;
  if (document.visibilityState !== 'visible') return;
  if (!state.queue.length || !state.current || state.buffering || !state.playToken) return;
  const el = audioForCurrent();
  if (!Number.isFinite(el.duration) || el.duration <= 0) return;
  const remaining = el.duration - el.currentTime;
  if (remaining > crossfadeSeconds + 0.5 || remaining < 0.5) return;
  const next = state.queue[0]?.track;
  if (!next || next.id === state.current?.id) return;
  // Only crossfade into tracks the /api/stream endpoint can serve immediately.
  if (next.sourceType !== 'LOCAL' && !next.cachedFileName) return;
  startCrossfade(next);
}

// ---- Audio events ---------------------------------------------------------

function onLoadedMetadata(event) {
  const el = event.target;
  if (el !== activeAudio) return;
  if (radioActive) return; // stream metadata is not the track's duration
  if (state.seekable && state.positionMillis > 1500) {
    try { el.currentTime = serverPosition() / 1000; } catch (_) { /* not ready */ }
  }
  correctPosition(true);
  if (isMaster() && state.current && Number.isFinite(el.duration) && el.duration > 0) {
    const millis = Math.round(el.duration * 1000);
    if (Math.abs(millis - (state.durationMillis || 0)) > 500) {
      api(`/api/tracks/${state.current.id}/duration`, { clientId, durationMillis: millis })
        .catch(console.error);
    }
  }
  renderProgress();
}
audio.addEventListener('loadedmetadata', onLoadedMetadata);
audioNext.addEventListener('loadedmetadata', onLoadedMetadata);

function onCanPlay(event) {
  if (event.target !== activeAudio || radioActive) return;
  if (needPositionFix) { correctPosition(true); needPositionFix = false; }
}
audio.addEventListener('canplay', onCanPlay);
audioNext.addEventListener('canplay', onCanPlay);

function onSeeked(event) {
  if (event.target !== activeAudio || suppressAudioEvents) return;
  if (radioActive) return; // live radio cannot seek; master uses /api/player/seek
  const el = event.target;
  if (isMaster()) {
    if (loadedAudioId && state.playToken) {
      api('/api/player/seek', { clientId, token: state.playToken, positionMillis: Math.round(el.currentTime * 1000) })
        .catch(console.error);
    }
    return;
  }
  // Listeners cannot move the station clock; snap back if they drag the native bar.
  if (state.seekable && loadedAudioId) {
    const target = serverPosition() / 1000;
    if (Math.abs(el.currentTime - target) > 1.5) {
      correctPosition(true);
      toast('Only the master can seek.');
    }
  }
}
audio.addEventListener('seeked', onSeeked);
audioNext.addEventListener('seeked', onSeeked);

function onPlay(event) {
  if (event.target !== activeAudio) return;
  switchingTrack = false;
  if (suppressAudioEvents) {
    console.log('[music] onPlay suppressed (suppressAudioEvents=true) track=%s', state.current?.id);
    return;
  }
  if (radioActive) {
    updateListenPrompt();
    updateMediaSession();
    if (!state.playing) {
      // Master pressed native play after a pause; listeners cannot start the
      // station. Stop the stale live buffer; the server bumps streamCutSeq
      // when it resumes and the client reopens the stream at the live position.
      audioForCurrent().pause();
      if (isMaster()) api('/api/player/play', { clientId }).catch(console.error);
    }
    return;
  }
  console.log('[music] onPlay master=%s state.playing=%s localPaused=%s buffering=%s track=%s',
    isMaster(), state?.playing, localPaused, state?.buffering, state.current?.id);
  if (!isMaster()) {
    // Listener resumed playback locally (native controls / OS media controls).
    if (state && state.playing) {
      localPaused = false;
      correctPosition(true);
    }
    updateListenPrompt();
    updateMediaSession();
    return;
  }
  // The master's native controls are authoritative: if the local audio element
  // just started playing, tell the server to resume regardless of the stale
  // local `state.playing` snapshot (otherwise a native play after a pause is
  // silently dropped and the next renderPlayer poll pauses us again).
  if (state.buffering || loadedAudioId !== state.current?.id) return;
  api('/api/player/play', { clientId }).catch(console.error);
}
function onPause(event) {
  if (event.target !== activeAudio || suppressAudioEvents) return;
  const el = event.target;
  const matchesTrack = audioMatchesTrack();
  const nearEnd = !radioActive && Number.isFinite(el.duration) && el.duration > 0
    && el.currentTime >= el.duration - 0.75;
  const reasons = [];
  if (!isMaster()) reasons.push('listener');
  if (switchingTrack) reasons.push('switchingTrack');
  if (el.ended) reasons.push('ended');
  if (nearEnd) reasons.push('nearEnd');
  if (state.buffering) reasons.push('buffering');
  if (!matchesTrack) reasons.push('trackMismatch');
  if (document.visibilityState !== 'visible') reasons.push('pageHidden');
  console.log('[music] onPause master=%s visibility=%s localPaused=%s playing=%s seekable=%s '
    + 'track=%s currentTime=%.3f duration=%s reasons=%s',
    isMaster(), document.visibilityState, localPaused, state?.playing, state?.seekable,
    state.current?.id, el.currentTime,
    Number.isFinite(el.duration) ? el.duration.toFixed(3) : 'null',
    reasons.length ? reasons.join(',') : 'none');
  if (!isMaster()) {
    // Listeners cannot pause; if the browser paused their media (background,
    // OS media controls), immediately resume so they keep following the station.
    if (state && state.playing && !switchingTrack && !el.ended && !nearEnd
        && !state.buffering && matchesTrack) {
      localPaused = false;
      if (!radioActive) correctPosition(true);
      tryPlay(true);
      if (document.visibilityState !== 'visible') scheduleHiddenResume();
      updateMediaSession();
    }
    return;
  }
  if (!state || !state.playing) {
    console.log('[music] onPause master ignored (not playing or no state)');
    return;
  }
  // Mobile browsers/OS may pause media when backgrounded/locked; pausing the
  // server here would stop the station for everyone. Try to resume this
  // device's audio in the background when the pause was not user-initiated;
  // visibilitychange also resumes if the browser blocked background play.
  if (document.visibilityState !== 'visible') {
    if (state.playing && !localPaused && !switchingTrack && !el.ended && !nearEnd
        && !state.buffering && matchesTrack
        && Date.now() - lastPauseAt >= 1500) {
      console.log('[music] onPause master hidden: scheduling local resume track=%s', state.current?.id);
      scheduleHiddenResume();
    } else {
      console.log('[music] onPause master ignored (page hidden, keeping station playing)');
    }
    return;
  }
  if (switchingTrack || el.ended || nearEnd || state.buffering || !matchesTrack) {
    console.log('[music] onPause master ignored (' + reasons.join(',') + ')');
    return;
  }
  console.log('[music] onPause master pausing station track=%s', state.current?.id);
  lastPauseAt = Date.now();
  api('/api/player/pause', { clientId }).catch(console.error);
}
function onEnded(event) {
  if (event.target !== activeAudio) return;
  if (radioActive) {
    if (tearingDownRadio) return;
    // The stream's planned songs ran out (or server state moved on during the
    // last track); rejoin at the live position instead of reporting an ending.
    console.log('[music] radio stream ended; rejoining at live position');
    scheduleRadioReconnect(400);
    return;
  }
  if (!isMaster() || !state.playToken || suppressAudioEvents) return;
  // A crossfade (loading or fading) owns the transition and reports the offset itself.
  if (fadeTrackId || fadeRaf) return;
  // Only report "finished" for the track whose audio actually ended. If the server
  // already advanced to a new track/token, this ended event belongs to the old one.
  if (!loadedToken || loadedToken !== state.playToken || loadedAudioId !== state.current?.id) return;
  api('/api/player/finished', { clientId, token: loadedToken }).catch(console.error);
}
for (const el of [audio, audioNext]) {
  el.addEventListener('play', onPlay);
  el.addEventListener('pause', onPause);
  el.addEventListener('ended', onEnded);
  el.addEventListener('error', () => {
    if (radioActive && el === activeAudio) {
      if (tearingDownRadio) return;
      // Ignore stale error events from a source that has already been replaced.
      if (!el.error) return;
      // Radio stream failed (server error, network, missing cache file). Fall
      // back to per-track playback for this broadcast cut and retry radio later.
      console.log('[music] radio stream error (%s); falling back to per-track playback', el.error.code);
      radioFailedCut = streamCut();
      radioRetryNotBefore = Date.now() + 15000;
      stopRadio();
      renderPlayer();
      return;
    }
    if (el !== fadeAudio || !fadeTrackId) return;
    // The incoming stream failed to load (missing/evicted file); fall back to
    // a normal switch instead of leaving the crossfade stuck mid-handoff.
    console.log('[music] crossfade load failed for %s; falling back to normal switch', fadeTrackId);
    crossfadeBlockedId = fadeTrackId;
    cancelCrossfade();
    renderPlayer();
  });
}
audio.addEventListener('timeupdate', () => { if (activeAudio === audio) { renderProgress(); maybeStartCrossfade(); } });
audioNext.addEventListener('timeupdate', () => { if (activeAudio === audioNext) { renderProgress(); maybeStartCrossfade(); } });

// ---- Keep-alive / sync ----------------------------------------------------

function scheduleHiddenResume() {
  if (hiddenResumeTimer) return;
  if (Date.now() - lastHiddenResumeAt < 2000) return;
  if (hiddenResumeAttempts >= 4) return;
  hiddenResumeTimer = setTimeout(() => {
    hiddenResumeTimer = null;
    lastHiddenResumeAt = Date.now();
    hiddenResumeAttempts += 1;
    if (document.visibilityState === 'visible') return; // visibilitychange handles it
    if (!state || !state.playing || localPaused || state.buffering) return;
    if (!audioMatchesTrack()) return;
    if (switchingTrack || fadeTrackId || handoff) return;
    const el = audioForCurrent();
    if (el.paused && !el.ended && Date.now() - lastPauseAt >= 1500) {
      console.log('[music] hidden pause: resuming audio track=%s', state.current?.id);
      tryPlay(true);
      updateMediaSession();
    }
  }, 300);
}

async function requestWakeLock() {
  if (!('wakeLock' in navigator) || document.visibilityState !== 'visible') return;
  try {
    wakeLock = await navigator.wakeLock.request('screen');
    wakeLock.addEventListener('release', () => { wakeLock = null; });
  } catch (_) {
    // Wake Lock needs HTTPS or localhost. Audio playback still keeps the tab alive.
  }
}
document.addEventListener('click', requestWakeLock, { once: true });
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible') {
    hiddenResumeAttempts = 0;
    if (hiddenResumeTimer) { clearTimeout(hiddenResumeTimer); hiddenResumeTimer = null; }
    requestWakeLock();
    api('/api/session/ping', { clientId }).catch(() => {});
    refreshLibraryIfChanged();
    // Master tab may have been paused by the browser while backgrounded.
    // Nudge playback back to the server-authoritative state.
    if (isMaster() && state.playing && !state.buffering && state.current && audioMatchesTrack()) {
      const cur = audioForCurrent();
      if (cur.paused && !localPaused && Date.now() - lastPauseAt >= 1500) {
        console.log('[music] visibilitychange master resuming track=%s', state.current.id);
        tryPlay(true);
      } else if (cur.paused && !localPaused) {
        console.log('[music] visibilitychange master resume suppressed: paused %dms ago', Date.now() - lastPauseAt);
      }
    } else if (!isMaster() && state.playing && !localPaused) {
      if (!radioActive) correctPosition(true);
      console.log('[music] visibilitychange listener resuming/correcting track=%s', state.current?.id);
      tryPlay(true);
    }
  } else if (finishCrossfade) {
    // rAF is paused while hidden; complete the fade and the server handoff now.
    console.log('[music] visibilitychange finishing active crossfade');
    finishCrossfade();
  }
});

setInterval(() => {
  api('/api/session/ping', { clientId }).catch(() => {});
  api('/api/state', {}, 'GET').then(next => {
    // Never let a slow poll response overwrite a newer SSE snapshot.
    if ((next.updatedAt || 0) < (state.updatedAt || 0)) return;
    setState(next);
    renderPlayer();
    renderQueue();
  }).catch(() => {});
}, 15000);

setInterval(refreshLibraryIfChanged, 10000);
setInterval(() => refreshDownloadProgress(false), 1500);

setInterval(() => {
  if (!isMaster() && !radioActive && state.playing && state.seekable) correctPosition(false);
}, 3000);

// The master is the source of truth for playback position. Report its actual
// audio clock to the server so the server clock follows it (instead of the two
// drifting apart and the server advancing tracks early). The master's own audio
// is never snapped, so it never skips.
setInterval(() => {
  if (radioActive) return; // the server clock drives radio; never report stream time
  if (!isMaster() || !state.playing || !state.seekable || !loadedAudioId || !state.playToken) return;
  if (fadeTrackId || switchingTrack || handoff) return;
  // Only report for the audio that matches the server's current track/token.
  if (!loadedToken || loadedToken !== state.playToken || loadedAudioId !== state.current?.id) return;
  const el = audioForCurrent();
  if (!el || !Number.isFinite(el.currentTime)) return;
  api('/api/player/report', { clientId, token: loadedToken, positionMillis: Math.round(el.currentTime * 1000) })
    .catch(() => {});
}, 1500);


const stream = new EventSource(`/api/events?clientId=${encodeURIComponent(clientId)}`);
stream.addEventListener('state', event => {
  const previousPosition = state.positionMillis || 0;
  const previousUpdatedAt = state.updatedAt || Date.now();
  const next = JSON.parse(event.data);
  // Never let an older snapshot (e.g. from a reconnect race) overwrite a newer one.
  if (next.updatedAt && state.updatedAt && next.updatedAt < state.updatedAt) return;
  setState(next);
  // Only a real server-side seek should force listeners to jump; normal clock
  // progress between two snapshots is not a jump.
  const expected = previousPosition + Math.max(0, (next.updatedAt || Date.now()) - previousUpdatedAt);
  const jumped = Math.abs((next.positionMillis || 0) - expected) > 3000;
  renderPlayer();
  renderQueue();
  renderProgress();
  // Master seeked: pull listeners to the new spot right away.
  if (jumped) { cancelCrossfade(); if (!isMaster()) correctPosition(true); }
});
stream.addEventListener('position', event => {
  const p = JSON.parse(event.data);
  // Ignore stale position events from a previous track/token or an older
  // timeline snapshot (e.g. a tick published just before a seek/skip).
  if (p.playToken && state.playToken && p.playToken !== state.playToken) return;
  if (p.currentId && state.current && p.currentId !== state.current.id) return;
  if (typeof p.updatedAt === 'number' && p.updatedAt < (state.updatedAt || 0)) return;
  if (typeof p.timelineSeq === 'number' && p.timelineSeq < (state.timelineSeq || 0)) return;
  const previousPosition = state.positionMillis || 0;
  const previousUpdatedAt = state.updatedAt || Date.now();
  state.playing = !!p.playing;
  state.buffering = !!p.buffering;
  state.seekable = !!p.seekable;
  if (typeof p.radioReady === 'boolean') state.radioReady = p.radioReady;
  if (typeof p.positionMillis === 'number') state.positionMillis = p.positionMillis;
  state.durationMillis = p.durationMillis || state.durationMillis || 0;
  state.updatedAt = p.updatedAt || Date.now();
  if (typeof p.timelineSeq === 'number') state.timelineSeq = p.timelineSeq;
  if (typeof p.streamCutSeq === 'number') state.streamCutSeq = p.streamCutSeq;
  if (typeof p.trackStartAtServerMs === 'number') state.trackStartAtServerMs = p.trackStartAtServerMs;
  if (typeof p.switchAtServerMs === 'number') state.switchAtServerMs = p.switchAtServerMs;
  if ('switchToTrackId' in p) state.switchToTrackId = p.switchToTrackId || null;
  stateReceivedAt = performance.now(); // critical: serverPosition() uses this baseline
  const jumped = Math.abs((state.positionMillis || 0) - (previousPosition + Math.max(0, state.updatedAt - previousUpdatedAt))) > 3000;
  renderProgress();
  if (jumped) { cancelCrossfade(); if (!isMaster()) correctPosition(true); }
});
stream.addEventListener('control', event => applyControl(JSON.parse(event.data)));
stream.addEventListener('open', () => setConnected(true));
stream.addEventListener('error', () => setConnected(false));

showView('player');
setupMediaSession();
register().catch(console.error);
