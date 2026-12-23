// Local proof for PRO لاسلكي: simulated phones -> virtual weak network ->
// the REAL server core (radio-core.js, the same code server.js runs on UDP).
// This sandbox blocks UDP sockets (EPERM even on loopback), so datagrams are
// carried in-memory with the same loss/delay/throttle a weak link imposes.
// Audio is real Opus (opusscript), encoded/decoded like the app.
// Run: node test/simulate.js
const OpusScript = require('opusscript');
const { createRadioCore } = require('../radio-core');
const workers = require('../workers.json').workers;

const links = new Map(); // endpoint key -> Link (for core -> phone delivery)
let core;
function freshCore() { links.clear(); core = createRadioCore({
  workers, testCode: '123456', clientTimeoutMs: 20000,
  sendTo: (endpoint, buf) => {
    const link = links.get(endpoint.address + ':' + endpoint.port);
    if (link) link.deliverDown(Buffer.from(buf));
  },
}); }
freshCore();
let endpointSeq = 0;
let passed = 0, failed = 0;
function check(name, cond, extra = '') {
  if (cond) { passed++; console.log(`  PASS  ${name}`); }
  else { failed++; console.log(`  FAIL  ${name} ${extra}`); }
}
const sleep = ms => new Promise(r => setTimeout(r, ms));

// --- Virtual weak-network link (one per phone) -------------------------------
// Per direction: random loss, random delay, token-bucket throttle, blackout.
class Link {
  constructor(phone, { loss = 0, delayMin = 0, delayMax = 0, kbps = Infinity } = {}) {
    this.phone = phone;
    this.loss = loss; this.delayMin = delayMin; this.delayMax = delayMax;
    this.bytesPerSec = kbps * 1000 / 8;
    this.blackout = false;
    this.stats = { upBytes: 0, downBytes: 0, upDropped: 0, downDropped: 0 };
    this.nextUp = 0; this.nextDown = 0;
    this.endpoint = { address: 'phone-' + (++endpointSeq), port: 5000 + endpointSeq };
    links.set(this.endpoint.address + ':' + this.endpoint.port, this);
  }
  impair(buf, dir, deliver) {
    if (this.blackout || Math.random() < this.loss) {
      this.stats[dir + 'Dropped']++; return;
    }
    const wire = buf.length + 28; // + IP/UDP headers, honest on-wire size
    this.stats[dir + 'Bytes'] += wire;
    const now = Date.now();
    const key = dir === 'up' ? 'nextUp' : 'nextDown';
    const throttleWait = Math.max(0, this[key] - now);
    this[key] = Math.max(now, this[key]) + (wire / this.bytesPerSec) * 1000;
    const delay = this.delayMin + Math.random() * (this.delayMax - this.delayMin);
    setTimeout(deliver, delay + throttleWait);
  }
  sendUp(buf) { // phone -> server core
    const copy = Buffer.from(buf);
    this.impair(copy, 'up', () => core.receive(copy, this.endpoint));
  }
  deliverDown(buf) { // server core -> phone
    this.impair(buf, 'down', () => this.phone.onDatagram(buf));
  }
  close() { links.delete(this.endpoint.address + ':' + this.endpoint.port); }
}

