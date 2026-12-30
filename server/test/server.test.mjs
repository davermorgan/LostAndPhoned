// Runs the real server locally with Wrangler and talks to it the way the phones do.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, before, test } from 'node:test';

const PORT = 8797, base = `http://127.0.0.1:${PORT}`;
let server;
const sleep = ms => new Promise(r => setTimeout(r, ms));

before(async () => {
  server = spawn('npx', ['wrangler', 'dev', '--port', PORT, '--ip', '127.0.0.1', '--persist-to', mkdtempSync(join(tmpdir(), 'lp-')),
    '--var', 'SETUP_CODE:open-sesame', '--var', 'MINUTE_MS:100'], { detached: true, stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, CI: '1' } });
  let log = '';
  server.stdout.on('data', d => { log += d; }); server.stderr.on('data', d => { log += d; });
  for (let i = 0; i < 120; i++) {
    try { if ((await fetch(base)).ok) return; } catch { /* still starting */ }
    await sleep(500);
  }
  throw new Error('Server did not start:\n' + log);
}, { timeout: 90_000 });
after(() => { try { process.kill(-server.pid); } catch { /* already gone */ } });

let ip = 0;
async function call(method, path, { token, body, from } = {}) {
  const r = await fetch(`${base}/v1/${path}`, { method, body: body && JSON.stringify(body),
    headers: { ...(token && { authorization: `Bearer ${token}` }), 'cf-connecting-ip': from ?? `10.0.0.${++ip % 250}` } });
  return { status: r.status, ...(await r.json()) };
}
let made = 0;
async function garage() {
  const name = `Home ${++made}`;
  const owner = await call('POST', 'garages', { body: { setup: 'open-sesame', name, person: 'Dave' } });
  assert.equal(owner.status, 200, owner.error);
  const inv = await call('POST', 'invites', { token: owner.token });
  const wife = await call('POST', 'join', { body: { code: inv.code, person: 'Sam' } });
  const v = await call('POST', 'vehicles', { token: owner.token, body: { name: 'Motorhome' } });
  const tracker = await call('POST', 'join', { body: { code: v.code.toLowerCase().replace('-', ' ') } });
  return { name, owner, wife, vid: v.id, tracker, inviteCode: inv.code };
}
function listen(token) {
  const ws = new WebSocket(`${base.replace('http', 'ws')}/v1/ws`, ['lp', token]), got = [];
  ws.onmessage = e => got.push(e.data === 'pong' ? 'pong' : JSON.parse(e.data));
  return new Promise((ok, no) => {
    ws.onerror = () => no(new Error('socket refused'));
    ws.onopen = () => ok({ ws, got, async until(f) {
      for (let i = 0; i < 60; i++) { const m = got.find(f); if (m) return m; await sleep(50); }
      throw new Error('never arrived: ' + JSON.stringify(got));
    } });
  });
}
const live = (extra = {}) => ({ a: 51.5, o: -0.12, s: 0, acc: 6, b: 0, t: Date.now(), since: Date.now(), batt: 90, moving: false, chg: true, gpsOn: true, ...extra });

test('a stranger cannot start a garage', async () => {
  assert.equal((await call('POST', 'garages', { body: { setup: 'guess', name: 'x', person: 'x' } })).status, 403);
});

test('codes: roles, one use, name first, and wrong ones', async () => {
  const g = await garage();
  assert.equal(g.wife.role, 'viewer');
  assert.deepEqual([g.tracker.role, g.tracker.name], ['tracker', 'Motorhome']);
  assert.equal((await call('POST', 'join', { body: { code: g.inviteCode, person: 'Eve' } })).status, 404);
  const inv = await call('POST', 'invites', { token: g.owner.token });
  assert.equal((await call('POST', 'join', { body: { code: inv.code } })).needName, true);
  assert.equal((await call('POST', 'join', { body: { code: inv.code, person: 'Kid' } })).role, 'viewer');
  assert.equal((await call('POST', 'join', { body: { code: 'AAAA-AAAA' } })).status, 404);
});

test('guessing codes gets blocked', async () => {
  const seen = [];
  for (let i = 0; i < 12; i++) seen.push((await call('POST', 'join', { from: '9.9.9.9', body: { code: 'BBBBBBBB' } })).status);
  assert.deepEqual([...new Set(seen)], [404, 429]);
});

test('no token, bad tokens and invented garages get nothing', async () => {
  for (const token of [undefined, 'x', 'ABCDEFGHJK.nope', '../../etc.x']) assert.equal((await call('GET', 'state', { token })).status, 401);
  await assert.rejects(listen('ABCDEFGHJK.nope'));
});

