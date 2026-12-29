import { DurableObject } from 'cloudflare:workers';
import type { Env } from './index';
import { groups, json, num, randomCode, Refused, sha, text } from './util';

const MIN = 60_000, DAY = 24 * 60 * MIN;

/** Kinds of alert, and whether each one notifies people unless they say otherwise. */
const ALERTS: Record<string, boolean> = {
  move: true, exit: true, enter: true, speed: true, battery: true, power: true, quiet: true, guard: false,
};
const FROM_TRACKER = new Set(['move', 'exit', 'enter', 'speed', 'battery', 'power']);

interface Zone { name: string; a: number; o: number; r: number; exit: boolean; enter: boolean }
interface Config {
  guard: boolean; guardBy: string; guardAt: number;
  guardAuto: boolean; guardFrom: string; guardTo: string;
  speedLimit: number; lowBattery: number; powerAlert: boolean; quietMins: number; keepDays: number;
  zones: Record<string, Zone>;
}
const DEFAULTS: Config = {
  guard: false, guardBy: '', guardAt: 0, guardAuto: false, guardFrom: '22:00', guardTo: '07:00',
  speedLimit: 0, lowBattery: 20, powerAlert: true, quietMins: 20, keepDays: 60, zones: {},
};

type Prefs = Record<string, Record<string, boolean>>;
interface Member { id: string; name: string; owner: boolean; prefs: Prefs }
interface Vehicle { id: string; name: string; config: Config; live: Record<string, unknown> | null; seen: number; paired: boolean; quiet: boolean }
interface AlertRow { id: number; vid: string; type: string; text: string; t: number; a: number | null; o: number | null }