// --- Simulated phone (mirrors the Android client's protocol logic) -----------
class Phone {
  constructor(label, linkOpts = {}) {
    this.label = label;
    this.link = new Link(this, linkOpts);
    this.cid = 0;
    this.pending = new Map();
    this.events = [];
    this.audioPkts = []; // {seq, cur, prev, at}
    this.clientId = null; this.token = null; this.channel = null;
    this.lastPongAt = 0; this.rtt = 0; this.rxLoss = 0;
  }
  onDatagram(buf) {
      const type = buf[0];
      if (type === 2) {
        const seq = buf.readUInt16BE(3);
        const flags = buf[5]; const curLen = buf[6];
        this.audioPkts.push({
          seq, at: Date.now(),
          cur: Buffer.from(buf.subarray(7, 7 + curLen)),
          prev: flags & 1 ? Buffer.from(buf.subarray(7 + curLen)) : null,
        });
        return;
      }
      let msg; try { msg = JSON.parse(buf.subarray(1).toString()); } catch { return; }
      if (type === 4) { // pong + state snapshot
        this.lastPongAt = Date.now();
        this.rtt = this.lastPongAt - msg.ts;
        this.state = msg;
        return;
      }
      if (msg.t === 'ack' && this.pending.has(msg.cid)) {
        this.pending.get(msg.cid)(msg);
        this.pending.delete(msg.cid);
      } else this.events.push(msg);
  }
  raw(buf) { this.link.sendUp(buf); }
  // Reliable control over UDP: ack + retry every 400ms (same as the app).
  control(obj, timeout = 8000) {
    const cid = ++this.cid;
    const payload = Buffer.concat([Buffer.from([1]),
      Buffer.from(JSON.stringify({ ...obj, cid }))]);
    return new Promise((resolve, reject) => {
      const started = Date.now();
      this.pending.set(cid, resolve);
      const timer = setInterval(() => {
        if (!this.pending.has(cid)) return clearInterval(timer);
        if (Date.now() - started > timeout) {
          clearInterval(timer); this.pending.delete(cid);
          reject(new Error(`${this.label}: control ${obj.t} timeout`));
        } else this.raw(payload);
      }, 400);
      this.raw(payload);
    });
  }
  ping() {
    this.raw(Buffer.concat([Buffer.from([3]),
      Buffer.from(JSON.stringify({ t: 'ping', ts: Date.now(), rxLoss: this.rxLoss, rtt: this.rtt }))]));
  }
  startPings(ms = 1000) { this.pingTimer = setInterval(() => this.ping(), ms); this.ping(); }
  async auth(phone, code) {
    const r = await this.control({ t: 'auth', phone, code });
    if (r.ok) { this.clientId = r.clientId; this.token = r.token; this.role = r.role; this.name = r.name; }
    return r;
  }
  async authToken() {
    const r = await this.control({ t: 'auth', token: this.token });
    if (r.ok) { this.clientId = r.clientId; this.token = r.token; }
    return r;
  }
  async join(channel) {
    const r = await this.control({ t: 'join', channel });
    if (r.ok) this.channel = channel;
    return r;
  }
  sendAudio(seq, cur, prev) {
    const head = Buffer.alloc(7);
    head[0] = 2; head.writeUInt16BE(this.clientId, 1); head.writeUInt16BE(seq, 3);
    head[5] = prev ? 1 : 0; head[6] = cur.length;
    this.raw(prev ? Buffer.concat([head, cur, prev]) : Buffer.concat([head, cur]));
  }
  close() { clearInterval(this.pingTimer); this.link.close(); }
}

