// RoverCam web viewer: mode Lokal (MJPEG dari HP kamera) dan Online (WebRTC via Firebase), plus auto switching.
const C = window.ROVER_CONFIG || {};
const qs = new URLSearchParams(location.search);
const roverId = qs.get('rover') || C.roverId || 'rover-01';
const fbConf = parseFb(C.firebase || C.firebaseText);
const iceServers = (C.iceServers && C.iceServers.length) ? C.iceServers : [{ urls: 'stun:stun.l.google.com:19302' }];
const FB_VER = '10.12.2';

const $ = (id) => document.getElementById(id);
const video = $('video'), img = $('img'), statusEl = $('status'), hintEl = $('hint'), modeSel = $('mode');
$('rid').textContent = roverId;

let selection = qs.get('mode') || store('rc-mode') || 'auto';
modeSel.value = selection;
modeSel.onchange = () => { selection = modeSel.value; store('rc-mode', selection); cooldown = {}; lastErr = ''; stopActive(); };
$('fs').onclick = () => (document.fullscreenElement ? document.exitFullscreen() : document.documentElement.requestFullscreen()).catch(() => {});
$('stage').onclick = () => $('bar').classList.toggle('hidden');
$('snap').onclick = snapshot;

let active = null, activeMode = null, since = 0, lastFrame = 0, gotFirst = false;
let cooldown = {}, lastProbe = 0, lastErr = '', rover = {}, watching = false, lastWatchTry = 0;

function store(k, v) { try { if (v === undefined) return localStorage.getItem(k); localStorage.setItem(k, v); } catch (e) { return null; } }

function parseFb(t) {
  if (!t) return null;
  if (typeof t === 'object') return t.apiKey && t.databaseURL ? t : null;
  const g = (k) => { const m = t.match(new RegExp(`["']?${k}["']?\\s*[:=]\\s*["']([^"']+)["']`)); return m ? m[1] : undefined; };
  const c = { apiKey: g('apiKey'), authDomain: g('authDomain'), databaseURL: g('databaseURL'), projectId: g('projectId'), appId: g('appId') };
  Object.keys(c).forEach((k) => c[k] === undefined && delete c[k]);
  return c.apiKey && c.databaseURL ? c : null;
}

// ---------- Firebase (dimuat hanya jika perlu, supaya mode lokal tetap jalan tanpa internet) ----------
let fbP = null;
function loadFb() {
  if (!fbConf) return Promise.reject(new Error('Firebase belum diatur di config.js'));
  if (!fbP) {
    fbP = (async () => {
      const base = `https://www.gstatic.com/firebasejs/${FB_VER}/`;
      const [a, au, d] = await Promise.all([import(base + 'firebase-app.js'), import(base + 'firebase-auth.js'), import(base + 'firebase-database.js')]);
      const app = a.initializeApp(fbConf, 'rovercam');
      await au.signInAnonymously(au.getAuth(app));
      return { ...d, db: d.getDatabase(app) };
    })();
    fbP.catch(() => { fbP = null; });
  }
  return fbP;
}

function watchRover() {
  lastWatchTry = Date.now();
  loadFb().then((F) => {
    watching = true;
    F.onValue(F.ref(F.db, `rovers/${roverId}/status`), (s) => { rover = s.val() || {}; rover._t = Date.now(); });
  }).catch((e) => { lastErr = 'Firebase: ' + e.message; });
}
const roverFresh = () => rover.online && Date.now() - (rover._t || 0) < 15000;

