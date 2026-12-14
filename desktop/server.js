'use strict';
/*
 * XR·LITE — bridge between Behringer XR18 / XR16 / XR12 (OSC over UDP 10024)
 * and any web browser (Windows, Mac, Android, iPhone).
 * No dependencies. Run:  node server.js
 */
const dgram = require('dgram');
const http = require('http');
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const { exec } = require('child_process');

const HTTP_PORT = Number(process.env.PORT) || 8018;
const XR_PORT = 10024;
const PUBLIC = path.join(__dirname, 'public');
const CONFIG_FILE = process.env.XRLITE_CONFIG || path.join(__dirname, 'config.json');

const log = (...a) => console.log(new Date().toLocaleTimeString(), ...a);

/* ---------------- config (fixed mixer IP, PIN) ---------------- */
let config = { lockedIp: null, lockedName: null, pinSalt: null, pinHash: null, tokens: [] };
try { config = { ...config, ...JSON.parse(fs.readFileSync(CONFIG_FILE, 'utf8')) }; } catch { /* first run */ }
function saveConfig() {
  try { fs.writeFileSync(CONFIG_FILE, JSON.stringify(config, null, 2)); }
  catch (e) { log('Could not save config:', e.message); }
}
const hashPin = (pin, salt) => crypto.createHash('sha256').update(salt + ':' + pin).digest('hex');

/* ---------------- OSC ---------------- */
function oscString(s) {
  const b = Buffer.from(String(s), 'utf8');
  const len = b.length + 1;
  const out = Buffer.alloc(len + ((4 - (len % 4)) % 4));
  b.copy(out);
  return out;
}
function encode(address, args = []) {
  let tags = ',';
  const parts = [];
  for (const a of args) {
    if (a.type === 'i') { tags += 'i'; const b = Buffer.alloc(4); b.writeInt32BE(a.value | 0); parts.push(b); }
    else if (a.type === 'f') { tags += 'f'; const b = Buffer.alloc(4); b.writeFloatBE(a.value); parts.push(b); }
    else if (a.type === 's') { tags += 's'; parts.push(oscString(a.value)); }
  }
  return Buffer.concat([oscString(address), oscString(tags), ...parts]);
}
function readString(buf, off) {
  let end = off;
  while (end < buf.length && buf[end] !== 0) end++;
  const s = buf.toString('utf8', off, end);
  let next = end + 1;
  next += (4 - (next % 4)) % 4;
  return [s, next];
}
function decode(buf) {
  let [address, off] = readString(buf, 0);
  const args = [];
  if (off >= buf.length) return { address, args };
  let tags;
  [tags, off] = readString(buf, off);
  for (const t of tags.slice(1)) {
    if (t === 'i') { args.push(buf.readInt32BE(off)); off += 4; }
    else if (t === 'f') { args.push(buf.readFloatBE(off)); off += 4; }
    else if (t === 's') { let s; [s, off] = readString(buf, off); args.push(s); }
    else if (t === 'b') { const n = buf.readInt32BE(off); off += 4; args.push(buf.subarray(off, off + n)); off += n + ((4 - (n % 4)) % 4); }
    else break;
  }
  return { address, args };
}

/* ---------------- Mixer state ---------------- */
let status = 'searching';      // searching | connected
let mixer = null;              // {ip,name,model,fw,mac}
let manualIp = null;
let lastSeen = 0;
let state = {};
let meters = null, metersDirty = false;

const pad = n => String(n).padStart(2, '0');
function fxParAddresses(f) { const a = []; for (let p = 1; p <= 16; p++) a.push(`/fx/${f}/par/${pad(p)}`); return a; }
function allQueryAddresses() {
  const a = [];
  const strip = base => {
    a.push(`${base}/config/name`, `${base}/config/color`, `${base}/mix/fader`, `${base}/mix/on`, `${base}/mix/pan`);
    for (let i = 7; i <= 10; i++) a.push(`${base}/mix/${pad(i)}/level`);
    a.push(`${base}/eq/on`);
    for (let b = 1; b <= 4; b++) a.push(`${base}/eq/${b}/type`, `${base}/eq/${b}/f`, `${base}/eq/${b}/g`, `${base}/eq/${b}/q`);
  };
  for (let c = 1; c <= 16; c++) strip(`/ch/${pad(c)}`);
  strip('/rtn/aux');
  for (let f = 1; f <= 4; f++) a.push(`/rtn/${f}/mix/fader`, `/rtn/${f}/mix/on`, `/fx/${f}/type`, ...fxParAddresses(f));
  a.push('/lr/mix/fader', '/lr/mix/on');
  return a;
}