// Speech-like test signal: 200ms voiced syllable bursts (formant-weighted
// harmonics, pitch changes per syllable) with 130ms gaps, 16kHz.
function makeSpeech(seconds) {
  const sr = 16000, n = sr * seconds, pcm = new Float32Array(n);
  let phase = 0;
  for (let i = 0; i < n; i++) {
    const t = i / sr, cyc = t % 0.33, syl = Math.floor(t / 0.33);
    const f0 = 110 + ((syl * 37) % 60);
    phase += 2 * Math.PI * f0 / sr;
    if (cyc < 0.20) {
      const env = Math.sin(Math.PI * cyc / 0.20);
      let v = 0;
      for (let h = 1; h <= 12; h++) {
        const f = f0 * h;
        const form = Math.exp(-((f - 730) ** 2) / (2 * 180 ** 2))
          + 0.7 * Math.exp(-((f - 1090) ** 2) / (2 * 220 ** 2)) + 0.25;
        v += form / h * Math.sin(h * phase);
      }
      pcm[i] = env * v * 0.35;
    }
  }
  return pcm;
}
function encodeAll(pcm, bitrate) {
  const enc = new OpusScript(16000, 1, OpusScript.Application.VOIP);
  enc.setBitrate(bitrate);
  try { enc.encoderCTL(4006, 0); } catch {} // OPUS_SET_VBR=0: constant rate
  const frames = [];
  for (let off = 0; off + 320 <= pcm.length; off += 320) {
    const buf = Buffer.alloc(640);
    for (let i = 0; i < 320; i++) {
      buf.writeInt16LE(Math.max(-32768, Math.min(32767, Math.round(pcm[off + i] * 32767))), i * 2);
    }
    frames.push(enc.encode(buf, 320));
  }
  return frames;
}
// Receiver reconstruction with jitter deadline + redundancy recovery + PLC.
function reconstruct(pkts, totalFrames, jitterMs) {
  const bySeq = new Map();
  let firstAt = Infinity, firstSeq = Infinity;
  for (const p of pkts) {
    if (p.at < firstAt) { firstAt = p.at; firstSeq = p.seq; }
  }
  for (const p of pkts) {
    const deadline = firstAt + (p.seq - firstSeq) * 20 + jitterMs;
    if (p.at <= deadline && !bySeq.has(p.seq)) bySeq.set(p.seq, p.cur);
  }
  let recovered = 0;
  for (const p of pkts) {
    if (!p.prev) continue;
    const prevSeq = p.seq - 1;
    const prevDeadline = firstAt + (prevSeq - firstSeq) * 20 + jitterMs;
    if (p.at <= prevDeadline && prevSeq >= 0 && !bySeq.has(prevSeq)) {
      bySeq.set(prevSeq, p.prev); recovered++;
    }
  }
  const dec = new OpusScript(16000, 1);
  const out = new Float32Array(totalFrames * 320);
  let concealed = 0, last = new Float32Array(320);
  for (let s = 0; s < totalFrames; s++) {
    const pkt = bySeq.get(s);
    if (pkt) {
      const pcm = dec.decode(pkt);
      for (let i = 0; i < 320; i++) last[i] = pcm.readInt16LE(i * 2) / 32768;
    } else { // PLC: repeat last frame, faded (codec PLC does similar on phone)
      concealed++;
      for (let i = 0; i < 320; i++) last[i] *= 0.92;
    }
    out.set(last, s * 320);
  }
  return { pcm: out, received: bySeq.size, recovered, concealed };
}
// Intelligibility proxy: correlation of the 20ms RMS loudness envelope.
// (Waveform SNR is meaningless for a perceptual codec at 6-16kbps: Opus
// preserves what speech sounds like, not sample-by-sample phase.)
function envelopeCorr(orig, recon) {
  const frames = Math.floor(orig.length / 320);
  const a = [], b = [];
  for (let f = 2; f < frames - 2; f++) {
    let sa = 0, sb = 0;
    for (let i = 0; i < 320; i++) {
      sa += orig[f * 320 + i] ** 2;
      sb += (recon[f * 320 + i] || 0) ** 2;
    }
    a.push(Math.sqrt(sa / 320)); b.push(Math.sqrt(sb / 320));
  }
  // Codec + jitter buffer add a constant delay; align envelopes over a few
  // frames before correlating (constant delay does not hurt intelligibility).
  let best = -1;
  for (let lag = -6; lag <= 6; lag++) {
    const pairs = [];
    for (let i = 6; i < a.length - 6; i++) pairs.push([a[i], b[i + lag]]);
    const ma = pairs.reduce((x, p) => x + p[0], 0) / pairs.length;
    const mb = pairs.reduce((x, p) => x + p[1], 0) / pairs.length;
    let num = 0, da = 0, db = 0;
    for (const [x, y] of pairs) {
      num += (x - ma) * (y - mb); da += (x - ma) ** 2; db += (y - mb) ** 2;
    }
    best = Math.max(best, num / Math.sqrt(da * db));
  }
  return best;
}