test('one garage cannot reach another', async () => {
  const a = await garage(), b = await garage();
  assert.equal((await call('GET', `vehicles/${a.vid}/points?from=1&to=2`, { token: b.owner.token })).status, 404);
  assert.equal((await call('PATCH', `vehicles/${a.vid}`, { token: b.owner.token, body: { guard: true } })).status, 404);
  const mixed = b.owner.token.split('.')[0] + '.' + a.owner.token.split('.')[1];
  assert.equal((await call('GET', 'state', { token: mixed })).status, 401);
});

test('a tracker can only report', async () => {
  const g = await garage();
  for (const [m, p] of [['GET', 'state'], ['POST', 'invites'], ['GET', `vehicles/${g.vid}/points?from=1&to=2`], ['PATCH', `vehicles/${g.vid}`], ['DELETE', 'garage']]) {
    assert.equal((await call(m, p, { token: g.tracker.token, body: m === 'GET' ? undefined : {} })).status, 401, `${m} ${p}`);
  }
  assert.equal((await call('POST', 'report', { token: g.owner.token, body: {} })).status, 401);
});

test('reports reach both people, once, and trips are kept', async () => {
  const g = await garage(), dave = await listen(g.owner.token), sam = await listen(g.wife.token), t = Date.now() - 5000;
  const report = { live: live({ moving: true, s: 12 }), points: [{ t, a: 51.5, o: -0.12, s: 12 }, { t: t + 1000, a: 51.501, o: -0.12, s: 13 }, { t: 'x' }, null],
    alerts: [{ type: 'move', text: 'Moving while guard is on', t, a: 51.5, o: -0.12 }, { type: 'nonsense', text: 'no', t }] };
  const r = await call('POST', 'report', { token: g.tracker.token, body: report });
  assert.equal(r.config.lowBattery, 20);
  for (const s of [dave, sam]) {
    const { a } = await s.until(m => m.k === 'alert');
    assert.deepEqual([a.vehicle, a.type, a.notify], ['Motorhome', 'move', true]);
    await s.until(m => m.k === 'vehicle' && m.v.live?.moving);
  }
  await call('POST', 'report', { token: g.tracker.token, body: report }); // resent after a lost connection
  const p = await call('GET', `vehicles/${g.vid}/points?from=${t - 1}&to=${t + 9999}`, { token: g.wife.token });
  assert.equal(p.points.length, 2);
  const s = await call('GET', 'state', { token: g.wife.token });
  assert.equal(s.alerts.length, 1);
  assert.equal(JSON.stringify(s).includes('hash'), false);
  dave.ws.send('ping'); await dave.until(m => m === 'pong');
  dave.ws.close(); sam.ws.close();
});

test('guard is shared, says who changed it, and reaches the tracker', async () => {
  const g = await garage(), dave = await listen(g.owner.token);
  await call('PATCH', `vehicles/${g.vid}`, { token: g.wife.token, body: { guard: true, speedLimit: 70, quietMins: 3 } });
  const { a } = await dave.until(m => m.k === 'alert');
  assert.deepEqual([a.text, a.notify], ['Sam turned guard on', false]);
  const { config } = await call('POST', 'report', { token: g.tracker.token, body: {} });
  assert.deepEqual([config.guard, config.guardBy, config.speedLimit, config.quietMins], [true, 'Sam', 70, 10]);
  assert.equal((await call('PATCH', `vehicles/${g.vid}`, { token: g.wife.token, body: { guardFrom: '25:00' } })).status, 400);
  dave.ws.close();
});

test('zones are saved, checked and deleted', async () => {
  const g = await garage(), z = { name: 'Home', a: 51.5, o: -0.12, r: 300, exit: true, enter: false }, path = `vehicles/${g.vid}/zones/h1`;
  assert.equal((await call('PUT', path, { token: g.owner.token, body: z })).status, 200);
  assert.deepEqual((await call('POST', 'report', { token: g.tracker.token, body: {} })).config.zones, { h1: z });
  assert.equal((await call('PUT', `vehicles/${g.vid}/zones/__proto__`, { token: g.owner.token, body: z })).status, 400);
  assert.equal((await call('PUT', path, { token: g.owner.token, body: { ...z, a: 'north' } })).status, 400);
  await call('DELETE', path, { token: g.wife.token });
  assert.deepEqual((await call('POST', 'report', { token: g.tracker.token, body: {} })).config.zones, {});
});

test('each person chooses their own alerts', async () => {
  const g = await garage();
  await call('PATCH', 'me', { token: g.wife.token, body: { vid: g.vid, notify: { speed: false } } });
  await call('POST', 'report', { token: g.tracker.token, body: { alerts: [{ type: 'speed', text: 'Doing 80', t: Date.now() }] } });
  const see = async token => (await call('GET', 'alerts?after=0', { token })).alerts.map(a => a.notify);
  assert.deepEqual([await see(g.owner.token), await see(g.wife.token)], [[true], [false]]);
  assert.equal((await call('GET', 'alerts', { token: g.owner.token })).last, 1);
});

