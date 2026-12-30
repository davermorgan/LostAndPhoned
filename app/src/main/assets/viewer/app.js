'use strict';
(function () {
  const $ = id => document.getElementById(id);
  const info = JSON.parse(LP.info());
  const KINDS = {
    move: 'it moves while guard is on', exit: 'it leaves a zone', enter: 'it arrives in a zone', speed: 'it goes over the speed alert',
    battery: 'the tracker battery is low', power: 'the tracker loses power', quiet: 'the tracker goes quiet or comes back',
    guard: 'someone turns guard on or off',
  };

  /** Everything the server says about this garage. */
  let S = null;
  let sel = recall('sel'), page = 'map', follow = true, day = startOfDay(Date.now()), editing = null, car_ = null;
  const cur = () => S && (S.vehicles.find(v => v.id === sel) || S.vehicles[0]) || null;
  const placeOf = v => v && v.live && v.live.a !== undefined ? [v.live.a, v.live.o] : null;

  // Browser storage can throw or come back empty, and it only remembers which vehicle was last picked.
  function recall(k) { try { return localStorage.getItem(k); } catch { return null; } }
  function remember(k, v) { try { localStorage.setItem(k, v); } catch { /* not important */ } }

  // ---- server ----
  // Text from the server is only ever written with textContent, never as HTML.

  async function call(method, path, body) {
    let r;
    try {
      r = await fetch(`${info.server}/v1/${path}`, { method, body: body && JSON.stringify(body), headers: { authorization: `Bearer ${info.token}` } });
    } catch { throw new Error('No connection'); }
    const j = await r.json().catch(() => ({}));
    if (r.status === 401) { LP.leave(); throw new Error('This phone has left the garage'); }
    if (!r.ok) throw new Error(j.error || `Server error ${r.status}`);
    return j;
  }
  /** Runs something the person asked for, and says plainly if it didn't work. */
  async function attempt(what, f) { try { return await f(); } catch (e) { say(`Couldn't ${what}. ${e.message}.`); return undefined; } }

  let ws = null, retry = 0, wait = 2000, wanted = false, heard = 0;
  function connect() {
    clearTimeout(retry);
    if (!wanted) return;
    const mine = ws = new WebSocket(`${info.server.replace(/^http/, 'ws')}/v1/ws`, ['lp', info.token]);
    mine.onopen = () => { wait = 2000; heard = Date.now(); refresh(); };
    mine.onmessage = e => {
      heard = Date.now();
      if (e.data === 'pong') return;
      const m = JSON.parse(e.data);
      if (m.k === 'gone') return LP.leave();
      if (m.k === 'reload' || !S) return refresh();
      if (m.k === 'alert' && !S.alerts.some(x => x.id === m.a.id)) { S.alerts.unshift(m.a); drawAlerts(); }
      if (m.k === 'vehicle') {
        const i = S.vehicles.findIndex(v => v.id === m.v.id);
        if (i < 0) return refresh();
        const zones = JSON.stringify(S.vehicles[i].config.zones) !== JSON.stringify(m.v.config.zones);
        S.vehicles[i] = m.v;
        drawLive(); drawGuard(); if (zones) drawZones();
      }
    };
    mine.onclose = () => {
      if (ws !== mine) return;
      ws = null;
      if (!wanted) return;
      offline(true);
      retry = setTimeout(connect, wait);
      wait = Math.min(wait * 2, 30000);
    };
  }
  async function refresh() {
    try { S = await call('GET', 'state'); offline(false); drawAll(); }
    catch (e) { if (!S) $('since').textContent = `${e.message}.`; offline(true); }
  }
  setInterval(() => {
    if (!ws || ws.readyState !== 1) return;
    if (Date.now() - heard > 70000) { const old = ws; old.close(); old.onclose && old.onclose(); } else ws.send('ping');
  }, 30000);

  let bannerTimer = 0, isOffline = false;
  function offline(yes) {
    if (yes === isOffline) return;
    isOffline = yes;
    if (yes) say('No connection. Showing what was last known.', 0);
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
  const cars = L.layerGroup().addTo(map), markers = {};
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

  // ---- choosing a vehicle ----

  function drawPick() {
    const box = $('pick'), many = !!S && S.vehicles.length > 1 && page !== 'garage' && !editing;
    box.hidden = !many;
    document.body.classList.toggle('picking', many);
    box.textContent = '';
    if (!many) return;
    for (const v of S.vehicles) {
      const b = el('button', '', v.name);
      b.setAttribute('aria-pressed', v === cur());
      b.onclick = () => choose(v.id);
      box.append(b);
    }
  }
  function choose(id) {
    sel = id; remember('sel', id); follow = true;
    drawPick(); drawLive(); drawGuard(); drawZones(); drawAlerts();
    if (page === 'trips') loadDay();
    const at = placeOf(cur());
    if (page === 'zones' && at) look(at[0], at[1], 15);
  }

  let placed = false;
  function drawCars() {
    const show = page !== 'trips' && S ? S.vehicles.filter(placeOf) : [];
    for (const id in markers) if (!show.some(v => v.id === id)) { cars.removeLayer(markers[id]); delete markers[id]; }
    for (const v of show) {
      let m = markers[v.id];
      if (!m) {
        m = markers[v.id] = L.marker(placeOf(v), { icon: L.divIcon({ className: '', iconSize: [26, 26], html: '<div class="car"></div>' }), title: v.name });
        m.on('click', () => { if (page === 'map') choose(v.id); });
        cars.addLayer(m);
      }
      m.setLatLng(placeOf(v)).setZIndexOffset(v === cur() ? 1000 : 0);
      const dot = m.getElement().firstChild;
      dot.classList.toggle('parked', !v.live.moving);
      dot.classList.toggle('quiet', v.quiet);
      m.unbindTooltip();
      if (S.vehicles.length > 1) m.bindTooltip(el('span', '', v.name), { permanent: true, direction: 'top', offset: [0, -12], className: 'name' });
    }
  }
  function drawLive() {
    if (!S) return;
    drawCars();
    const v = cur(), live = v && v.live, set = (a, b, c = '') => { $('state').textContent = a; $('since').textContent = b; $('facts').textContent = c; };
    $('mphBox').hidden = true;
    blur.remove();
    $('go').disabled = $('centre').disabled = !placeOf(v);
    if (!v) return set('No vehicles yet', 'Add your first one on the Garage page.');
    const title = S.vehicles.length > 1 ? `${v.name}: ` : '', word = w => title + (title ? w.toLowerCase() : w);
    if (!v.paired && !live) return set(`${v.name} has no phone yet`, 'Open Garage, pick the vehicle and pair a spare phone.');
    if (!live) return set(word('Nothing yet'), 'Start tracking on the phone in the vehicle.');
    set(v.quiet ? word('Gone quiet') : !v.paired ? word('Phone unpaired') : live.t ? word(live.moving ? 'Moving' : 'Parked') : title ? `${title}waiting for GPS` : 'Waiting for GPS',
      v.quiet || !v.paired ? `Last heard ${ago(v.seen)}` : live.since ? `Since ${when(live.since)}` : '',
      [live.t && `Position ${ago(live.t)}, within ${live.acc} m.`, live.batt >= 0 && `Battery ${live.batt}%, ${live.chg ? 'charging' : 'not charging'}.`,
        live.gpsOn === false && 'GPS is switched off on the tracker.'].filter(Boolean).join(' '));
    $('mphBox').hidden = !live.moving || v.quiet;
    $('mph').textContent = Math.round((live.s || 0) * 2.23694);
    const at = placeOf(v);
    if (!at) return;
    if (page !== 'trips' && live.acc > 30) blur.setLatLng(at).setRadius(live.acc).addTo(map);
    if (page === 'map' && follow) { look(at[0], at[1], placed ? map.getZoom() : 16); placed = true; }
  }

  function guardActive(c) {
    if (c.guard) return true;
    if (!c.guardAuto || c.guardFrom === c.guardTo) return false;
    const d = new Date(), now = `${pad(d.getHours())}:${pad(d.getMinutes())}`;
    return c.guardFrom < c.guardTo ? now >= c.guardFrom && now < c.guardTo : now >= c.guardFrom || now < c.guardTo;
  }
  function drawGuard() {
    const g = $('guard'), v = cur();
    g.disabled = !v;
    if (!v) { $('guardNote').textContent = ''; return; }
    const c = v.config, who = c.guardBy && c.guardAt ? ` ${c.guardBy === S.me.name ? 'You' : c.guardBy} turned it ${c.guard ? 'on' : 'off'} ${when(c.guardAt)}.` : '';
    g.setAttribute('aria-pressed', c.guard);
    g.textContent = c.guard ? 'Guard is on' : 'Turn guard on';
    $('guardNote').textContent = (c.guard ? "You'll get an alert if it moves." : guardActive(c) ? `Guard is on automatically until ${c.guardTo}.`
      : c.guardAuto ? `Guard comes on at ${c.guardFrom}.` : 'Turn guard on to get an alert if it moves.') + who;
  }
  $('guard').onclick = () => attempt('change guard', async () => {
    const v = cur(), on = !v.config.guard;
    await call('PATCH', `vehicles/${v.id}`, { guard: on });
    say(on ? `Guard on for ${v.name}. The tracker picks this up within about a minute.` : `Guard off for ${v.name}.`);
  });
  $('go').onclick = () => { const at = placeOf(cur()); if (at) LP.directions(at[0], at[1]); };
  $('centre').onclick = () => { const at = placeOf(cur()); follow = true; if (at) look(at[0], at[1], Math.max(16, map.getZoom())); };

  // ---- trips ----

  function startOfDay(t) { const d = new Date(t); d.setHours(0, 0, 0, 0); return d.getTime(); }
  function shiftDay(t, n) { const d = new Date(t); d.setDate(d.getDate() + n); return d.getTime(); }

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
    const mine = ++dayRequest, v = cur();
    const end = shiftDay(day, 1);
    $('day').textContent = day === startOfDay(Date.now()) ? 'Today'
      : new Date(day).toLocaleDateString(undefined, { weekday: 'short', day: 'numeric', month: 'short' });
    $('next').disabled = end > Date.now();
    tripLayer.clearLayers();
    const box = $('trips');
    if (!v) { box.textContent = ''; box.append(el('p', 'empty', 'Add a vehicle on the Garage page to see its trips.')); return; }
    box.textContent = 'Loading…';
    try {
      const { points } = await call('GET', `vehicles/${v.id}/points?from=${day}&to=${end}`);
      if (mine !== dayRequest) return;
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
    const v = cur(), all = v ? v.config.zones : {}, ids = Object.keys(all);
    $('addZone').disabled = !v;
    if (!ids.length) box.append(el('p', 'empty', 'No zones yet. Add one to get an alert when it leaves or arrives.'));
    for (const id of ids) {
      const z = all[id];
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
    const v = cur(), z = id && v.config.zones[id];
    editing = id || 'z' + Date.now().toString(36);
    $('zName').value = z ? z.name : '';
    $('zR').value = sliderOf(z ? z.r : 300);
    $('zExit').checked = z ? !!z.exit : true;
    $('zEnter').checked = z ? !!z.enter : false;
    $('zDelete').hidden = !z;
    $('zoneList').hidden = true; $('zoneEdit').hidden = false;
    $('aim').style.setProperty('--aim', `${map.getSize().y / 2 - visibleOffset()}px`);
    $('aim').hidden = false;
    const at = z ? [z.a, z.o] : placeOf(v);
    if (at) look(at[0], at[1], Math.min(16, Math.round(15 - Math.log2((z ? z.r : 300) / 400))));
    draft.addTo(map);
    drawPick(); drawZones(); drawDraft();
  }
  function endEdit() {
    editing = null;
    $('zoneList').hidden = false; $('zoneEdit').hidden = true; $('aim').hidden = true;
    draft.remove();
    drawPick(); drawZones();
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
    await attempt('save the zone', async () => { await call('PUT', `vehicles/${cur().id}/zones/${editing}`, z); endEdit(); say(`${z.name} saved for ${cur().name}.`); });
  };
  /** Anything that deletes needs a second tap within 4 seconds. */
  let sure = { what: '', at: 0 };
  function twice(what, message) {
    if (sure.what === what && Date.now() - sure.at < 4000) { sure.what = ''; return true; }
    sure = { what, at: Date.now() };
    say(message, 4000);
    return false;
  }
  $('zDelete').onclick = () => {
    if (twice(editing, 'Tap Delete again to remove this zone.')) {
      attempt('delete the zone', async () => { await call('DELETE', `vehicles/${cur().id}/zones/${editing}`); endEdit(); say('Zone deleted.'); });
    }
  };

  // ---- alerts ----

  function drawAlerts() {
    const box = $('alerts');
    box.textContent = '';
    const v = cur(), list = S && v ? S.alerts.filter(a => a.vid === v.id) : [];
    if (!list.length) box.append(el('p', 'empty', 'No alerts yet.'));
    for (const a of list) {
      const b = el('button', 'item');
      b.append(el('b', '', a.text), el('span', '', when(a.t)));
      b.onclick = () => {
        if (a.a === null) return say('No position was recorded for this alert.');
        follow = false; go('map');
        look(a.a, a.o, 16);
        L.popup({ closeButton: false }).setLatLng([a.a, a.o]).setContent(el('div', '', `${a.text}, ${when(a.t)}`)).openOn(map);
      };
      box.append(b);
    }
  }

  // ---- garage ----

  function showPart(id) {
    for (const p of ['garageMain', 'codeCard', 'vehicleEdit']) $(p).hidden = p !== id;
    if (id !== 'vehicleEdit') car_ = null;
  }
  function drawGarage() {
    if (!S) return;
    $('gName').textContent = S.name;
    $('bg').hidden = JSON.parse(LP.info()).battery;
    const cars_ = $('vehicles'), people = $('people'), owner = S.me.owner;
    cars_.textContent = people.textContent = '';
    for (const v of S.vehicles) {
      const b = el('button', 'item');
      b.append(el('b', '', v.name), el('span', '', !v.paired ? 'No spare phone paired' : !v.seen ? 'Paired, waiting for its first report' : `Last heard ${ago(v.seen)}`));
      b.onclick = () => editVehicle(v.id);
      cars_.append(b);
    }
    for (const m of S.members) {
      const row = el('div', 'person');
      row.append(el('span', '', `${m.name}${m.id === S.me.id ? ' (this phone)' : ''}${m.owner ? ', owner' : ''}`));
      if (owner && !m.owner) {
        const b = el('button', 'danger', 'Remove');
        b.onclick = () => { if (twice(m.id, `Tap Remove again to remove ${m.name}'s phone.`)) attempt(`remove ${m.name}`, async () => { await call('DELETE', `members/${m.id}`); say(`${m.name}'s phone has been removed.`); }); };
        row.append(b);
      }
      people.append(row);
    }
    $('newRecovery').hidden = !owner;
    $('ownerNote').hidden = !owner;
    $('ownerNote').textContent = 'If you lose this phone, your recovery code gets the garage back. Making a new one cancels the old one.';
    $('leave').textContent = owner ? 'Delete this garage' : 'Leave this garage';
  }
  function showCode(title, how, c, message) {
    $('cTitle').textContent = title; $('cHow').textContent = how; $('cCode').textContent = c.code;
    $('cDies').textContent = `Works once, until ${clock(c.dies)}.`;
    $('cShare').onclick = () => LP.share(`${message} ${c.code} (works once, until ${clock(c.dies)})`);
    showPart('codeCard');
  }
  const pairing = (name, c) => showCode(`Pair a phone with ${name}`, 'Install Lost & Phoned on the spare phone, then enter this code. It can only report on this vehicle.', c, `Lost & Phoned code to track ${name}:`);
  $('cDone').onclick = () => showPart('garageMain');
  $('addVehicle').onsubmit = e => {
    e.preventDefault();
    const name = $('vNew').value.trim();
    if (!name) return say('Give the vehicle a name first.');
    attempt('add the vehicle', async () => { const c = await call('POST', 'vehicles', { name }); $('vNew').value = ''; $('vNew').blur(); await refresh(); pairing(name, c); });
  };
  $('invite').onclick = () => attempt('make an invite', async () => {
    showCode('Invite to the garage', 'Install Lost & Phoned on their phone, then enter this code. They can see every vehicle and change its settings.', await call('POST', 'invites'), `Join my garage in Lost & Phoned with this code:`);
  });
  $('newRecovery').onclick = () => { if (twice('recovery', 'Tap again to cancel your old recovery code and make a new one.')) attempt('make a recovery code', async () => LP.recovery((await call('POST', 'recovery')).recovery)); };
  $('leave').onclick = () => {
    if (!twice('leave', S.me.owner ? 'Tap again to delete the garage, every vehicle and all trips, for everyone.' : 'Tap again to leave. You\u2019ll need a new code to come back.')) return;
    attempt('do that', async () => { await call('DELETE', S.me.owner ? 'garage' : `members/${S.me.id}`); LP.leave(); });
  };
  $('bg').onclick = () => LP.allowBackground();

  function editVehicle(id) {
    const v = S.vehicles.find(x => x.id === id), c = v.config, mine = S.me.prefs[id] || {};
    showPart('vehicleEdit'); car_ = id;
    $('vehicleEdit').scrollTop = 0;
    $('eTitle').textContent = $('eName').value = v.name;
    $('sAuto').checked = c.guardAuto; $('sFrom').value = c.guardFrom; $('sTo').value = c.guardTo;
    $('sSpeed').value = c.speedLimit; $('sBatt').value = c.lowBattery; $('sPower').checked = c.powerAlert; $('sQuiet').value = c.quietMins; $('sKeep').value = c.keepDays;
    const box = $('notify');
    box.textContent = '';
    for (const k in KINDS) {
      const l = el('label', 'check'), i = document.createElement('input');
      i.type = 'checkbox'; i.dataset.k = k; i.checked = mine[k] ?? k !== 'guard';
      l.append(i, KINDS[k]);
      box.append(l);
    }
    drawPhone(v);
  }
  function drawPhone(v) {
    $('ePhone').textContent = v.paired ? 'Pairing another phone replaces the current one. Trips are kept.' : 'No phone is paired with this vehicle.';
    $('ePair').textContent = v.paired ? 'Replace phone' : 'Pair a phone';
    $('eUnpair').hidden = !v.paired;
  }
  const num = (id, d) => { const n = parseInt($(id).value, 10); return isNaN(n) ? d : n; };
  $('vehicleEdit').onsubmit = e => {
    e.preventDefault();
    attempt('save', async () => {
      const id = car_, notify = {};
      for (const i of $('notify').querySelectorAll('input')) notify[i.dataset.k] = i.checked;
      await call('PATCH', `vehicles/${id}`, { name: $('eName').value, guardAuto: $('sAuto').checked, guardFrom: $('sFrom').value || '22:00', guardTo: $('sTo').value || '07:00',
        speedLimit: num('sSpeed', 0), lowBattery: num('sBatt', 20), powerAlert: $('sPower').checked, quietMins: num('sQuiet', 20), keepDays: num('sKeep', 60) });
      await call('PATCH', 'me', { vid: id, notify });
      await refresh();
      showPart('garageMain'); say('Saved.');
    });
  };
  $('eBack').onclick = () => showPart('garageMain');
  $('ePair').onclick = () => attempt('make a code', async () => { const v = S.vehicles.find(x => x.id === car_); pairing(v.name, await call('POST', `vehicles/${v.id}/pair`)); });
  $('eUnpair').onclick = () => { if (twice('unpair', 'Tap Unpair again. That phone will stop reporting.')) attempt('unpair', async () => { await call('POST', `vehicles/${car_}/unpair`); say('Phone unpaired.'); showPart('garageMain'); }); };
  $('eDelete').onclick = () => { if (twice('vehicle', 'Tap again to remove this vehicle, its trips and its alerts for everyone.')) attempt('remove the vehicle', async () => { await call('DELETE', `vehicles/${car_}`); showPart('garageMain'); say('Vehicle removed.'); }); };

  // ---- pages ----

  function go(p) {
    if (editing) endEdit();
    page = p;
    map.closePopup();
    for (const b of document.querySelectorAll('nav button')) b.dataset.p === p ? b.setAttribute('aria-current', 'page') : b.removeAttribute('aria-current');
    for (const s of document.querySelectorAll('section')) s.hidden = s.id !== 'p-' + p;
    if (p === 'garage') { showPart('garageMain'); drawGarage(); }
    drawPick(); drawLive();
    if (p === 'trips') { tripLayer.addTo(map); loadDay(); } else tripLayer.remove();
  }
  for (const b of document.querySelectorAll('nav button')) b.onclick = () => { if (b.dataset.p === 'map') follow = true; go(b.dataset.p); };
  window.lpBack = () => { if (editing) { endEdit(); return true; } if (page === 'garage' && $('garageMain').hidden) { showPart('garageMain'); return true; } if (page !== 'map') { follow = true; go('map'); return true; } return false; };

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

  function drawAll() { drawPick(); drawLive(); drawGuard(); drawZones(); drawAlerts(); drawGarage(); }
  window.lpPause = () => { wanted = false; clearTimeout(retry); if (ws) ws.close(); ws = null; };
  window.lpResume = () => { if (!wanted) { wanted = true; connect(); } drawGarage(); if (page === 'trips') loadDay(); };
  setInterval(() => { drawLive(); drawGuard(); if (page === 'garage') drawGarage(); }, 30000);
  lpResume();
})();
