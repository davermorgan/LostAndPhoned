export class Refused extends Error {
  constructor(public status: number, message: string) { super(message); }
}

// No 0/O, 1/I/L or U, so a code can be read aloud and typed on a small keyboard.
const ALPHABET = '23456789ABCDEFGHJKMNPQRSTVWXYZ';

export function randomCode(length: number): string {
  let out = '';
  while (out.length < length) {
    for (const b of crypto.getRandomValues(new Uint8Array(length * 2))) {
      if (b < 240 && out.length < length) out += ALPHABET[b % 30]; // 240 = 8 * 30, so every character is equally likely
    }
  }
  return out;
}

export const groups = (code: string) => code.match(/.{1,4}/g)!.join('-');
export const cleanCode = (v: unknown) => String(v ?? '').toUpperCase().replace(/[^0-9A-Z]/g, '');

export async function sha(text: string): Promise<string> {
  const d = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text));
  return [...new Uint8Array(d)].map(b => b.toString(16).padStart(2, '0')).join('');
}

export function text(v: unknown, max: number, what: string): string {
  const s = typeof v === 'string' ? v.replace(/[\u0000-\u001f\u007f]/g, ' ').trim() : '';
  if (!s) throw new Refused(400, `${what} is missing`);
  return s.slice(0, max);
}

export function num(v: unknown, lo: number, hi: number, what: string): number {
  if (typeof v !== 'number' || !Number.isFinite(v)) throw new Refused(400, `${what} isn't a number`);
  return Math.min(hi, Math.max(lo, v));
}

export const json = (body: unknown, status = 200) => Response.json(body, { status });