const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
sock.on('error', e => log('UDP error:', e.message));

function sendTo(ip, address, args) {
  const b = encode(address, args);
  sock.send(b, 0, b.length, XR_PORT, ip, err => { if (err && status === 'connected') log('send error', err.message); });
}
function send(address, args) { if (mixer) sendTo(mixer.ip, address, args); }

function lanAddresses() {
  const out = [];
  for (const list of Object.values(os.networkInterfaces())) {
    for (const i of list || []) {
      if ((i.family === 'IPv4' || i.family === 4) && !i.internal) out.push(i);
    }
  }
  return out;
}
function broadcastTargets() {
  if (config.lockedIp) return [config.lockedIp];               // fixed connection: talk only to this mixer
  const t = new Set(['255.255.255.255', '192.168.1.1']);       // 192.168.1.1 = XR18 in Access-Point mode
  for (const i of lanAddresses()) {
    const ip = i.address.split('.').map(Number), m = i.netmask.split('.').map(Number);
    t.add(ip.map((o, k) => (o | (~m[k] & 255))).join('.'));
  }
  if (manualIp) t.add(manualIp);
  return [...t];
}

function lookupMac(ip) {
  const cmd = process.platform === 'win32' ? `arp -a ${ip}` : `arp -n ${ip} 2>/dev/null || arp ${ip}`;
  exec(cmd, { timeout: 3000 }, (err, out) => {
    const m = String(out || '').match(/([0-9a-f]{1,2}[:-]){5}[0-9a-f]{1,2}/i);
    if (m && mixer && mixer.ip === ip) {
      mixer.mac = m[0].split(/[:-]/).map(x => x.padStart(2, '0')).join(':').toUpperCase();
      broadcast({ t: 'status', status, mixer, locked: config.lockedIp });
    }
  });
}

function setStatus(s) {
  status = s;
  broadcast({ t: 'status', status, mixer, locked: config.lockedIp });
}

function queryList(list) {
  let i = 0;
  const step = () => {
    for (let k = 0; k < 4 && i < list.length; k++, i++) send(list[i]);
    if (i < list.length) setTimeout(step, 5);
  };
  step();
}

function onConnect() {
  log(`✓ Connected to ${mixer.name} (${mixer.model} ${mixer.fw}) at ${mixer.ip}${config.lockedIp ? '  [fixed connection]' : ''}`);
  state = {};
  setStatus('connected');
  send('/xremote');
  send('/meters', [{ type: 's', value: '/meters/1' }]);
  queryList(allQueryAddresses());
  setTimeout(() => lookupMac(mixer && mixer.ip), 800);
}

sock.on('message', (buf, rinfo) => {
  let m;
  try { m = decode(buf); } catch { return; }
  if (m.address === '/xinfo') {
    if (config.lockedIp && rinfo.address !== config.lockedIp) return;   // ignore any other mixer
    if (status !== 'connected') {
      mixer = { ip: rinfo.address, name: m.args[1] || 'XR', model: m.args[2] || 'XR', fw: m.args[3] || '', mac: null };
      lastSeen = Date.now();
      onConnect();
    } else if (mixer && rinfo.address === mixer.ip) lastSeen = Date.now();
    return;
  }
  if (!mixer || rinfo.address !== mixer.ip) return;
  lastSeen = Date.now();
  if (m.address === '/meters/1') {
    const b = m.args[0];
    if (Buffer.isBuffer(b) && b.length >= 6) {
      const n = Math.min(b.readInt32LE(0), (b.length - 4) >> 1);
      const out = new Array(Math.max(0, n));
      for (let i = 0; i < n; i++) out[i] = Math.round((b.readInt16LE(4 + i * 2) / 256) * 10) / 10;
      meters = out; metersDirty = true;
    }
    return;
  }
  if (m.args.length) {
    state[m.address] = m.args[0];
    broadcast({ t: 'p', a: m.address, v: m.args[0] });
  }
});

// discovery + keepalive
setInterval(() => {
  if (status !== 'connected') for (const ip of broadcastTargets()) sendTo(ip, '/xinfo');
}, 1500);
setInterval(() => {
  if (status !== 'connected') return;
  send('/xinfo');
  send('/xremote');
  if (Date.now() - lastSeen > 10000) {
    log('✗ Lost connection to mixer — searching again…');
    mixer = null;
    setStatus('searching');
  }
}, 3000);
setInterval(() => { if (status === 'connected') send('/meters', [{ type: 's', value: '/meters/1' }]); }, 8000);
setInterval(() => {
  if (metersDirty && clients.size) { metersDirty = false; broadcast({ t: 'm', v: meters }); }
}, 66);