async function main() {
  console.log('Server core loaded (same code as UDP server.js); virtual network\n');

  try {
    // ================= [1] Basic behaviour, good network =====================
    console.log('[1] Login / roles / floor lock / isolation (direct, no impairment)');
    const ahmed = new Phone('أحمد');
    const mahmoud = new Phone('محمود');
    const hassan = new Phone('حسن');
    const stranger = new Phone('غريب');

    check('unregistered number rejected',
      !(await stranger.auth('01999999999', '123456')).ok);
    check('wrong code rejected', !(await mahmoud.auth('01000000002', '000000')).ok);
    const mAuth = await mahmoud.auth('01000000002', '123456');
    check('worker logs in; channels = general,project only',
      mAuth.ok && mAuth.channels.map(c => c.id).join(',') === 'general,project');
    const aAuth = await ahmed.auth('+201000000001', '123456');
    check('supervisor logs in; all 3 channels',
      aAuth.ok && aAuth.channels.length === 3);
    await hassan.auth('01000000004', '123456');

    await ahmed.join('general'); await mahmoud.join('general'); await hassan.join('project');
    const grant = await ahmed.control({ t: 'ptt_start' });
    check('first speaker gets floor; tier on good net = 16kbps',
      grant.ok && grant.tier.bitrate === 16000, JSON.stringify(grant.tier));
    const busy = await mahmoud.control({ t: 'ptt_start' });
    check('second speaker blocked (busy, speaker=أحمد)', !busy.ok && busy.speaker === 'أحمد');
    await sleep(200);
    check('speaker event reached other phone with name',
      mahmoud.events.some(e => e.t === 'speaker' && e.speaker === 'أحمد'));

    const frames16 = encodeAll(makeSpeech(1), 16000);
    mahmoud.audioPkts = []; hassan.audioPkts = [];
    for (let s = 0; s < frames16.length; s++) { ahmed.sendAudio(s, frames16[s], null); await sleep(5); }
    await sleep(300);
    check(`same-channel phone got ${mahmoud.audioPkts.length}/${frames16.length} audio packets`,
      mahmoud.audioPkts.length === frames16.length);
    check('other-channel phone got 0 (isolation)', hassan.audioPkts.length === 0);

    mahmoud.audioPkts = []; ahmed.audioPkts = [];
    mahmoud.sendAudio(0, frames16[0], null); // no floor
    await sleep(250);
    check('audio without floor dropped by server', ahmed.audioPkts.length === 0);
    await ahmed.control({ t: 'ptt_stop' });

    check('worker denied supervisors channel by server',
      !(await mahmoud.join('supervisors')).ok);
    check('supervisor joins supervisors channel', (await ahmed.join('supervisors')).ok);
    await ahmed.join('general');

    // tier adaptation from receiver loss reports
    mahmoud.rxLoss = 10; mahmoud.ping(); await sleep(250);
    const weakGrant = await ahmed.control({ t: 'ptt_start' });
    check('receiver reporting 10% loss -> speaker tier drops to 6kbps+redundancy',
      weakGrant.tier.bitrate === 6000 && weakGrant.tier.redundancy === true,
      JSON.stringify(weakGrant.tier));
    await ahmed.control({ t: 'ptt_stop' });
    mahmoud.rxLoss = 0; mahmoud.ping();
    [ahmed, mahmoud, hassan, stranger].forEach(p => p.close());
    await sleep(300);

    // ================= [2] Weak network ======================================
    freshCore(); // fresh server state for the weak-net phase
    console.log('\n[2] WEAK NET: 64kbps throttle, 300-800ms RTT, 8% loss each way');
    const weak = { loss: 0.08, delayMin: 150, delayMax: 400, kbps: 64 };
    const a2 = new Phone('أحمد-ضعيف', weak);
    const m2 = new Phone('محمود-ضعيف', weak);
    const t0 = Date.now();
    await a2.auth('01000000001', '123456');
    await m2.auth('01000000002', '123456');
    await a2.join('general'); await m2.join('general');
    a2.startPings(1000); m2.startPings(1000);
    console.log(`  login+join for both over weak net: ${Date.now() - t0}ms (control retries working)`);
    check('both phones logged in and joined over weak net', a2.channel === 'general' && m2.channel === 'general');

    const grant2 = await a2.control({ t: 'ptt_start' });
    check('floor granted over weak net', grant2.ok);
    const busyStart = Date.now();
    const busy2 = await m2.control({ t: 'ptt_start' });
    check(`busy-lock holds over weak net (answered in ${Date.now() - busyStart}ms)`,
      !busy2.ok && busy2.speaker === 'أحمد');

    // 4 seconds of voice at the weak tier: 8kbps Opus + previous-frame redundancy
    const speech = makeSpeech(4);
    const frames8 = encodeAll(speech, 8000);
    const avgFrame = frames8.reduce((a, f) => a + f.length, 0) / frames8.length;
    m2.audioPkts = [];
    const sendStart = Date.now();
    for (let s = 0; s < frames8.length; s++) {
      a2.sendAudio(s, frames8[s], s > 0 ? frames8[s - 1] : null);
      const wait = sendStart + (s + 1) * 20 - Date.now();
      if (wait > 0) await sleep(wait);
    }
    await sleep(1500); // let late packets land
    const rec = reconstruct(m2.audioPkts, frames8.length, 500);
    const audible = ((frames8.length - rec.concealed) / frames8.length * 100).toFixed(1);
    const envCorr = envelopeCorr(speech, rec.pcm);
    const wireKbps = (a2.link.stats.upBytes * 8 / (frames8.length * 0.02) / 1000).toFixed(1);
    console.log(`  sent ${frames8.length} frames (avg Opus frame ${avgFrame.toFixed(0)}B @8kbps + redundancy)`);
    console.log(`  receiver: ${rec.received} frames playable, ${rec.recovered} of them recovered by redundancy, ${rec.concealed} concealed by PLC`);
    console.log(`  audible frames ${audible}% | loudness-envelope correlation vs original ${envCorr.toFixed(3)} | speaker uplink delivered ~${wireKbps} kbps on-wire`);
    check('>=90% of voice frames audible after recovery+PLC on weak net',
      rec.concealed / frames8.length <= 0.10, `concealed=${rec.concealed}`);
    check('speech envelope correlation > 0.85 (words/rhythm survive weak net)', envCorr > 0.85, `corr=${envCorr.toFixed(3)}`);
    await a2.control({ t: 'ptt_stop' });
    check('phones stayed connected through weak-net talk (pongs flowing)',
      Date.now() - m2.lastPongAt < 3000 && m2.state && m2.state.count === 2,
      JSON.stringify(m2.state));

    // ================= [3] Drop + reconnect ==================================
    console.log('\n[3] Coverage drop and reconnect (no re-typing anything)');
    m2.link.blackout = true; // محمود enters a dead zone
    const dropAt = Date.now();
    await sleep(3500);
    const detectedMs = Date.now() - m2.lastPongAt;
    console.log(`  no pong for ${detectedMs}ms during blackout -> LCD would show «بيعيد الاتصال»`);
    m2.link.blackout = false; // coverage returns
    const restoreAt = Date.now();
    while (m2.lastPongAt < restoreAt && Date.now() - restoreAt < 6000) await sleep(100);
    const recoverMs = Date.now() - restoreAt;
    console.log(`  state resynced via pong ${recoverMs}ms after coverage returned; channel=${m2.state.channel} count=${m2.state.count}`);
    check('auto-recovery after blackout, same channel, no re-login',
      m2.lastPongAt >= restoreAt && m2.state.channel === 'general');
    void dropAt;

    // App killed / IP changed: brand-new socket+proxy, token + rejoin only.
    const savedToken = m2.token;
    m2.close();
    const m3 = new Phone('محمود-رجع', { loss: 0.05, delayMin: 100, delayMax: 300, kbps: 64 });
    m3.token = savedToken;
    const reStart = Date.now();
    const reAuth = await m3.authToken();
    const reJoin = await m3.join('general');
    const reMs = Date.now() - reStart;
    console.log(`  fresh socket (new IP) + token auth + rejoin: ${reMs}ms over weak net`);
    check('remembered session restored on new connection without code',
      reAuth.ok && reJoin.ok && reAuth.name === 'محمود');
    const grant3 = await m3.control({ t: 'ptt_start' });
    check('can talk immediately after reconnect', grant3.ok);
    await m3.control({ t: 'ptt_stop' });

    [a2, m3].forEach(p => p.close());

    // ================= [4] Private channels ==================================
    console.log('\n[4] Private: team (admin-only) + 1-to-1 (anyone to anyone)');
    freshCore();
    const adm = new Phone('أحمد-إدارة');
    const w1 = new Phone('محمود-خاص');
    const w2 = new Phone('حسن-خاص');
    const sup = new Phone('سامي-خاص');
    await adm.auth('01000000001','123456');
    await w1.auth('01000000002','123456');
    await w2.auth('01000000004','123456');
    check('admin role for Ahmed', adm.role === 'admin');

    const wCreate = await w1.control({t:'create_team',label:'فريق سري',members:['01000000002','01000000004']});
    check('worker CANNOT create private team channel', !wCreate.ok);

    const created = await adm.control({t:'create_team',label:'فريق الإيبوكسي',members:['01000000001','01000000002']});
    check('admin creates private team channel', created.ok && !!created.channel.id);
    const teamId = created.channel.id;
    const w1Ch = await w1.control({t:'my_channels'});
    const w2Ch = await w2.control({t:'my_channels'});
    check('member sees the private team in his list',
      w1Ch.channels.some(c=>c.id===teamId));
    check('non-member does NOT see the private team at all',
      !w2Ch.channels.some(c=>c.id===teamId));
    check('non-member join rejected by server', !(await w2.join(teamId)).ok);

    await adm.join(teamId); await w1.join(teamId); await w2.join('general');
    await adm.control({t:'ptt_start'});
    w1.audioPkts=[]; w2.audioPkts=[];
    for(let i=0;i<10;i++){ adm.sendAudio(i,frames16[i],null); await sleep(5); }
    await sleep(300);
    check('team audio reaches member (10/10)', w1.audioPkts.length===10);
    check('team audio inaudible to non-member (0)', w2.audioPkts.length===0);
    await adm.control({t:'ptt_stop'});

    const upd = await adm.control({t:'update_team',channel:teamId,members:['01000000001']});
    await sleep(250);
    check('admin removes member -> he is kicked out live',
      upd.ok && w1.events.some(e=>e.t==='kicked'&&e.channel===teamId));
    check('removed member cannot rejoin', !(await w1.join(teamId)).ok);
    check('worker cannot delete team channel',
      !(await w1.control({t:'delete_team',channel:teamId})).ok);
    check('admin deletes team channel',
      (await adm.control({t:'delete_team',channel:teamId})).ok);

    // 1-to-1: offline recipient reported clearly
    const dmOffline = await w1.control({t:'open_dm',phone:'01000000003'});
    check('DM to offline person -> online=false (LCD: غير متصل)',
      dmOffline.ok && dmOffline.online===false);

    // 1-to-1 worker <-> worker (Ahmed: anyone to anyone)
    await w2.join('general'); w2.startPings(500);
    const dm = await w1.control({t:'open_dm',phone:'01000000004'});
    check('worker opens 1-to-1 with another worker', dm.ok && dm.online===true);
    await sleep(300);
    check('recipient gets invite alert naming the caller',
      w2.events.some(e=>e.t==='dm_invite'&&e.from==='محمود'&&e.channel===dm.channel));
    w2.ping(); await sleep(250);
    check('recipient NOT hijacked out of his channel',
      w2.state && w2.state.channel==='general');
    await w1.join(dm.channel); await w2.join(dm.channel); await adm.join('general');
    await w1.control({t:'ptt_start'});
    w2.audioPkts=[]; adm.audioPkts=[];
    for(let i=0;i<10;i++){ w1.sendAudio(i,frames16[i],null); await sleep(5); }
    await sleep(300);
    check('1-to-1 audio reaches only the other person (10/10)', w2.audioPkts.length===10);
    check('1-to-1 audio inaudible to third party on general (0)', adm.audioPkts.length===0);
    await w1.control({t:'ptt_stop'});

    await sup.auth('01000000003','123456');
    check('third party guessing DM id still rejected by server',
      !(await sup.join(dm.channel)).ok);

    // reconnect straight back into the same private channel
    const w2Token = w2.token; w2.close();
    const w2b = new Phone('حسن-رجع-خاص');
    w2b.token = w2Token;
    const reDmAuth = await w2b.authToken();
    const reDmJoin = await w2b.join(dm.channel);
    check('auto-reconnect back into same 1-to-1 channel',
      reDmAuth.ok && reDmJoin.ok && reDmJoin.label==='محمود');
    [adm,w1,sup,w2b].forEach(p=>p.close());
  } finally {
    // in-memory core: nothing to kill
  }

  console.log(`\nResult: ${passed} passed, ${failed} failed`);
  process.exit(failed ? 1 : 0);
}

main().catch(e => { console.error('TEST ERROR:', e); process.exit(1); });
