/*
 * Hue scenes card for small screens (Echo Show 5, 960x480).
 * In compact mode the app tiles are replaced by: room chips, then that room's scenes plus "Off".
 * Uses the bridge pairing from app.js (`hue`, `fetchJson`, `store`, `toast`).
 */
const SCENES = {
  favorites: ['Bright', 'Read', 'Relax', 'Concentrate', 'Dimmed', 'Nightlight'],
  // Per-room swaps (by Hue room name): hide the first scene and show the second in its place.
  swaps: { Office: { Relax: 'Arctic aurora' } },
  refreshMs: 5 * 60 * 1000,
};
let sceneList = [];

function isCompact() { return window.innerHeight <= 560; }
let indoorHome = null;
function applyCompact() {
  const c = isCompact();
  document.body.classList.toggle('compact', c);
  // Room temperatures: in the weather card normally, on the bottom row in compact mode.
  const el = $('#indoor');
  if (!el) return;
  if (!indoorHome) indoorHome = { parent: el.parentNode, next: el.nextSibling };
  const target = c ? $('#home > .bottom') : indoorHome.parent;
  if (el.parentNode !== target) target.insertBefore(el, c ? target.firstChild : indoorHome.next);
}

function sceneRank(name, swap) {
  const fav = Object.keys(swap || {}).find((k) => swap[k] === name);   // a swapped-in scene takes its slot
  const i = SCENES.favorites.indexOf(fav || name);
  return i < 0 ? SCENES.favorites.length : i;
}

async function refreshScenes() {
  if (!isCompact() || !hue.user) { renderScenes(); return; }
  try {
    const s = await fetchJson(hue.base() + '/scenes', {}, 6000);
    sceneList = Object.keys(s).filter((id) => s[id].type === 'GroupScene' && !s[id].recycle)
      .map((id) => ({ id, name: s[id].name, group: s[id].group }));
    if (!Object.keys(hue.rooms).length) await refreshRooms();
  } catch (e) { /* keep the last list */ }
  renderScenes();
}

function sceneRooms() {
  return Object.keys(hue.rooms).filter((id) => hue.rooms[id].type === 'Room')
    .sort((a, b) => hue.rooms[a].name.localeCompare(hue.rooms[b].name));
}

function renderScenes() {
  const el = $('#scenes');
  if (!el) return;
  if (!hue.user) {
    el.innerHTML = '<div class="scenes-empty">Connect your Hue bridge in ⚙ Settings to use scenes.</div>';
    return;
  }
  const rooms = sceneRooms();
  if (!rooms.length) { el.innerHTML = '<div class="scenes-empty muted">Loading Hue rooms…</div>'; return; }
  let room = store.get('scenes.room', '');
  if (!rooms.includes(room)) room = rooms[0];
  const g = hue.rooms[room];
  const on = g.state && g.state.any_on;
  const swap = SCENES.swaps[g.name] || {};
  const list = sceneList.filter((s) => s.group === room && !swap[s.name])
    .sort((a, b) => sceneRank(a.name, swap) - sceneRank(b.name, swap) || a.name.localeCompare(b.name));
  const esc = (t) => String(t).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
  el.innerHTML =
    `<div class="scene-rooms">${rooms.map((id) =>
      `<button class="scene-room${id === room ? ' sel' : ''}" data-scene-room="${id}">${esc(hue.rooms[id].name)}</button>`).join('')}</div>`
    + `<div class="scene-list">`
    + `<button class="scene off${on ? '' : ' sel'}" data-scene-off="${room}">Off</button>`
    + (list.length ? list.map((s) => `<button class="scene" data-scene="${s.id}" data-group="${room}">${esc(s.name)}</button>`).join('')
      : '<span class="muted small">No scenes in this room.</span>')
    + `</div>`;
}

async function recallScene(group, body, label) {
  try {
    await fetchJson(`${hue.base()}/groups/${group}/action`, { method: 'PUT', body: JSON.stringify(body) }, 5000);
    toast(label, 1500);
  } catch (e) {
    toast('Could not reach the Hue bridge');
  }
  setTimeout(() => refreshRooms().then(renderScenes), 700);
}

document.addEventListener('click', (e) => {
  const r = e.target.closest('[data-scene-room]');
  if (r) { store.set('scenes.room', r.dataset.sceneRoom); renderScenes(); return; }
  const off = e.target.closest('[data-scene-off]');
  if (off) { recallScene(off.dataset.sceneOff, { on: false }, hue.rooms[off.dataset.sceneOff].name + ' off'); return; }
  const s = e.target.closest('[data-scene]');
  if (s) {
    e.target.closest('.scene-list').querySelectorAll('.scene').forEach((b) => b.classList.toggle('sel', b === s));
    recallScene(s.dataset.group, { scene: s.dataset.scene }, s.textContent);
  }
});

window.addEventListener('resize', () => { applyCompact(); refreshScenes(); });
applyCompact();
refreshScenes();
setInterval(refreshScenes, SCENES.refreshMs);