/* ---------------- HTTP + Server-Sent Events ---------------- */
const clients = new Map(); // id -> res
let nextId = 1;
function broadcast(msg) {
  const data = `data: ${JSON.stringify(msg)}\n\n`;
  for (const res of clients.values()) res.write(data);
}
setInterval(() => { for (const res of clients.values()) res.write(': ping\n\n'); }, 15000);

const ADDR_OK = /^\/(ch\/(0[1-9]|1[0-6])|rtn\/(aux|[1-4])|lr|fx\/[1-4])\/[a-z0-9\/]+$/;
const IP_OK = /^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$/;

function urls() { return lanAddresses().map(i => `http://${i.address}:${HTTP_PORT}`); }
function snapshot() { return { status, mixer, state, urls: urls(), locked: config.lockedIp, pinSet: !!config.pinHash }; }
function settings() {
  return {
    locked: config.lockedIp, lockedName: config.lockedName, pinSet: !!config.pinHash, mixer, status,
    lan: lanAddresses().map(i => ({ address: i.address, netmask: i.netmask })), urls: urls()
  };
}

// --- auth ---
let failures = 0, lockUntil = 0;
function tokenOf(req, url) { return req.headers['x-token'] || url.searchParams.get('t') || ''; }
function authed(req, url) {
  if (!config.pinHash) return true;
  const t = tokenOf(req, url);
  return !!t && config.tokens.includes(t);
}
function newToken() {
  const t = crypto.randomBytes(18).toString('hex');
  config.tokens.push(t);
  if (config.tokens.length > 60) config.tokens = config.tokens.slice(-60);
  saveConfig();
  return t;
}
function kickAll() { for (const res of clients.values()) res.end(); clients.clear(); }

