import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');
const port = Number(process.env.PORT || 3000);

const htmlPath = path.join(__dirname, 'index.html');
const wavPath = path.join(rootDir, 'app/src/main/res/raw/fallback_alarm.wav');

const server = http.createServer((req, res) => {
  const urlPath = (req.url || '/').split('?')[0];

  if (urlPath === '/fallback_alarm.wav') {
    if (!fs.existsSync(wavPath)) {
      res.writeHead(404);
      res.end('Not found');
      return;
    }
    res.writeHead(200, {
      'Content-Type': 'audio/wav',
      'Cache-Control': 'no-cache',
    });
    fs.createReadStream(wavPath).pipe(res);
    return;
  }

  if (urlPath === '/' || urlPath === '/index.html') {
    const html = fs.readFileSync(htmlPath, 'utf-8');
    res.writeHead(200, {
      'Content-Type': 'text/html; charset=utf-8',
      'Cache-Control': 'no-cache',
    });
    res.end(html);
    return;
  }

  res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
  res.end('Not found');
});

server.listen(port, '0.0.0.0', () => {
  console.log(`HA Extended Alarm Clock Echo Show 5 Preview läuft auf http://0.0.0.0:${port}`);
});