/** Everything belonging to one garage: its people, vehicles, trips and alerts. */
export class Garage extends DurableObject<Env> {
  private sql: SqlStorage;
  /** A minute, shortened in tests so nobody has to wait for a tracker to go quiet. */
  private minute: number;

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.minute = Number(env.MINUTE_MS) || MIN;
    // Answered without waking this object, so idle phones cost nothing.
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair('ping', 'pong'));
  }

  /** Checked first everywhere, so a made-up garage ID never creates any storage. */
  private exists(): boolean {
    return this.sql.exec("SELECT 1 FROM sqlite_master WHERE name = 'meta'").toArray().length > 0;
  }
  private meta(k: string): string { return (this.sql.exec('SELECT v FROM meta WHERE k = ?', k).toArray()[0]?.v as string) ?? ''; }
  private setMeta(k: string, v: string) { this.sql.exec('INSERT OR REPLACE INTO meta VALUES (?,?)', k, v); }

  // ---- joining ----

  async create(gid: string, name: string, person: string) {
    if (this.exists()) throw new Refused(409, 'Try again');
    this.ctx.storage.transactionSync(() => {
      this.sql.exec(`
        CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT);
        CREATE TABLE members (id TEXT PRIMARY KEY, name TEXT, owner INTEGER, hash TEXT UNIQUE, prefs TEXT);
        CREATE TABLE vehicles (id TEXT PRIMARY KEY, name TEXT, config TEXT, live TEXT, seen INTEGER, hash TEXT UNIQUE, quiet INTEGER, made INTEGER);
        CREATE TABLE points (vid TEXT, t INTEGER, a REAL, o REAL, s REAL, PRIMARY KEY (vid, t)) WITHOUT ROWID;
        CREATE TABLE alerts (id INTEGER PRIMARY KEY AUTOINCREMENT, vid TEXT, type TEXT, text TEXT, t INTEGER, a REAL, o REAL, UNIQUE (vid, t, type));
      `);
      this.setMeta('gid', gid);
      this.setMeta('name', name);
    });
    return { token: await this.addMember(person, true), recovery: await this.newRecovery() };
  }

  private async newToken() {
    const secret = btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(32)))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=/g, '');
    return { token: `${this.meta('gid')}.${secret}`, hash: await sha(secret) };
  }

  private async addMember(person: string, owner: boolean): Promise<string> {
    const { token, hash } = await this.newToken();
    this.sql.exec('INSERT INTO members VALUES (?,?,?,?,?)', randomCode(8), person, owner ? 1 : 0, hash, '{}');
    return token;
  }

  private async newRecovery(): Promise<string> {
    const secret = randomCode(20);
    this.setMeta('recovery', await sha(secret));
    return groups(this.meta('gid') + secret);
  }

  async join(kind: 'member' | 'tracker', vid: string | null, person: string) {
    if (!this.exists()) throw new Refused(404, "That code isn't valid or has expired");
    if (kind === 'member') {
      const token = await this.addMember(text(person, 30, 'Your name'), false);
      this.broadcast({ k: 'reload' });
      return { role: 'viewer', token, name: this.meta('name') };
    }
    const v = this.vehicle(vid!);
    const { token, hash } = await this.newToken();
    // Replaces any earlier phone, which can no longer report.
    this.sql.exec('UPDATE vehicles SET hash = ?, quiet = 0 WHERE id = ?', hash, v.id);
    this.broadcast({ k: 'reload' });
    return { role: 'tracker', token, name: v.name };
  }

  /**
   * For an owner who has lost their phone: makes this phone the owner's, and cuts off the old one.
   * [secret] is the recovery code, or null when the setup code has already been checked.
   */
  async recover(secret: string | null, person: string) {
    if (!this.exists() || (secret !== null && (await sha(secret)) !== this.meta('recovery'))) throw new Refused(404, "That recovery code isn't right");
    const old = this.members().filter(m => m.owner).map(m => m.id);
    const token = await this.addMember(person, true), recovery = await this.newRecovery();
    for (const id of old) this.dropMember(id);
    this.broadcast({ k: 'reload' });
    return { role: 'viewer', token, recovery, name: this.meta('name') };
  }

  // ---- requests from phones ----

  async fetch(req: Request): Promise<Response> {
    try {
      return await this.route(req);
    } catch (e) {
      if (e instanceof Refused) return json({ error: e.message }, e.status);
      console.error('request failed', (e as Error).message);
      return json({ error: 'Something went wrong on the server' }, 500);
    }
  }

  private async route(req: Request): Promise<Response> {
    const url = new URL(req.url), path = url.pathname.split('/').slice(2), m = req.method;
    const hash = await sha(req.headers.get('x-lp-secret') ?? '');
    if (!this.exists()) throw new Refused(401, "This phone isn't in a garage any more");

    if (path[0] === 'report' && m === 'POST') {
      const row = this.sql.exec('SELECT id FROM vehicles WHERE hash = ?', hash).toArray()[0];
      if (!row) throw new Refused(401, 'This phone has been unpaired. Get a new code from the app on your main phone.');
      return json(this.report(row.id as string, await this.body(req)));
    }

    const me = this.members('hash = ?', hash)[0];
    if (!me) throw new Refused(401, "This phone isn't in the garage any more");
    const ok = (extra = {}) => json({ ok: true, ...extra });
    const key = `${m} ${path[0]}${path.length > 1 ? '/*' : ''}${path[2] ? '/' + path[2] : ''}`;

    switch (key) {
      case 'GET ws': {
        if (req.headers.get('upgrade')?.toLowerCase() !== 'websocket') throw new Refused(426, 'Expected a WebSocket');
        const { 0: client, 1: server } = new WebSocketPair();
        this.ctx.acceptWebSocket(server);
        server.serializeAttachment(me.id);
        return new Response(null, { status: 101, webSocket: client, headers: { 'sec-websocket-protocol': 'lp' } });
      }
      case 'GET state':
        return json({
          name: this.meta('name'), me, now: Date.now(),
          members: this.members().map(({ id, name, owner }) => ({ id, name, owner })),
          vehicles: this.vehicles(), alerts: this.alerts(me, 'ORDER BY id DESC LIMIT 200'),
        });
      case 'GET alerts': {
        const after = url.searchParams.get('after');
        // Without a starting point, just say where the list ends.
        if (after === null) return json({ alerts: [], last: (this.sql.exec('SELECT MAX(id) AS n FROM alerts').one().n as number) ?? 0 });
        const list = this.alerts(me, 'WHERE id > ? ORDER BY id LIMIT 100', Number(after) || 0);
        return json({ alerts: list, last: list.length ? list[list.length - 1].id : Number(after) || 0 });
      }
      case 'PATCH me': {
        const b = await this.body(req);
        if (b.name !== undefined) this.sql.exec('UPDATE members SET name = ? WHERE id = ?', text(b.name, 30, 'Your name'), me.id);
        if (b.vid !== undefined) {
          const v = this.vehicle(String(b.vid)), mine: Record<string, boolean> = {};
          const want = (b.notify ?? {}) as Record<string, unknown>;
          for (const k in ALERTS) if (typeof want[k] === 'boolean') mine[k] = want[k] as boolean;
          this.sql.exec('UPDATE members SET prefs = ? WHERE id = ?', JSON.stringify({ ...me.prefs, [v.id]: { ...me.prefs[v.id], ...mine } }), me.id);
        }
        this.broadcast({ k: 'reload' });
        return ok();
      }
      case 'POST invites':
        return json(await this.code('member', null));
      case 'DELETE members/*': {
        const who = this.members('id = ?', path[1])[0];
        if (!who) throw new Refused(404, 'That person has already left');
        if (who.id !== me.id && !me.owner) throw new Refused(403, 'Only the person who made the garage can remove someone');
        if (who.owner) throw new Refused(403, 'You made this garage, so delete it instead of leaving');
        this.dropMember(who.id);
        this.broadcast({ k: 'reload' });
        return ok();
      }
      case 'POST recovery':
        if (!me.owner) throw new Refused(403, 'Only the person who made the garage can do that');
        return json({ recovery: await this.newRecovery() });
      case 'DELETE garage':
        if (!me.owner) throw new Refused(403, 'Only the person who made the garage can delete it');
        this.broadcast({ k: 'gone' });
        for (const ws of this.ctx.getWebSockets()) ws.close(4001, 'gone');
        await this.env.CODES.get(this.env.CODES.idFromName('codes')).forget(this.meta('gid'));
        await this.ctx.storage.deleteAlarm();
        await this.ctx.storage.deleteAll();
        return ok();

      case 'POST vehicles': {
        if (this.vehicles().length >= 20) throw new Refused(400, 'A garage holds up to 20 vehicles');
        const id = randomCode(8);
        this.sql.exec('INSERT INTO vehicles VALUES (?,?,?,NULL,0,NULL,0,?)', id, text((await this.body(req)).name, 30, 'The name'), JSON.stringify(DEFAULTS), Date.now());
        this.broadcast({ k: 'reload' });
        return json({ id, ...(await this.code('tracker', id)) });
      }
      case 'POST vehicles/*/pair':
        return json(await this.code('tracker', this.vehicle(path[1]).id));
      case 'POST vehicles/*/unpair':
        this.sql.exec('UPDATE vehicles SET hash = NULL, quiet = 0 WHERE id = ?', this.vehicle(path[1]).id);
        this.broadcast({ k: 'reload' });
        return ok();
      case 'PATCH vehicles/*':
        this.change(this.vehicle(path[1]), await this.body(req), me);
        return ok();
      case 'DELETE vehicles/*': {
        const id = this.vehicle(path[1]).id;
        this.ctx.storage.transactionSync(() => {
          this.sql.exec('DELETE FROM vehicles WHERE id = ?', id);
          this.sql.exec('DELETE FROM points WHERE vid = ?', id);
          this.sql.exec('DELETE FROM alerts WHERE vid = ?', id);
        });
        this.broadcast({ k: 'reload' });
        return ok();
      }
      case 'GET vehicles/*/points': {
        const from = Number(url.searchParams.get('from')), to = Number(url.searchParams.get('to'));
        if (!(from > 0 && to > from && to - from <= 2 * DAY)) throw new Refused(400, 'Ask for up to two days');
        return json({ points: this.sql.exec('SELECT t, a, o, s FROM points WHERE vid = ? AND t >= ? AND t < ? ORDER BY t', this.vehicle(path[1]).id, from, to).toArray() });
      }
      case 'PUT vehicles/*/zones':
      case 'DELETE vehicles/*/zones': {
        const v = this.vehicle(path[1]), id = path[3];
        if (!/^[a-z0-9]{1,20}$/.test(id ?? '')) throw new Refused(400, 'Bad zone ID');
        if (m === 'DELETE') delete v.config.zones[id];
        else {
          const b = await this.body(req);
          if (!Object.hasOwn(v.config.zones, id) && Object.keys(v.config.zones).length >= 50) throw new Refused(400, 'A vehicle can have up to 50 zones');
          v.config.zones[id] = {
            name: text(b.name, 40, 'The name'), a: num(b.a, -90, 90, 'Latitude'), o: num(b.o, -180, 180, 'Longitude'),
            r: num(b.r, 50, 100_000, 'Size'), exit: !!b.exit, enter: !!b.enter,
          };
        }
        this.saveConfig(v);
        return ok();
      }
    }
    throw new Refused(404, 'No such address');
  }

  private async body(req: Request): Promise<Record<string, unknown>> {
    const raw = await req.text();
    if (raw.length > 200_000) throw new Refused(413, 'Too much at once');
    try {
      const b = JSON.parse(raw || '{}');
      if (b && typeof b === 'object' && !Array.isArray(b)) return b;
    } catch { /* fall through */ }
    throw new Refused(400, 'That request made no sense');
  }

  private async code(kind: 'member' | 'tracker', vid: string | null) {
    const c = await this.env.CODES.get(this.env.CODES.idFromName('codes')).issue({ gid: this.meta('gid'), kind, vid });
    return { code: groups(c.code), dies: c.dies };
  }

  // ---- people and vehicles ----

  private members(where = '1', ...args: string[]): Member[] {
    return this.sql.exec(`SELECT id, name, owner, prefs FROM members WHERE ${where} ORDER BY owner DESC, name`, ...args).toArray()
      .map(r => ({ id: r.id as string, name: r.name as string, owner: !!r.owner, prefs: JSON.parse(r.prefs as string) }));
  }

  private dropMember(id: string) {
    this.sql.exec('DELETE FROM members WHERE id = ?', id);
    for (const ws of this.ctx.getWebSockets()) if (ws.deserializeAttachment() === id) {
      try { ws.send('{"k":"gone"}'); ws.close(4001, 'gone'); } catch { /* already closed */ }
    }
  }

  private vehicles(where = '1', ...args: string[]): Vehicle[] {
    return this.sql.exec(`SELECT * FROM vehicles WHERE ${where} ORDER BY made`, ...args).toArray().map(r => ({
      id: r.id as string, name: r.name as string, config: { ...DEFAULTS, ...JSON.parse(r.config as string) },
      live: r.live ? JSON.parse(r.live as string) : null, seen: r.seen as number, paired: !!r.hash, quiet: !!r.quiet,
    }));
  }

  private vehicle(id: string): Vehicle {
    const v = this.vehicles('id = ?', id ?? '')[0];
    if (!v) throw new Refused(404, 'That vehicle has been removed');
    return v;
  }

  private saveConfig(v: Vehicle) {
    this.sql.exec('UPDATE vehicles SET config = ? WHERE id = ?', JSON.stringify(v.config), v.id);
    this.broadcast({ k: 'vehicle', v });
  }

  private change(v: Vehicle, b: Record<string, unknown>, me: Member) {
    const c = v.config;
    if (b.name !== undefined) {
      v.name = text(b.name, 30, 'The name');
      this.sql.exec('UPDATE vehicles SET name = ? WHERE id = ?', v.name, v.id);
    }
    const time = (x: unknown) => {
      if (typeof x !== 'string' || !/^([01]\d|2[0-3]):[0-5]\d$/.test(x)) throw new Refused(400, 'Times look like 22:00');
      return x;
    };
    const flipped = typeof b.guard === 'boolean' && b.guard !== c.guard;
    if (flipped) Object.assign(c, { guard: b.guard, guardBy: me.name, guardAt: Date.now() });
    if (typeof b.guardAuto === 'boolean') c.guardAuto = b.guardAuto;
    if (b.guardFrom !== undefined) c.guardFrom = time(b.guardFrom);
    if (b.guardTo !== undefined) c.guardTo = time(b.guardTo);
    if (b.speedLimit !== undefined) c.speedLimit = Math.round(num(b.speedLimit, 0, 200, 'Speed'));
    if (b.lowBattery !== undefined) c.lowBattery = Math.round(num(b.lowBattery, 0, 90, 'Battery level'));
    if (typeof b.powerAlert === 'boolean') c.powerAlert = b.powerAlert;
    if (b.quietMins !== undefined) {
      const q = Math.round(num(b.quietMins, 0, 1440, 'Minutes'));
      c.quietMins = q === 0 ? 0 : Math.max(10, q);
    }
    if (b.keepDays !== undefined) c.keepDays = Math.round(num(b.keepDays, 1, 730, 'Days'));
    this.saveConfig(v);
    if (flipped) this.alert(v, 'guard', `${me.name} turned guard ${c.guard ? 'on' : 'off'}`, Date.now(), null, null);
    if (b.quietMins !== undefined) void this.wakeBy(Date.now() + this.minute);
  }

  // ---- reports from trackers ----

  private report(vid: string, b: Record<string, unknown>) {
    const v = this.vehicle(vid), now = Date.now();
    const list = (x: unknown) => (Array.isArray(x) ? x.slice(0, 500) : []) as Record<string, unknown>[];
    const good = (p: Record<string, unknown>) => p && [p.t, p.a, p.o].every(n => typeof n === 'number' && Number.isFinite(n)) &&
      Math.abs(p.a as number) <= 90 && Math.abs(p.o as number) <= 180 && (p.t as number) > 1.5e12 && (p.t as number) < now + DAY;

    if (b.live && typeof b.live === 'object') {
      const l = b.live as Record<string, unknown>, live: Record<string, unknown> = {};
      for (const k of ['a', 'o', 's', 'acc', 'b', 't', 'since', 'batt']) if (typeof l[k] === 'number' && Number.isFinite(l[k])) live[k] = l[k];
      for (const k of ['moving', 'chg', 'gpsOn']) if (typeof l[k] === 'boolean') live[k] = l[k];
      v.live = live;
    }
    const back = v.quiet, first = !v.seen;
    v.seen = now;
    v.quiet = false;

    this.ctx.storage.transactionSync(() => {
      this.sql.exec('UPDATE vehicles SET live = ?, seen = ?, quiet = 0 WHERE id = ?', v.live && JSON.stringify(v.live), now, vid);
      for (const p of list(b.points)) if (good(p)) {
        this.sql.exec('INSERT OR IGNORE INTO points VALUES (?,?,?,?,?)', vid, p.t, p.a, p.o, typeof p.s === 'number' ? p.s : 0);
      }
    });
    if (back) this.alert(v, 'quiet', 'Back in touch', now, null, null);
    for (const a of list(b.alerts)) {
      if (!a || !FROM_TRACKER.has(String(a.type)) || typeof a.t !== 'number') continue;
      const at = good(a);
      this.alert(v, String(a.type), text(a.text, 120, 'Alert text'), Math.min(a.t, now), at ? a.a as number : null, at ? a.o as number : null);
    }
    this.broadcast({ k: 'vehicle', v });
    if (first) this.broadcast({ k: 'reload' });
    if (v.config.quietMins) void this.wakeBy(now + (v.config.quietMins + 0.1) * this.minute);
    this.prune(now);
    return { config: v.config, name: v.name, now };
  }

  private prune(now: number) {
    if (now - Number(this.meta('pruned') || 0) < DAY) return;
    this.setMeta('pruned', String(now));
    for (const v of this.vehicles()) {
      this.sql.exec('DELETE FROM points WHERE vid = ? AND t < ?', v.id, now - v.config.keepDays * DAY);
      this.sql.exec('DELETE FROM alerts WHERE vid = ? AND t < ?', v.id, now - v.config.keepDays * DAY);
    }
  }

  // ---- alerts ----

  private wants(m: Member, a: AlertRow) { return m.prefs[a.vid]?.[a.type] ?? ALERTS[a.type] ?? true; }

  private alerts(me: Member, rest: string, ...args: number[]) {
    const names = new Map(this.vehicles().map(v => [v.id, v.name]));
    return (this.sql.exec(`SELECT * FROM alerts ${rest}`, ...args).toArray() as unknown as AlertRow[])
      .map(a => ({ ...a, vehicle: names.get(a.vid) ?? '', notify: this.wants(me, a) }));
  }

  private alert(v: Vehicle, type: string, message: string, t: number, a: number | null, o: number | null) {
    // A tracker resends after a lost connection, so the same alert can arrive twice.
    const row = this.sql.exec('INSERT OR IGNORE INTO alerts (vid, type, text, t, a, o) VALUES (?,?,?,?,?,?) RETURNING *', v.id, type, message, Math.round(t), a, o)
      .toArray()[0] as unknown as AlertRow | undefined;
    if (!row) return;
    const people = new Map(this.members().map(m => [m.id, m]));
    for (const ws of this.ctx.getWebSockets()) {
      const m = people.get(ws.deserializeAttachment() as string);
      if (m) this.send(ws, { k: 'alert', a: { ...row, vehicle: v.name, notify: this.wants(m, row) } });
    }
  }

  private broadcast(msg: unknown) { for (const ws of this.ctx.getWebSockets()) this.send(ws, msg); }
  private send(ws: WebSocket, msg: unknown) {
    try { ws.send(JSON.stringify(msg)); } catch { /* the phone has gone; it catches up when it reconnects */ }
  }
  webSocketMessage() { /* phones only listen */ }
  webSocketClose(ws: WebSocket) { try { ws.close(); } catch { /* already closed */ } }

  /** Moves the timer earlier if needed. If it fires too soon, it just sets itself again. */
  private async wakeBy(t: number) {
    const set = await this.ctx.storage.getAlarm();
    if (set === null || set > t) await this.ctx.storage.setAlarm(t);
  }

  /** Notices trackers that have stopped reporting. */
  async alarm() {
    if (!this.exists()) return;
    const now = Date.now();
    let next = Infinity;
    for (const v of this.vehicles('hash IS NOT NULL AND seen > 0 AND quiet = 0')) {
      if (!v.config.quietMins) continue;
      const due = v.seen + v.config.quietMins * this.minute;
      if (now < due) { next = Math.min(next, due + this.minute / 10); continue; }
      this.sql.exec('UPDATE vehicles SET quiet = 1 WHERE id = ?', v.id);
      v.quiet = true;
      const l = v.live;
      this.alert(v, 'quiet', `Nothing heard for ${Math.round((now - v.seen) / this.minute)} minutes`, now, (l?.a as number) ?? null, (l?.o as number) ?? null);
      this.broadcast({ k: 'vehicle', v });
    }
    if (next < Infinity) await this.ctx.storage.setAlarm(next);
  }
}

