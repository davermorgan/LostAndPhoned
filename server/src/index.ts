import { Codes } from './codes';
import { Garage } from './garage';
import { cleanCode, json, randomCode, Refused, sha, text } from './util';

export { Codes, Garage };

export interface Env {
  GARAGE: DurableObjectNamespace<Garage>;
  CODES: DurableObjectNamespace<Codes>;
  /** Needed to start a garage, so strangers can't use this server. Also recovers any garage on it. */
  SETUP_CODE?: string;
  MINUTE_MS?: string;
}

const ID = 10; // characters in a garage ID

const CORS = {
  'access-control-allow-origin': '*',
  'access-control-allow-methods': 'GET, POST, PUT, PATCH, DELETE',
  'access-control-allow-headers': 'authorization, content-type',
  'access-control-max-age': '86400',
};

export default {
  async fetch(req, env): Promise<Response> {
    if (req.method === 'OPTIONS') return new Response(null, { status: 204, headers: CORS });
    let res: Response;
    try {
      res = await route(req, env);
    } catch (e) {
      // Errors thrown inside a Durable Object arrive here as plain errors with these fields.
      const { status, message } = e as Refused;
      if (typeof status !== 'number') console.error('request failed', message);
      res = typeof status === 'number' ? json({ error: message }, status) : json({ error: 'Something went wrong on the server' }, 500);
    }
    if (res.status === 101) return res;
    res = new Response(res.body, res);
    for (const [k, v] of Object.entries(CORS)) res.headers.set(k, v);
    res.headers.set('cache-control', 'no-store');
    return res;
  },
} satisfies ExportedHandler<Env>;

async function route(req: Request, env: Env): Promise<Response> {
  const url = new URL(req.url);
  if (url.pathname === '/') return new Response('Lost & Phoned server is running.\n');
  if (!url.pathname.startsWith('/v1/')) throw new Refused(404, 'No such address');
  const garage = (gid: string) => env.GARAGE.get(env.GARAGE.idFromName(gid));

  if (req.method === 'POST' && ['/v1/garages', '/v1/join', '/v1/recover'].includes(url.pathname)) {
    const codes = env.CODES.get(env.CODES.idFromName('codes'));
    if (!(await codes.allow(req.headers.get('cf-connecting-ip') ?? 'local'))) throw new Refused(429, 'Too many tries. Wait 10 minutes.');
    const b = (await req.json().catch(() => ({}))) as Record<string, unknown>;

    const setup = async () => {
      if (!env.SETUP_CODE) throw new Refused(403, 'Set SETUP_CODE on the server first');
      if ((await sha(String(b.setup ?? '').trim())) !== (await sha(env.SETUP_CODE.trim()))) throw new Refused(403, "That setup code isn't right");
    };
    if (url.pathname === '/v1/garages') {
      await setup();
      const gid = randomCode(ID), name = text(b.name, 30, 'The garage name'), person = text(b.person, 30, 'Your name');
      if (!(await codes.register(gid, name))) throw new Refused(409, 'This server already has a garage with that name');
      return json({ role: 'viewer', ...(await garage(gid).create(gid, name, person)) });
    }
    if (url.pathname === '/v1/recover') {
      const person = text(b.person, 30, 'Your name');
      if (b.setup !== undefined) {
        await setup();
        const gid = await codes.find(text(b.name, 30, 'The garage name'));
        if (!gid) throw new Refused(404, "This server doesn't have a garage with that name");
        return json(await garage(gid).recover(null, person));
      }
      const c = cleanCode(b.code);
      if (c.length !== ID + 20) throw new Refused(404, "That recovery code isn't right");
      return json(await garage(c.slice(0, ID)).recover(c.slice(ID), person));
    }
    const code = cleanCode(b.code);
    // Look before using the code up, so forgetting a name doesn't waste it.
    const t = await codes.redeem(code, typeof b.person === 'string' && b.person.trim() !== '');
    if (t === null) throw new Refused(404, "That code isn't valid or has expired");
    if (t === 'name') return json({ needName: true });
    return json(await garage(t.gid).join(t.kind, t.vid, String(b.person ?? '')));
  }

  // WebSockets in a browser can't send an Authorization header, so they pass the token as a protocol name.
  const token = req.headers.get('authorization')?.replace(/^Bearer /, '')
    ?? req.headers.get('sec-websocket-protocol')?.split(',').map(s => s.trim()).find(s => s.includes('.')) ?? '';
  const dot = token.indexOf('.');
  if (dot !== ID) throw new Refused(401, "This phone isn't signed in");
  const inner = new Request(req);
  inner.headers.delete('authorization');
  inner.headers.set('x-lp-secret', token.slice(dot + 1));
  return garage(token.slice(0, dot)).fetch(inner);
}