function readBody(req) {
  return new Promise((resolve, reject) => {
    let d = '';
    req.on('data', c => { d += c; if (d.length > 1e5) req.destroy(); });
    req.on('end', () => { try { resolve(JSON.parse(d || '{}')); } catch (e) { reject(e); } });
  });
}
function json(res, code, obj) {
  res.writeHead(code, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
  res.end(JSON.stringify(obj));
}

const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.svg': 'image/svg+xml', '.json': 'application/json', '.webmanifest': 'application/manifest+json', '.ico': 'image/x-icon' };

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://x');
  const p0 = url.pathname;
  try {
    if (p0.startsWith('/api/')) {
      if (req.method === 'POST' && p0 === '/api/login') {
        const body = await readBody(req);
        if (!config.pinHash) return json(res, 200, { token: '' });
        if (Date.now() < lockUntil) return json(res, 429, { error: 'wait', wait: Math.ceil((lockUntil - Date.now()) / 1000) });
        if (hashPin(String(body.pin || ''), config.pinSalt) === config.pinHash) {
          failures = 0;
          log('✓ Device unlocked with PIN');
          return json(res, 200, { token: newToken() });
        }
        failures++;
        if (failures >= 5) { lockUntil = Date.now() + 30000; failures = 0; log('! 5 wrong PIN attempts — locked for 30 s'); }
        return json(res, 403, { error: 'wrong' });
      }
      if (!authed(req, url)) return json(res, 401, { auth: true });

      if (p0 === '/api/state') return json(res, 200, snapshot());
      if (p0 === '/api/events') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store', Connection: 'keep-alive', 'X-Accel-Buffering': 'no' });
        const id = nextId++;
        clients.set(id, res);
        res.write(`retry: 1500\n\ndata: ${JSON.stringify({ t: 'hello', id, ...snapshot() })}\n\n`);
        req.on('close', () => clients.delete(id));
        return;
      }
      if (req.method === 'POST' && p0 === '/api/set') {
        const body = await readBody(req);
        const items = Array.isArray(body.items) ? body.items.slice(0, 300) : [];
        const requery = new Set();
        for (const it of items) {
          if (typeof it.a !== 'string' || !ADDR_OK.test(it.a)) continue;
          let arg;
          if (it.type === 'i') arg = { type: 'i', value: Math.round(Number(it.v)) || 0 };
          else if (it.type === 's') arg = { type: 's', value: String(it.v).slice(0, 12) };
          else { const v = Math.max(0, Math.min(1, Number(it.v) || 0)); arg = { type: 'f', value: v }; }
          send(it.a, [arg]);
          state[it.a] = arg.value;
          const fx = it.a.match(/^\/fx\/([1-4])\/type$/);
          if (fx) requery.add(fx[1]);
          broadcast({ t: 'p', a: it.a, v: arg.value, src: body.src });
        }
        // the mixer loads default parameters on an FX type change: read them back
        for (const f of requery) setTimeout(() => queryList([`/fx/${f}/type`, ...fxParAddresses(f)]), 250);
        res.writeHead(204); return res.end();
      }
      if (p0 === '/api/settings' && req.method === 'GET') return json(res, 200, settings());
      if (p0 === '/api/settings' && req.method === 'POST') {
        const body = await readBody(req);
        let token;
        if ('lock' in body) {
          if (body.lock === false || body.lock === null) { config.lockedIp = null; config.lockedName = null; log('Fixed connection removed — auto-search on'); }
          else {
            const ip = String(body.lock === true ? (mixer && mixer.ip) : body.lock).trim();
            if (!IP_OK.test(ip)) return json(res, 400, { error: 'bad ip' });
            config.lockedIp = ip; config.lockedName = (mixer && mixer.ip === ip && mixer.name) || null;
            log('Fixed connection set to', ip);
            if (!mixer || mixer.ip !== ip) { mixer = null; setStatus('searching'); }
          }
        }
        if ('pin' in body) {
          const pin = String(body.pin || '');
          if (pin === '') { config.pinHash = null; config.pinSalt = null; config.tokens = []; log('PIN removed'); }
          else {
            if (!/^\d{4,8}$/.test(pin)) return json(res, 400, { error: 'pin must be 4-8 digits' });
            config.pinSalt = crypto.randomBytes(8).toString('hex');
            config.pinHash = hashPin(pin, config.pinSalt);
            config.tokens = [];
            token = newToken();
            log('PIN set — all other devices must enter it');
          }
        }
        saveConfig();
        if ('pin' in body) setTimeout(kickAll, 150);
        else broadcast({ t: 'status', status, mixer, locked: config.lockedIp });
        return json(res, 200, { ...settings(), token });
      }
      if (req.method === 'POST' && p0 === '/api/connect') {
        const body = await readBody(req);
        const ip = String(body.ip || '').trim();
        if (!IP_OK.test(ip)) return json(res, 400, { error: 'bad ip' });
        manualIp = ip; mixer = null; setStatus('searching');
        sendTo(ip, '/xinfo');
        log('Trying manual IP', ip);
        res.writeHead(204); return res.end();
      }
      if (req.method === 'POST' && p0 === '/api/refresh') {
        if (status === 'connected') queryList(allQueryAddresses());
        res.writeHead(204); return res.end();
      }
      return json(res, 404, { error: 'not found' });
    }
    // static
    let p = decodeURIComponent(p0);
    if (p === '/') p = '/index.html';
    const file = path.join(PUBLIC, path.normalize(p).replace(/^(\.\.[\/\\])+/, ''));
    if (!file.startsWith(PUBLIC)) { res.writeHead(403); return res.end(); }
    fs.readFile(file, (err, data) => {
      if (err) { res.writeHead(404); return res.end('not found'); }
      res.writeHead(200, { 'Content-Type': MIME[path.extname(file)] || 'application/octet-stream', 'Cache-Control': 'no-cache' });
      res.end(data);
    });
  } catch (e) {
    res.writeHead(500); res.end(String(e.message || e));
  }
});

sock.bind(0, () => {
  sock.setBroadcast(true);
  server.listen(HTTP_PORT, '0.0.0.0', () => {
    const local = `http://localhost:${HTTP_PORT}`;
    console.log('\n  ┌──────────────────────────────────────────────┐');
    console.log('  │  XR·LITE  —  simple mixer for Behringer XR18 │');
    console.log('  └──────────────────────────────────────────────┘');
    console.log(`\n  On this computer:   ${local}`);
    for (const u of urls()) console.log(`  Phone / tablet:     ${u}`);
    console.log(config.lockedIp ? `\n  Fixed connection: looking only for the mixer at ${config.lockedIp}` : '\n  Searching for the mixer on the network…');
    console.log(config.pinHash ? '  PIN protection: ON' : '  PIN protection: off (set one in Settings)');
    console.log('  (Ctrl+C to quit)\n');
    if (!process.env.NO_OPEN) {
      const cmd = process.platform === 'win32' ? `start "" "${local}"` : process.platform === 'darwin' ? `open "${local}"` : `xdg-open "${local}"`;
      exec(cmd, () => {});
    }
  });
});
server.on('error', e => {
  if (e.code === 'EADDRINUSE') console.log(`\n  Port ${HTTP_PORT} is busy — XR·LITE may already be running. Open http://localhost:${HTTP_PORT}\n`);
  else console.log(e);
  if (!process.versions.electron) process.exit(1);   // inside the desktop app: keep the window, use the running bridge
});
