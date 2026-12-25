function el(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined && text !== null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

const TOKEN_KEY = 'musicweb-admin-token';
const tokenInput = document.getElementById('admin-token');
const statusNode = document.getElementById('admin-status');
const loadBtn = document.getElementById('load-btn');

function token() {
  return tokenInput.value.trim();
}

function setStatus(message, isError) {
  if (!statusNode) return;
  statusNode.textContent = message || '';
  statusNode.hidden = !message;
  statusNode.classList.toggle('failed', !!isError);
}

function errorMessage(text, fallback) {
  if (!text) return fallback;
  try {
    const data = JSON.parse(text);
    if (data && typeof data.error === 'string' && data.error) return data.error;
  } catch (_) { /* plain text error */ }
  return text.length > 300 ? fallback : text;
}

async function request(path, options = {}) {
  const response = await fetch(path, {
    ...options,
    headers: { 'X-Admin-Token': token(), ...(options.headers || {}) }
  });
  const text = await response.text();
  if (!response.ok) {
    throw new Error(errorMessage(text, response.statusText || `Request failed (${response.status}).`));
  }
  return text ? JSON.parse(text) : null;
}

async function withBusy(node, busyLabel, task) {
  if (!node || node.disabled) return;
  const original = node.textContent;
  node.disabled = true;
  node.textContent = busyLabel;
  try {
    await task();
  } catch (error) {
    setStatus(error.message, true);
  } finally {
    node.disabled = false;
    node.textContent = original;
  }
}

async function loadCache() {
  const container = document.getElementById('cache');
  await withBusy(loadBtn, 'Loading…', async () => {
    setStatus('', false);
    const tracks = await request('/api/admin/cache');
    renderCache(container, tracks);
  });
}

function renderCache(container, tracks) {
  container.replaceChildren();
  if (!tracks.length) {
    container.append(el('div', 'No downloaded songs.', 'empty'));
    return;
  }
  for (const track of tracks) {
    const row = el('div', null, 'item');
    const meta = el('div', null, 'meta');
    meta.append(el('div', track.title, 'title'));
    meta.append(el('div', `${track.sourceType} · ${track.playCount} plays · ${track.cacheStatus}`, 'muted small'));
    row.append(meta);

    const actions = el('div', null, 'row');
    const action = (label, busyLabel, className, run) => {
      const btn = el('button', label, className);
      btn.type = 'button';
      btn.addEventListener('click', () => withBusy(btn, busyLabel, async () => {
        await run();
        await loadCache();
      }));
      return btn;
    };
    if (track.cacheStatus === 'LINKED') {
      actions.append(action('Unlink', 'Unlinking…', 'small secondary',
        () => request(`/api/admin/cache/${track.id}/unlink`, { method: 'POST' })));
    } else {
      actions.append(action('Retry', 'Retrying…', 'small secondary',
        () => request(`/api/admin/cache/${track.id}/retry`, { method: 'POST' })));
      actions.append(action('Delete', 'Deleting…', 'small danger', async () => {
        if (!confirm(`Delete cached file for "${track.title}"?`)) return;
        await request(`/api/admin/cache/${track.id}`, { method: 'DELETE' });
      }));
    }
    row.append(actions);
    container.append(row);
  }
}

try { tokenInput.value = sessionStorage.getItem(TOKEN_KEY) || ''; } catch (_) { /* private mode */ }
tokenInput.addEventListener('input', () => {
  try { sessionStorage.setItem(TOKEN_KEY, token()); } catch (_) { /* private mode */ }
});
tokenInput.addEventListener('keydown', event => {
  if (event.key === 'Enter') loadCache();
});
loadBtn.addEventListener('click', loadCache);
if (token()) loadCache();
