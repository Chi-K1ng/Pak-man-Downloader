// Serves a folder the ways real video servers behave: node server.mjs <folder>
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';

const root = process.argv[2];
const failed = new Set();

http
  .createServer((req, res) => {
    const u = new URL(req.url, 'http://x');
    const [, mode, name] = u.pathname.split('/');
    const file = path.join(root, path.basename(name ?? ''));
    if (!name || !fs.existsSync(file)) return res.writeHead(404).end();
    const size = fs.statSync(file).size;
    const range = mode === 'query' ? u.searchParams.get('range') : /bytes=(.+)/.exec(req.headers.range ?? '')?.[1];
    if (mode === 'plain' || !range) {
      res.writeHead(200, { 'Content-Length': size });
      return fs.createReadStream(file).pipe(res);
    }
    const [start, wanted] = range.split('-').map(Number);
    if (start >= size) return res.writeHead(416).end();
    const end = Math.min(wanted, size - 1);
    if (mode === 'flaky' && end > 0 && !failed.has(start)) {
      failed.add(start);
      return res.writeHead(503).end();
    }
    res.writeHead(mode === 'query' ? 200 : 206, {
      'Content-Length': end - start + 1,
      ...(mode === 'query' ? {} : { 'Content-Range': `bytes ${start}-${end}/${size}` }),
    });
    fs.createReadStream(file, { start, end }).pipe(res);
  })
  .listen(8787, '127.0.0.1');
