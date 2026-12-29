'use strict';
(function () {
  const $ = id => document.getElementById(id);
  const info = JSON.parse(LP.info());
  const base = `${info.db}/users/${info.uid}`;
  const DEFAULTS = { guard: false, guardAuto: false, guardFrom: '22:00', guardTo: '07:00', speedLimit: 0,
    lowBattery: 20, powerAlert: true, offlineMins: 20, keepDays: 60, zones: {} };

  let live = null, config = { ...DEFAULTS }, alerts = {}, page = 'map', configLoaded = false;
  let follow = true, day = startOfDay(Date.now()), editing = null;

  // ---- Firebase ----
  // Values from the database are only ever written with textContent, never as HTML.

  async function call(method, path, body, query = '') {
    for (let attempt = 0; ; attempt++) {
      const token = LP.token(attempt > 0);
      if (!token) throw new Error('No connection');
      const r = await fetch(`${base}/${path}.json?auth=${encodeURIComponent(token)}${query}`,
        { method, body: body === undefined ? undefined : JSON.stringify(body) });
      if (r.status === 401 && attempt === 0) continue;
      if (!r.ok) throw new Error(`Firebase error ${r.status}`);
      return r.json();
    }
  }

  const streams = {};
  function follow_(path, query, apply) {
    let es = null, timer = 0, renew = 0, data = null, dead = false;
    function put(at, value, merge) {
      const keys = at.split('/').filter(Boolean);
      if (!keys.length) {
        data = merge ? { ...(data || {}), ...value } : value;
      } else {
        if (data === null || typeof data !== 'object') data = {};
        let o = data;
        for (const k of keys.slice(0, -1)) o = (o[k] = o[k] && typeof o[k] === 'object' ? o[k] : {});
        const k = keys[keys.length - 1];
        if (merge) o[k] = { ...(o[k] || {}), ...value };
        else if (value === null) delete o[k];
        else o[k] = value;
      }
      if (data) for (const k of Object.keys(data)) if (data[k] === null) delete data[k];
      apply(data);
    }
    function open(force) {
      clearTimeout(timer); clearTimeout(renew);
      if (es) es.close();
      if (dead) return;
      const token = LP.token(!!force);
      if (!token) { offline(true); timer = setTimeout(open, 5000); return; }
      es = new EventSource(`${base}/${path}.json?auth=${encodeURIComponent(token)}${query}`);
      es.addEventListener('put', e => { offline(false); const m = JSON.parse(e.data); put(m.path, m.data, false); });
      es.addEventListener('patch', e => { offline(false); const m = JSON.parse(e.data); put(m.path, m.data, true); });
      es.addEventListener('auth_revoked', () => open(true));
      es.onerror = () => { offline(true); es.close(); clearTimeout(timer); timer = setTimeout(open, 5000); };
      renew = setTimeout(open, 45 * 60000);
    }
    open();
    return () => { dead = true; clearTimeout(timer); clearTimeout(renew); if (es) es.close(); };
  }

  let bannerTimer = 0, isOffline = false;
  function offline(yes) {
    if (yes === isOffline) return;
    isOffline = yes;
    if (yes) say('No connection. Showing the last known position.', 0);
    else $('banner').hidden = true;
  }
  function say(text, ms = 3500) {
    clearTimeout(bannerTimer);
    $('banner').textContent = text;
    $('banner').hidden = false;
    if (ms) bannerTimer = setTimeout(() => { $('banner').hidden = true; }, ms);
  }

  // ---- map ----

  const map = L.map('map', { zoomControl: false, attributionControl: false }).setView([54.5, -3.2], 5);
  L.control.attribution({ position: 'topright', prefix: false }).addTo(map);
  L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',
    { maxZoom: 19, attribution: '© <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>' }).addTo(map);
  const car = L.marker([0, 0], { interactive: false, icon: L.divIcon({ className: '', iconSize: [26, 26], html: '<div class="car"></div>' }) });
  const blur = L.circle([0, 0], { radius: 0, color: '#1d2433', weight: 1, fillOpacity: 0.08, interactive: false });
  const zoneLayer = L.layerGroup().addTo(map);
  const tripLayer = L.layerGroup();
  const draft = L.circle([0, 0], { radius: 200, color: '#c4202e', weight: 3, fillOpacity: 0.12, interactive: false });
  map.on('dragstart', () => { follow = false; });

  /** The panel covers the bottom of the map, so "centre" means the middle of what's left. */
  function visibleOffset() {
    const s = $('p-' + page);
    return s && !s.classList.contains('tall') ? s.offsetHeight / 2 : 0;
  }
  function look(lat, lng, zoom = map.getZoom()) {
    const p = map.project([lat, lng], zoom).add([0, visibleOffset()]);
    map.setView(map.unproject(p, zoom), zoom, { animate: false });
  }
  const aimPoint = () => map.containerPointToLatLng(map.getSize().divideBy(2).subtract([0, visibleOffset()]));

  let placed = false;
  function drawLive() {
    if (!live) {
      $('state').textContent = 'Nothing yet';
      $('since').textContent = 'Start tracking on the phone in your vehicle.';
      return;
    }
    const quiet = Date.now() - (live.seen || 0), limit = (config.offlineMins || 20) * 60000;
    const lost = quiet > limit;
    $('state').textContent = lost ? 'Gone quiet' : live.t ? (live.moving ? 'Moving' : 'Parked') : 'Waiting for GPS';
    $('since').textContent = lost ? `Last heard ${ago(live.seen)}` : live.since ? `Since ${when(live.since)}` : '';
    $('mphBox').hidden = !live.moving || lost;
    $('mph').textContent = Math.round((live.s || 0) * 2.23694);
    const bits = [];
    if (live.t) bits.push(`Position ${ago(live.t)}, within ${live.acc} m`);
    if (live.batt >= 0) bits.push(`Battery ${live.batt}%, ${live.chg ? 'charging' : 'not charging'}`);
    if (live.gpsOn === false) bits.push('GPS is switched off on the tracker');
    $('facts').textContent = bits.join('. ') + (bits.length ? '.' : '');
    if (live.a !== undefined) {
      const at = [live.a, live.o];
      car.setLatLng(at); blur.setLatLng(at).setRadius(live.acc > 30 ? live.acc : 0);
      if (page !== 'trips') { car.addTo(map); blur.addTo(map); }
      const el = car.getElement();
      if (el) el.firstChild.classList.toggle('parked', !live.moving);
      if (page === 'map' && follow) { look(live.a, live.o, placed ? map.getZoom() : 16); placed = true; }
    }
  }

  function guardActive() {
    if (config.guard) return true;
    if (!config.guardAuto || config.guardFrom === config.guardTo) return false;
    const d = new Date(), now = `${pad(d.getHours())}:${pad(d.getMinutes())}`;
    return config.guardFrom < config.guardTo ? now >= config.guardFrom && now < config.guardTo
      : now >= config.guardFrom || now < config.guardTo;
  }
  function drawGuard() {
    const g = $('guard');
    g.setAttribute('aria-pressed', !!config.guard);
    g.textContent = config.guard ? 'Guard is on' : 'Turn guard on';
    g.disabled = !configLoaded;
    $('guardNote').textContent = config.guard ? "You'll get an alert if it moves. Tap to turn off."
      : guardActive() ? `On automatically until ${config.guardTo}.`
      : config.guardAuto ? `Comes on automatically at ${config.guardFrom}.`
      : 'Turn on to get an alert if it moves.';
  }
  $('guard').onclick = async () => {
    const on = !config.guard;
    try {
      await call('PATCH', 'config', { guard: on });
      say(on ? 'Guard on. The tracker picks this up within a minute or so.' : 'Guard off.');
    } catch (e) { say(`Couldn't change guard. ${e.message}.`); }
  };
  $('go').onclick = () => live && live.a !== undefined ? LP.directions(live.a, live.o) : say('No position yet.');
  $('centre').onclick = () => { follow = true; if (live && live.a !== undefined) look(live.a, live.o, Math.max(16, map.getZoom())); };

  // ---- trips ----

  function startOfDay(t) { const d = new Date(t); d.setHours(0, 0, 0, 0); return d.getTime(); }
  function shiftDay(t, n) { const d = new Date(t); d.setDate(d.getDate() + n); return d.getTime(); }
  const utcDay = t => new Date(t).toISOString().slice(0, 10);

  /** A gap of more than 5 minutes between points separates two trips. */
  function split(points) {
    const out = [];
    let cur = null;
    for (const p of points) {
      if (!cur || p.t - cur[cur.length - 1].t > 5 * 60000) out.push(cur = []);
      cur.push(p);
    }
    return out.map(ps => {
      let metres = 0, top = 0;
      ps.forEach((p, i) => { if (i) metres += map.distance([ps[i - 1].a, ps[i - 1].o], [p.a, p.o]); top = Math.max(top, p.s || 0); });
      return { ps, miles: metres / 1609.344, top: Math.round(top * 2.23694), from: ps[0].t, to: ps[ps.length - 1].t };
    }).filter(t => t.miles > 0.06);
  }

  let dayRequest = 0;
  async function loadDay() {
    const mine = ++dayRequest;
    const end = shiftDay(day, 1);
    $('day').textContent = day === startOfDay(Date.now()) ? 'Today'
      : new Date(day).toLocaleDateString(undefined, { weekday: 'short', day: 'numeric', month: 'short' });
    $('next').disabled = end > Date.now();
    tripLayer.clearLayers();
    const box = $('trips');
    box.textContent = 'Loading…';
    try {
      const days = [...new Set([utcDay(day), utcDay(end - 1)])];
      const parts = await Promise.all(days.map(d => call('GET', `points/${d}`)));
      if (mine !== dayRequest) return;
      const points = [];
      for (const part of parts) for (const k in part || {}) {
        const t = +k;
        if (t >= day && t < end) points.push({ t, ...part[k] });
      }
      points.sort((x, y) => x.t - y.t);
      const trips = split(points);
      box.textContent = '';
      if (!trips.length) { box.append(el('p', 'empty', 'No trips on this day.')); return; }
      trips.slice().reverse().forEach((t, i) => {
        const b = el('button', 'item');
        b.append(el('b', '', `${clock(t.from)} to ${clock(t.to)}`),
          el('span', '', `${t.miles.toFixed(1)} miles, ${length(t.to - t.from)}, top speed ${t.top} mph`));
        b.onclick = () => showTrip(t, b);
        box.append(b);
        if (!i) showTrip(t, b);
      });
    } catch (e) {
      if (mine === dayRequest) box.textContent = `Couldn't load trips. ${e.message}.`;
    }
  }
  function showTrip(t, button) {
    for (const b of $('trips').children) b.removeAttribute('aria-current');
    button.setAttribute('aria-current', 'true');
    tripLayer.clearLayers();
    const line = L.polyline(t.ps.map(p => [p.a, p.o]), { color: '#c4202e', weight: 5 });
    const a = t.ps[0], z = t.ps[t.ps.length - 1];
    tripLayer.addLayer(line)
      .addLayer(L.circleMarker([a.a, a.o], { radius: 7, color: '#1d2433', fillColor: '#fff', fillOpacity: 1, weight: 3 }))
      .addLayer(L.circleMarker([z.a, z.o], { radius: 7, color: '#1d2433', fillColor: '#1d2433', fillOpacity: 1, weight: 3 }));
    map.fitBounds(line.getBounds(), { paddingTopLeft: [30, 30], paddingBottomRight: [30, visibleOffset() * 2 + 30], maxZoom: 17, animate: false });
  }
  $('prev').onclick = () => { day = shiftDay(day, -1); loadDay(); };
  $('next').onclick = () => { day = shiftDay(day, 1); loadDay(); };

  // ---- zones ----

  // The slider is stretched so small zones are as easy to set as large ones: 100 m to 20 km.
  const sizeOf = v => { const m = 100 * Math.pow(200, v / 100); return m < 1000 ? Math.round(m / 10) * 10 : Math.round(m / 100) * 100; };
  const sliderOf = m => Math.log(m / 100) / Math.log(200) * 100;
  const size = m => m < 1000 ? `${m} m` : `${(m / 1000).toFixed(1)} km`;

  function drawZones() {
    zoneLayer.clearLayers();
    const box = $('zones');
    box.textContent = '';
    const ids = Object.keys(config.zones || {});
    if (!ids.length) box.append(el('p', 'empty', 'No zones yet. Add one to get an alert when your vehicle leaves or arrives.'));
    for (const id of ids) {
      const z = config.zones[id];
      if (id !== editing) zoneLayer.addLayer(L.circle([z.a, z.o], { radius: z.r, color: '#1d2433', weight: 2, fillOpacity: 0.07, interactive: false }));
      const b = el('button', 'item');
      const on = [z.exit && 'leaves', z.enter && 'arrives'].filter(Boolean).join(' or ');
      b.append(el('b', '', z.name), el('span', '', `${size(z.r)} around the centre. ${on ? `Alerts when it ${on}.` : 'Alerts are off.'}`));
      b.onclick = () => editZone(id);
      box.append(b);
    }
  }
  function drawDraft() {
    const r = sizeOf(+$('zR').value);
    $('zSize').textContent = size(r);
    if (editing) draft.setLatLng(aimPoint()).setRadius(r);
  }
  function editZone(id) {
    const z = config.zones && config.zones[id];
    editing = id || 'z' + Date.now().toString(36);
    $('zName').value = z ? z.name : '';
    $('zR').value = sliderOf(z ? z.r : 300);
    $('zExit').checked = z ? !!z.exit : true;
    $('zEnter').checked = z ? !!z.enter : false;
    $('zDelete').hidden = !z;
    $('zoneList').hidden = true; $('zoneEdit').hidden = false;
    $('aim').style.setProperty('--aim', `${map.getSize().y / 2 - visibleOffset()}px`);
    $('aim').hidden = false;
    const at = z ? [z.a, z.o] : live && live.a !== undefined ? [live.a, live.o] : null;
    if (at) look(at[0], at[1], Math.min(16, Math.round(15 - Math.log2((z ? z.r : 300) / 400))));
    draft.addTo(map);
    drawZones(); drawDraft();
  }
  function endEdit() {
    editing = null;
    $('zoneList').hidden = false; $('zoneEdit').hidden = true; $('aim').hidden = true;
    draft.remove();
    drawZones();
  }
  map.on('move', drawDraft);
  $('zR').oninput = drawDraft;
  $('addZone').onclick = () => editZone(null);
  $('zCancel').onclick = endEdit;
  $('zoneEdit').onsubmit = async e => {
    e.preventDefault();
    const c = aimPoint();
    const z = { name: $('zName').value.trim() || 'My zone', a: +c.lat.toFixed(6), o: +c.lng.toFixed(6),
      r: sizeOf(+$('zR').value), exit: $('zExit').checked, enter: $('zEnter').checked };
    try { await call('PUT', `config/zones/${editing}`, z); endEdit(); say(`${z.name} saved.`); }
    catch (x) { say(`Couldn't save the zone. ${x.message}.`); }
  };
  let sure = 0;
  $('zDelete').onclick = async () => {
    if (Date.now() - sure > 4000) { sure = Date.now(); say('Tap Delete again to remove this zone.'); return; }
    try { await call('DELETE', `config/zones/${editing}`); endEdit(); say('Zone deleted.'); }
    catch (x) { say(`Couldn't delete the zone. ${x.message}.`); }
  };

  // ---- alerts ----

  function drawAlerts() {
    const box = $('alerts');
    box.textContent = '';
    const list = Object.values(alerts || {}).sort((x, y) => y.t - x.t);
    if (!list.length) box.append(el('p', 'empty', 'No alerts yet.'));
    for (const a of list) {
      const b = el('button', 'item');
      b.append(el('b', '', a.text), el('span', '', when(a.t)));
      b.onclick = () => {
        if (a.a === undefined) return say('No position was recorded for this alert.');
        follow = false; go('map');
        look(a.a, a.o, 16);
        L.popup({ closeButton: false }).setLatLng([a.a, a.o]).setContent(el('div', '', `${a.text}, ${when(a.t)}`)).openOn(map);
      };
      box.append(b);
    }
  }

  // ---- settings ----

  function fillSettings() {
    $('sAuto').checked = !!config.guardAuto; $('sFrom').value = config.guardFrom; $('sTo').value = config.guardTo;
    $('sSpeed').value = config.speedLimit; $('sBatt').value = config.lowBattery; $('sPower').checked = !!config.powerAlert;
    $('sOff').value = config.offlineMins; $('sKeep').value = config.keepDays;
    $('who').textContent = `Signed in as ${info.email}`;
    $('bg').hidden = JSON.parse(LP.info()).battery;
  }
  const num = (id, lo, hi, d) => { const v = parseInt($(id).value, 10); return isNaN(v) ? d : Math.min(hi, Math.max(lo, v)); };
  $('save').onclick = async () => {
    let off = num('sOff', 0, 1440, 20);
    if (off > 0 && off < 10) off = 10; // it only checks in every 5 minutes when parked
    try {
      await call('PATCH', 'config', { guardAuto: $('sAuto').checked, guardFrom: $('sFrom').value || '22:00', guardTo: $('sTo').value || '07:00',
        speedLimit: num('sSpeed', 0, 200, 0), lowBattery: num('sBatt', 0, 90, 20), powerAlert: $('sPower').checked,
        offlineMins: off, keepDays: num('sKeep', 1, 730, 60) });
      $('sOff').value = off;
      say('Settings saved.');
    } catch (e) { say(`Couldn't save. ${e.message}.`); }
  };
  $('bg').onclick = () => LP.allowBackground();
  $('role').onclick = () => LP.changeRole();
  $('out').onclick = () => LP.signOut();

  // ---- pages ----

  function go(p) {
    if (editing) endEdit();
    page = p;
    map.closePopup();
    for (const b of document.querySelectorAll('nav button')) b.dataset.p === p ? b.setAttribute('aria-current', 'page') : b.removeAttribute('aria-current');
    for (const s of document.querySelectorAll('section')) s.hidden = s.id !== 'p-' + p;
    if (p === 'trips') { car.remove(); blur.remove(); tripLayer.addTo(map); loadDay(); } else tripLayer.remove();
    if (p === 'settings') fillSettings();
    drawLive();
  }
  for (const b of document.querySelectorAll('nav button')) b.onclick = () => { if (b.dataset.p === 'map') follow = true; go(b.dataset.p); };
  window.lpBack = () => { if (editing) { endEdit(); return true; } if (page !== 'map') { follow = true; go('map'); return true; } return false; };

  // ---- words ----

  const pad = n => String(n).padStart(2, '0');
  function el(tag, cls, text) { const e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined) e.textContent = text; return e; }
  function clock(t) { const d = new Date(t); return `${pad(d.getHours())}:${pad(d.getMinutes())}`; }
  function when(t) {
    const d = startOfDay(t), today = startOfDay(Date.now());
    if (d === today) return clock(t);
    if (d === shiftDay(today, -1)) return `yesterday ${clock(t)}`;
    return `${new Date(t).toLocaleDateString(undefined, { day: 'numeric', month: 'short' })} ${clock(t)}`;
  }
  function ago(t) {
    const m = Math.floor((Date.now() - t) / 60000);
    return m < 1 ? 'just now' : m < 60 ? `${m} min ago` : m < 1440 ? `${Math.floor(m / 60)} h ago` : when(t);
  }
  function length(ms) { const m = Math.max(1, Math.round(ms / 60000)); return m < 60 ? `${m} min` : `${Math.floor(m / 60)} h ${m % 60} min`; }

  // ---- start, and stop using data while hidden ----

  function start() {
    if (streams.live) return;
    streams.live = follow_('live', '', d => { live = d; drawLive(); });
    streams.config = follow_('config', '', d => {
      config = { ...DEFAULTS, ...(d || {}) }; configLoaded = true;
      drawGuard(); drawZones(); drawLive();
    });
    streams.alerts = follow_('alerts', '&orderBy=%22%24key%22&limitToLast=100', d => { alerts = d || {}; drawAlerts(); });
  }
  function stop() { for (const k in streams) { streams[k](); delete streams[k]; } }
  window.lpPause = stop;
  window.lpResume = () => { start(); if (page === 'settings') fillSettings(); if (page === 'trips') loadDay(); };
  setInterval(() => { drawLive(); drawGuard(); }, 30000);
  drawGuard(); drawZones(); drawAlerts();
  start();
})();