test('a quiet tracker is noticed, then welcomed back', async () => {
  const g = await garage(), dave = await listen(g.owner.token);
  await call('PATCH', `vehicles/${g.vid}`, { token: g.owner.token, body: { quietMins: 10 } }); // one second here
  await call('POST', 'report', { token: g.tracker.token, body: { live: live() } });
  assert.match((await dave.until(m => m.k === 'alert' && m.a.type === 'quiet')).a.text, /^Nothing heard for \d+ minutes$/);
  await sleep(1500);
  assert.equal(dave.got.filter(m => m.k === 'alert').length, 1);
  await call('POST', 'report', { token: g.tracker.token, body: {} });
  await dave.until(m => m.k === 'alert' && m.a.text === 'Back in touch');
  dave.ws.close();
});

test('swapping the spare phone keeps the history and cuts off the old one', async () => {
  const g = await garage(), t = Date.now() - 1000;
  await call('POST', 'report', { token: g.tracker.token, body: { points: [{ t, a: 51, o: 0, s: 1 }] } });
  const { code } = await call('POST', `vehicles/${g.vid}/pair`, { token: g.wife.token });
  const next = await call('POST', 'join', { body: { code } });
  assert.equal((await call('POST', 'report', { token: g.tracker.token, body: {} })).status, 401);
  assert.equal((await call('POST', 'report', { token: next.token, body: {} })).status, 200);
  assert.equal((await call('GET', `vehicles/${g.vid}/points?from=${t}&to=${t + 9}`, { token: g.owner.token })).points.length, 1);
});

test('only the owner removes people, and removal is immediate', async () => {
  const g = await garage(), sam = await listen(g.wife.token);
  const { members } = await call('GET', 'state', { token: g.owner.token });
  const id = n => members.find(m => m.name === n).id;
  assert.equal((await call('DELETE', `members/${id('Dave')}`, { token: g.wife.token })).status, 403);
  assert.equal((await call('DELETE', 'garage', { token: g.wife.token })).status, 403);
  assert.equal((await call('DELETE', `members/${id('Sam')}`, { token: g.owner.token })).status, 200);
  await sam.until(m => m.k === 'gone');
  assert.equal((await call('GET', 'state', { token: g.wife.token })).status, 401);
});

test('recovery replaces the lost phone and works once', async () => {
  const g = await garage();
  assert.equal((await call('POST', 'recover', { body: { code: g.owner.recovery.slice(0, -1) + 'x', person: 'Dave' } })).status, 404);
  const back = await call('POST', 'recover', { body: { code: g.owner.recovery, person: 'Dave' } });
  assert.equal((await call('GET', 'state', { token: back.token })).me.owner, true);
  assert.equal((await call('GET', 'state', { token: g.owner.token })).status, 401);
  assert.equal((await call('GET', 'state', { token: g.wife.token })).status, 200);
  assert.equal((await call('POST', 'recover', { body: { code: g.owner.recovery, person: 'Dave' } })).status, 404);
});

test('an owner on their own with nothing but the setup code can get back in', async () => {
  const g = await garage(), t = Date.now() - 1000;
  await call('POST', 'report', { token: g.tracker.token, body: { points: [{ t, a: 51, o: 0, s: 1 }] } });
  const lost = body => call('POST', 'recover', { body: { person: 'Dave', ...body } });
  assert.equal((await lost({ setup: 'guess', name: g.name })).status, 403);
  assert.equal((await lost({ setup: 'open-sesame', name: 'Elsewhere' })).status, 404);
  const back = await lost({ setup: 'open-sesame', name: g.name.toUpperCase() });
  const { me, members, vehicles } = await call('GET', 'state', { token: back.token });
  assert.deepEqual([me.owner, members.filter(m => m.owner).length, vehicles.length], [true, 1, 1]);
  assert.equal((await call('GET', `vehicles/${g.vid}/points?from=${t}&to=${t + 9}`, { token: back.token })).points.length, 1);
  assert.equal((await call('GET', 'state', { token: g.owner.token })).status, 401);
  assert.equal((await lost({ code: g.owner.recovery })).status, 404);
  assert.equal((await lost({ code: back.recovery })).status, 200);
});

test('two garages on one server cannot share a name', async () => {
  const g = await garage(), again = () => call('POST', 'garages', { body: { setup: 'open-sesame', name: g.name, person: 'Eve' } });
  assert.equal((await again()).status, 409);
  await call('DELETE', 'garage', { token: g.owner.token });
  assert.equal((await again()).status, 200);
});

test('deleting the garage deletes everything', async () => {
  const g = await garage();
  assert.equal((await call('DELETE', 'garage', { token: g.owner.token })).status, 200);
  for (const token of [g.owner.token, g.wife.token]) assert.equal((await call('GET', 'state', { token })).status, 401);
  assert.equal((await call('POST', 'report', { token: g.tracker.token, body: {} })).status, 401);
});
