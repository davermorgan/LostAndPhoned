import { DurableObject } from 'cloudflare:workers';
import { randomCode } from './util';

export interface Ticket { gid: string; kind: 'member' | 'tracker'; vid: string | null }

const LIFE = 30 * 60_000;
const TRIES = 10;
const WINDOW = 10 * 60_000;

/** One shared object that turns short one-time codes into the garage they belong to. */
export class Codes extends DurableObject {
  private tries = new Map<string, { n: number; until: number }>();

  constructor(ctx: DurableObjectState, env: unknown) {
    super(ctx, env as never);
    ctx.storage.sql.exec('CREATE TABLE IF NOT EXISTS codes (code TEXT PRIMARY KEY, gid TEXT, kind TEXT, vid TEXT, dies INTEGER)');
    // Lets whoever runs the server find a garage by name when its owner has lost everything else.
    ctx.storage.sql.exec('CREATE TABLE IF NOT EXISTS garages (gid TEXT PRIMARY KEY, name TEXT UNIQUE COLLATE NOCASE)');
  }

  /** Counts attempts from one address, so codes can't be guessed. Returns false when there have been too many. */
  allow(ip: string): boolean {
    const now = Date.now();
    if (this.tries.size > 5000) for (const [k, v] of this.tries) if (v.until < now) this.tries.delete(k);
    const t = this.tries.get(ip);
    if (!t || t.until < now) {
      this.tries.set(ip, { n: 1, until: now + WINDOW });
      return true;
    }
    return ++t.n <= TRIES;
  }

  /** False if another garage on this server already has the name. */
  register(gid: string, name: string): boolean {
    return this.ctx.storage.sql.exec('INSERT OR IGNORE INTO garages VALUES (?,?) RETURNING gid', gid, name).toArray().length > 0;
  }
  find(name: string): string | null {
    return (this.ctx.storage.sql.exec('SELECT gid FROM garages WHERE name = ?', name).toArray()[0]?.gid as string) ?? null;
  }
  forget(gid: string) {
    this.ctx.storage.sql.exec('DELETE FROM garages WHERE gid = ?', gid);
    this.ctx.storage.sql.exec('DELETE FROM codes WHERE gid = ?', gid);
  }

  issue(t: Ticket): { code: string; dies: number } {
    const sql = this.ctx.storage.sql, dies = Date.now() + LIFE;
    sql.exec('DELETE FROM codes WHERE dies < ?', Date.now());
    if (t.vid) sql.exec('DELETE FROM codes WHERE gid = ? AND vid = ?', t.gid, t.vid);
    const code = randomCode(8);
    sql.exec('INSERT INTO codes VALUES (?,?,?,?,?)', code, t.gid, t.kind, t.vid, dies);
    return { code, dies };
  }

  /** Each code works once. Says 'name', and keeps the code, if a person joining hasn't given their name yet. */
  redeem(code: string, named: boolean): Ticket | 'name' | null {
    const sql = this.ctx.storage.sql;
    const row = sql.exec('SELECT gid, kind, vid FROM codes WHERE code = ? AND dies > ?', code, Date.now()).toArray()[0];
    if (!row) return null;
    if (row.kind === 'member' && !named) return 'name';
    sql.exec('DELETE FROM codes WHERE code = ?', code);
    return { gid: row.gid as string, kind: row.kind as Ticket['kind'], vid: row.vid as string | null };
  }
}