// ---------- target lokal ----------
function localBase() {
  if (C.local && C.local.sameOrigin) return location.origin;
  if (location.protocol !== 'http:') return null; // halaman https tidak boleh memuat http lokal (mixed content)
  const h = qs.get('host') || (C.local && C.local.host);
  if (h) return 'http://' + h.replace(/^https?:\/\//, '');
  if (rover.ip) return `http://${rover.ip}:${rover.port || 8080}`;
  return null;
}

// ---------- transport ----------
class LocalT {
  constructor(base) { this.base = base; this.label = 'Lokal ' + base.replace('http://', ''); }
  start() {
    img.style.display = 'block'; video.style.display = 'none';
    img.src = this.base + '/stream?t=' + Date.now();
    this.timer = setInterval(() => this.check(), 1000);
  }
  async check() {
    try {
      const r = await fetch(this.base + '/status', { cache: 'no-store', signal: AbortSignal.timeout(2500) });
      const j = await r.json();
      if (active !== this) return;
      rover.localStatus = j;
      if (img.naturalWidth > 0) { gotFirst = true; lastFrame = Date.now(); }
    } catch (e) { /* watchdog yang memutuskan */ }
  }
  stop() { clearInterval(this.timer); img.removeAttribute('src'); img.style.display = 'none'; }
}

class OnlineT {
  constructor() { this.label = 'Online (WebRTC)'; this.unsubs = []; this.stopped = false; }
  async start() {
    img.style.display = 'none'; video.style.display = 'block';
    try {
      const F = await loadFb();
      if (this.stopped) return;
      this.F = F;
      const sref = F.push(F.ref(F.db, `rovers/${roverId}/sessions`));
      this.sref = sref;
      const pc = new RTCPeerConnection({ iceServers });
      this.pc = pc;
      pc.addTransceiver('video', { direction: 'recvonly' });
      pc.ontrack = (e) => { video.srcObject = e.streams[0] || new MediaStream([e.track]); video.play().catch(() => {}); };
      pc.onconnectionstatechange = () => { if (pc.connectionState === 'failed') fail(this, 'WebRTC gagal tersambung (di 4G biasanya perlu TURN)'); };
      let offerWritten = false, remoteSet = false;
      const localPending = [], remotePending = [];
      const pushVc = (c) => F.push(F.child(sref, 'vc'), c);
      pc.onicecandidate = (e) => {
        if (!e.candidate) return;
        const c = { candidate: e.candidate.candidate, sdpMid: e.candidate.sdpMid || '0', sdpMLineIndex: e.candidate.sdpMLineIndex || 0 };
        offerWritten ? pushVc(c) : localPending.push(c);
      };
      const offer = await pc.createOffer();
      await pc.setLocalDescription(offer);
      if (this.stopped) return;
      F.onDisconnect(sref).remove();
      await F.update(sref, { offer: { type: 'offer', sdp: offer.sdp }, ts: F.serverTimestamp() });
      offerWritten = true;
      localPending.splice(0).forEach(pushVc);

      this.unsubs.push(F.onValue(F.child(sref, 'answer'), async (s) => {
        const v = s.val();
        if (!v || pc.currentRemoteDescription || this.stopped) return;
        try {
          await pc.setRemoteDescription({ type: 'answer', sdp: v.sdp });
          remoteSet = true;
          remotePending.splice(0).forEach((c) => pc.addIceCandidate(c).catch(() => {}));
        } catch (e) { fail(this, 'answer: ' + e.message); }
      }));
      this.unsubs.push(F.onChildAdded(F.child(sref, 'cc'), (s) => {
        const c = s.val();
        if (!c || !c.candidate) return;
        remoteSet ? pc.addIceCandidate(c).catch(() => {}) : remotePending.push(c);
      }));
      this.unsubs.push(F.onValue(F.child(sref, 'error'), (s) => { if (s.val()) fail(this, 'rover: ' + s.val()); }));

      let lastDecoded = 0;
      this.timer = setInterval(async () => {
        if (!this.pc) return;
        const stats = await this.pc.getStats();
        stats.forEach((r) => {
          if (r.type === 'inbound-rtp' && r.kind === 'video' && r.framesDecoded > lastDecoded) {
            lastDecoded = r.framesDecoded;
            if (active === this) { gotFirst = true; lastFrame = Date.now(); }
          }
        });
      }, 1000);
    } catch (e) { fail(this, e.message); }
  }
  stop() {
    this.stopped = true;
    clearInterval(this.timer);
    this.unsubs.forEach((u) => u());
    if (this.F && this.sref) { this.F.onDisconnect(this.sref).cancel(); this.F.remove(this.sref).catch(() => {}); }
    if (this.pc) this.pc.close();
    this.pc = null;
    video.srcObject = null; video.style.display = 'none';
  }
}

// ---------- auto switching ----------
const FIRST_TIMEOUT = { local: 6000, online: 20000 };

function canStart(m) { return m === 'local' ? !!localBase() : !!fbConf; }

function startMode(m) {
  if (!canStart(m)) return false;
  const t = m === 'local' ? new LocalT(localBase()) : new OnlineT();
  active = t; activeMode = m; since = Date.now(); gotFirst = false;
  t.start();
  return true;
}

function stopActive() { if (active) active.stop(); active = null; activeMode = null; gotFirst = false; }

function fail(t, reason) {
  if (active !== t) return;
  const m = activeMode;
  stopActive();
  lastErr = `${m}: ${reason}`;
  cooldown[m] = Date.now() + (selection === 'auto' ? 8000 : 3000);
}

function tick() {
  const now = Date.now();
  if (fbConf && !watching && now - lastWatchTry > 15000) watchRover();
  if (!active) {
    const order = selection === 'auto' ? ['local', 'online'] : [selection];
    for (const m of order) { if ((cooldown[m] || 0) > now) continue; if (startMode(m)) break; }
  } else {
    const limit = gotFirst ? 7000 : FIRST_TIMEOUT[activeMode];
    const ref = gotFirst ? lastFrame : since;
    if (now - ref > limit) fail(active, gotFirst ? 'stream terhenti' : 'tidak ada gambar (timeout)');
    else if (selection === 'auto' && activeMode === 'online' && gotFirst && localBase() && now - lastProbe > 10000) {
      lastProbe = now;
      const cur = active, base = localBase();
      fetch(base + '/status', { cache: 'no-store', signal: AbortSignal.timeout(1500) })
        .then((r) => { if (r.ok && active === cur) { stopActive(); startMode('local'); } }).catch(() => {});
    }
  }
  render();
}

function render() {
  const lines = [];
  lines.push(`Pilihan: ${selection} -> ${active ? active.label + (gotFirst ? ' (tampil)' : ' (menghubungkan...)') : 'mencari jalur...'}`);
  const st = rover.localStatus || rover;
  if (fbConf || rover.localStatus) lines.push(`Rover: ${roverFresh() || rover.localStatus ? 'online' : 'offline/tidak diketahui'} | baterai ${st.bat ?? '?'}% | jaringan ${st.net || '?'}`);
  if (!fbConf) lines.push('Firebase belum diatur: mode online tidak tersedia');
  if (lastErr) lines.push('Terakhir gagal: ' + lastErr);
  statusEl.textContent = lines.join('\n');
  if (location.protocol === 'https:' && rover.ip) {
    const u = `http://${rover.ip}:${rover.port || 8080}`;
    hintEl.innerHTML = `Satu WiFi dengan rover? Mode lokal (lebih cepat, tanpa internet) dibuka langsung di <a href="${u}">${u}</a>`;
  } else hintEl.textContent = '';
}

async function snapshot() {
  let url;
  if (activeMode === 'local') url = localBase() + '/snapshot.jpg';
  else if (video.videoWidth) {
    const c = document.createElement('canvas'); c.width = video.videoWidth; c.height = video.videoHeight;
    c.getContext('2d').drawImage(video, 0, 0); url = c.toDataURL('image/jpeg', 0.9);
  }
  if (!url) return;
  const a = document.createElement('a'); a.href = url; a.download = `rover-${Date.now()}.jpg`; a.click();
}

setInterval(tick, 1000);
tick();
