function el(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined && text !== null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function token() {
  return document.getElementById('admin-token').value.trim();
}

async function request(path, options = {}) {
  const response = await fetch(path, {
    ...options,
    headers: { 'X-Admin-Token': token(), ...(options.headers || {}) }
  });
  if (!response.ok) throw new Error(await response.text());
  const text = await response.text();
  return text ? JSON.parse(text) : null;
}

async function loadCache() {
  const container = document.getElementById('cache');
  container.replaceChildren();
  try {
    const tracks = await request('/api/admin/cache');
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
      if (track.cacheStatus === 'LINKED') {
        const unlink = el('button', 'Unlink', 'small secondary');
        unlink.addEventListener('click', async () => {
          await request(`/api/admin/cache/${track.id}/unlink`, { method: 'POST' });
          await loadCache();
        });
        actions.append(unlink);
      } else {
        const retry = el('button', 'Retry', 'small secondary');
        retry.addEventListener('click', async () => {
          await request(`/api/admin/cache/${track.id}/retry`, { method: 'POST' });
          await loadCache();
        });
        const remove = el('button', 'Delete', 'small danger');
        remove.addEventListener('click', async () => {
          if (!confirm(`Delete cached file for "${track.title}"?`)) return;
          await request(`/api/admin/cache/${track.id}`, { method: 'DELETE' });
          await loadCache();
        });
        actions.append(retry, remove);
      }
      row.append(actions);
      container.append(row);
    }
  } catch (error) {
    container.append(el('div', error.message, 'empty'));
  }
}

document.getElementById('load-btn').addEventListener('click', loadCache);
