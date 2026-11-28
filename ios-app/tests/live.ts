// Runs the real resolvers from Node, signed out:  node tests/live.ts <url>...
// Follows each result far enough to prove the file URL serves MP4 bytes.
import https from 'node:https';
import zlib from 'node:zlib';
import { Resolver, type Http, type HttpRequest, type Stream } from '../src/resolvers.ts';

const jar = new Map<string, Map<string, string>>();
const domain = (h: string) => h.split('.').slice(-2).join('.');
const isLoginHost = (h: string) => ['facebook.com', 'instagram.com', 'reddit.com'].includes(domain(h));

interface Raw { status: number; url: string; data: Buffer }

function raw(req: HttpRequest, maxBytes = Infinity, hops = 0): Promise<Raw> {
  const u = new URL(req.url);
  const cookies = [...(jar.get(domain(u.host)) ?? [])].map(([k, v]) => `${k}=${v}`).join('; ');
  const headers: Record<string, string> = { 'Accept-Encoding': 'gzip', ...req.headers };
  if (cookies) headers.Cookie = cookies;
  return new Promise((resolve, reject) => {
    const r = https.request(u, { method: req.method ?? 'GET', headers, timeout: 30000 }, (res) => {
      if (!isLoginHost(u.host)) {
        for (const c of res.headers['set-cookie'] ?? []) {
          const [k, ...v] = c.split(';')[0].split('=');
          const d = domain(u.host);
          if (!jar.has(d)) jar.set(d, new Map());
          jar.get(d)!.set(k, v.join('='));
        }
      }
      const status = res.statusCode ?? 0;
      if (res.headers.location && status >= 300 && status < 400 && hops < 10) {
        res.resume();
        resolve(raw({ ...req, url: new URL(res.headers.location, u).href }, maxBytes, hops + 1));
        return;
      }
      const body = res.headers['content-encoding'] === 'gzip' ? res.pipe(zlib.createGunzip()) : res;
      const parts: Buffer[] = [];
      let n = 0;
      const done = () => resolve({ status, url: req.url, data: Buffer.concat(parts) });
      body.on('data', (d: Buffer) => {
        parts.push(d);
        n += d.length;
        if (n >= maxBytes) {
          done();
          res.destroy();
        }
      });
      body.on('end', done);
      body.on('error', reject);
    });
    r.on('error', reject);
    r.on('timeout', () => r.destroy(new Error('timeout')));
    r.end(req.body);
  });
}

const http: Http = {
  send: async (q) => {
    const r = await raw(q);
    return { status: r.status, url: r.url, body: r.data.toString('utf8') };
  },
  isSignedIn: async () => false,
  cookieValue: async () => null,
};

async function probe(s: Stream): Promise<string> {
  const query = s.rangeMode === 'query';
  const headers: Record<string, string> = { ...s.headers, 'Accept-Encoding': 'identity' };
  if (!query) headers.Range = 'bytes=0-4095';
  const r = await raw({ url: query ? `${s.url}&range=0-4095` : s.url, headers }, 4096);
  const kind = r.data.toString('latin1', 4, 8) === 'ftyp' ? 'MP4' : 'NOT MP4';
  return `HTTP ${r.status} ${kind}${s.bytes ? ` ${s.bytes} bytes` : ''}`;
}

const resolver = new Resolver(http);
for (const url of process.argv.slice(2)) {
  console.log(url);
  try {
    const m = await resolver.resolve(url);
    console.log(`  ${m.site} ${m.quality} "${m.title.slice(0, 60)}"`);
    console.log('  video', await probe(m.video));
    if (m.audio) console.log('  audio', await probe(m.audio));
  } catch (e) {
    console.log('  FAILED', (e as Error).message);
  }
}
