{
const $ = i => document.getElementById(i), BLOCK = 16 << 20, LIMIT = 1 << 30, te = new TextEncoder();
const size = n => n < 1000 ? n + ' B' : n < 1e6 ? (n / 1e3).toFixed(1) + ' KB' : n < 1e9 ? (n / 1e6).toFixed(1) + ' MB' : (n / 1e9).toFixed(2) + ' GB';
const wasm = WebAssembly.compile(Uint8Array.from(atob(CRIMP_WASM), c => c.charCodeAt(0)));

// ---- workers: each job gets a fresh WebAssembly instance
function workerMain() {
  onmessage = async e => {
    const j = e.data;
    const run = async () => (await WebAssembly.instantiate(j.mod, { env: { tick: i => postMessage({ tick: i }) } })).exports;
    const unpack = async z => {
      const x = await run(), p = x.alloc(z.length), info = x.alloc(8); if (!p) throw Error('memory');
      new Uint8Array(x.memory.buffer).set(z, p);
      if (x.peek(p, z.length, info)) throw Error('damaged');
      const n = new DataView(x.memory.buffer).getUint32(info, true), o = x.alloc(n); if (n && !o) throw Error('memory');
      const r = x.unpack(p, o); if (r) throw Error(r === 2 ? 'memory' : 'damaged');
      return new Uint8Array(x.memory.buffer, o >>> 0, n).slice();
    };
    try {
      let out;
      if (j.op === 'pack') {
        const d = new Uint8Array(j.data), x = await run(), i = x.alloc(d.length), o = x.alloc(x.bound(d.length));
        if (!i || !o) throw Error('memory');
        new Uint8Array(x.memory.buffer).set(d, i);
        const n = x.pack(i, d.length, j.level, 22, j.x86 ? 1 : 0, o); if (!n) throw Error('memory');
        out = new Uint8Array(x.memory.buffer, o >>> 0, n >>> 0).slice();
        postMessage({ half: 1 });
        const back = await unpack(out);
        if (back.length !== d.length || back.some((v, k) => v !== d[k])) throw Error('selfcheck');
      } else out = await unpack(new Uint8Array(j.data));
      postMessage({ out: out.buffer }, [out.buffer]);
    } catch (err) { postMessage({ err: /damaged|selfcheck/.test(err.message) ? err.message : 'memory' }); }
  };
}
const src = URL.createObjectURL(new Blob(['(' + workerMain + ')()'], { type: 'text/javascript' }));
let run = 0, live = new Set();
function job(msg, tick) {
  return new Promise(async (ok, no) => {
    const w = new Worker(src); live.add(w); let base = 0;
    const end = () => { w.terminate(); live.delete(w); };
    w.onerror = () => { end(); no(Error('memory')); };
    w.onmessage = ({ data: m }) => {
      if (m.half) { base = msg.data0; tick(base); } else if ('tick' in m) tick(base + m.tick);
      else { end(); m.err ? no(Error(m.err)) : ok(new Uint8Array(m.out)); }
    };
    w.postMessage({ ...msg, mod: await wasm }, [msg.data]);
  });
}
async function pool(jobs, total, id) {
  const out = [], at = jobs.map(() => 0); let next = 0;
  const show = () => { if (id === run) progress(at.reduce((a, b) => a + b, 0) / total); };
  await Promise.all(Array.from({ length: Math.min(jobs.length, 4, navigator.hardwareConcurrency || 2) }, async () => {
    for (let i; (i = next++) < jobs.length;) {
      if (id !== run) throw Error('cancelled');
      const m = await jobs[i](); m.data0 = m.op === 'pack' ? m.data.byteLength : 0;
      out[i] = await job(m, v => { at[i] = v; show(); });
    }
  }));
  if (id !== run) throw Error('cancelled');
  return out;
}

// ---- archive
const le = (n, v) => { const b = new Uint8Array(n); for (let i = 0; i < n; i++) { b[i] = v % 256; v = Math.floor(v / 256); } return b; };
const cat = a => { const r = new Uint8Array(a.reduce((s, x) => s + x.length, 0)); let p = 0; for (const x of a) { r.set(x, p); p += x.length; } return r; };
const ext = s => { const m = /\.[^./]*$/.exec(s); return m ? m[0] : ''; };
const buf = b => b.arrayBuffer();
async function pack(files, level, id) {
  const seen = new Set();
  files = files.map(f => {
    let name = f.name; for (let k = 2; seen.has(name); k++) name = f.name.replace(/(\.[^.]*)?$/, ` (${k})$1`);
    seen.add(name); return { f, name };
  }).sort((a, b) => ext(a.name) < ext(b.name) ? -1 : ext(a.name) > ext(b.name) ? 1 : a.name < b.name ? -1 : 1);
  const table = cat([le(4, files.length), ...files.flatMap(({ f, name }) => { const n = te.encode(name); return [le(2, n.length), n, le(8, f.size)]; })]);
  const plan = [];
  for (const { f } of files) {
    const h = new Uint8Array(await buf(f.slice(0, 20))), x86 = (h[0] === 77 && h[1] === 90) || (h[0] === 127 && h[1] === 69 && h[2] === 76 && h[3] === 70 && (h[18] === 3 || h[18] === 62));
    for (let o = 0; o < f.size;) {
      let q = plan.at(-1); if (!q || q.n === BLOCK || q.x86 !== x86) plan.push(q = { n: 0, x86, p: [] });
      const l = Math.min(BLOCK - q.n, f.size - o); q.p.push(f.slice(o, o + l)); q.n += l; o += l;
    }
  }
  const total = files.reduce((s, x) => s + x.f.size, 0);
  const jobs = [async () => ({ op: 'pack', level: 1, data: table.buffer }), ...plan.map(q => async () => ({ op: 'pack', level, x86: q.x86, data: await buf(new Blob(q.p)) }))];
  const out = await pool(jobs, (total + table.length) * 2, id);
  return new Blob([Uint8Array.of(67, 82, 77, 80, 1, 0, 0, 0), ...out]);
}
async function unpack(blob, id) {
  const head = new Uint8Array(await buf(blob.slice(0, 8))); if (head[4] !== 1) throw Error('version');
  const bl = [];
  for (let at = 8; at < blob.size;) {
    const v = new DataView(await buf(blob.slice(at, at + 20))); if (v.byteLength < 20) throw Error('damaged');
    const raw = v.getUint32(0, true), me = v.getUint8(12), t = 20 + (me ? Math.ceil(raw / 131072) * 3 : 0) + v.getUint32(4, true);
    if (raw > 1 << 26 || at + t > blob.size) throw Error('damaged');
    bl.push({ at, t, raw }); at += t;
  }
  if (!bl.length) throw Error('damaged');
  const total = bl.reduce((s, b) => s + b.raw, 0); if (total > 2 * LIMIT) throw Error('big');
  const out = await pool(bl.map(b => async () => ({ op: 'unpack', data: await buf(blob.slice(b.at, b.at + b.t)) })), total || 1, id);
  const t = out[0], v = new DataView(t.buffer), files = [], all = new Blob(out.slice(1)); let p = 4, o = 0;
  try {
    for (let c = v.getUint32(0, true); c--;) {
      const l = v.getUint16(p, true), name = new TextDecoder().decode(t.subarray(p + 2, p + 2 + l)); p += 2 + l;
      const n = v.getUint32(p, true) + v.getUint32(p + 4, true) * 2 ** 32; p += 8;
      files.push({ name, blob: all.slice(o, o + n) }); o += n;
    }
  } catch { throw Error('damaged'); }
  if (o !== all.size) throw Error('damaged');
  return files;
}

// ---- plain ZIP container without compression, for browsers and pages that only save known types
const T = Uint32Array.from({ length: 256 }, (_, i) => { for (let k = 0; k < 8; k++) i = i >>> 1 ^ (i & 1 ? 0xEDB88320 : 0); return i; });
async function crc(b) { let c = -1; for (let o = 0; o < b.size; o += 1 << 22) for (const x of new Uint8Array(await buf(b.slice(o, o + (1 << 22))))) c = T[(c ^ x) & 255] ^ c >>> 8; return ~c >>> 0; }
async function zip(files) {
  const body = [], dir = []; let at = 0, dn = 0;
  for (const { name, blob } of files) {
    const n = te.encode(name), mid = cat([le(2, 20), le(2, 2048), le(2, 0), le(2, 0), le(2, 33), le(4, await crc(blob)), le(4, blob.size), le(4, blob.size), le(2, n.length), le(2, 0)]);
    const h = cat([Uint8Array.of(80, 75, 3, 4), mid, n]), d = cat([Uint8Array.of(80, 75, 1, 2), le(2, 20), mid, new Uint8Array(10), le(4, at), n]);
    body.push(h, blob); at += h.length + blob.size; dir.push(d); dn += d.length;
  }
  return new Blob([...body, ...dir, Uint8Array.of(80, 75, 5, 6), new Uint8Array(4), le(2, files.length), le(2, files.length), le(4, dn), le(4, at), le(2, 0)]);
}
async function findCrimp(f) {                      // a .crimp, or one inside our ZIP wrapper
  const h = new DataView(await buf(f.slice(0, 30))), is = async o => { const m = new Uint8Array(await buf(f.slice(o, o + 4))); return String.fromCharCode(...m) === 'CRMP'; };
  if (await is(0)) return f;
  if (h.byteLength === 30 && h.getUint32(0, true) === 0x04034b50 && h.getUint16(8, true) === 0) {
    const o = 30 + h.getUint16(26, true) + h.getUint16(28, true); if (await is(o)) return f.slice(o, o + h.getUint32(18, true));
  }
  return null;
}
async function zipSize(blobs) {                    // what ordinary ZIP compression would give
  let n = 0;
  for (const b of blobs) { const r = b.stream().pipeThrough(new CompressionStream('deflate-raw')).getReader(); for (let x; !(x = await r.read()).done;) n += x.value.length; }
  return n;
}

// ---- saving
const hosted = !!window.claude?.use; let dl = null;
if (hosted) window.claude.use('downloads').then(d => dl = d);
const OK = /\.(gif|png|jpe?g|webp|mp4|webm|txt|json|md|docx|pptx|epub|csv|ttf|html|svg|pdf|xlsx|zip|mp3|m4a|tiff?)$/i;
async function save(name, blob) {
  name = name.split('/').pop();
  try {
    if (hosted) {
      if (!dl) return say('Saving is not available in this view. Open the page on claude.ai while signed in.');
      if (!blob.size) return say('That file is empty, so there is nothing to save.');
      if (!OK.test(name)) { blob = await zip([{ name, blob }]); name += '.zip'; }
      await dl.save({ filename: name, data: blob });
    } else { const a = document.createElement('a'); a.href = URL.createObjectURL(blob); a.download = name; a.click(); setTimeout(() => URL.revokeObjectURL(a.href), 60000); }
    say('Saved ' + name);
  } catch (e) { say(e.code === 'declined' ? 'Not saved.' : e.code === 'rate_limited' ? 'Wait a moment, then try again.' : 'Could not save the file here. Try this page in a desktop browser.'); }
}

// ---- interface
const say = t => { $('msg').textContent = t; };
function bars(list) {
  const top = Math.max(1, ...list.map(b => b.n || 0));
  $('bars').replaceChildren(...list.map(b => {
    const d = document.createElement('div'), r = document.createElement('div'), l = document.createElement('b'), s = document.createElement('span'), i = document.createElement('i');
    d.className = b.me ? 'bar me' : 'bar'; l.textContent = b.label; s.textContent = b.text ?? size(b.n); i.style.width = Math.max(.6, (b.pct ?? b.n / top) * 100) + '%'; r.append(l, s); d.append(r, i); return d;
  }));
}
let label = '', t0 = 0;
function progress(p) {
  const s = (performance.now() - t0) / 1000, left = p > .03 && s > 3 ? s / p - s : 0;
  bars([{ label, me: 1, pct: p, text: Math.min(99, Math.floor(p * 100)) + '%' + (left > 5 ? ', about ' + (left > 90 ? Math.round(left / 60) + ' min' : Math.round(left) + ' s') + ' left' : '') }]);
}
const ERR = { damaged: 'This archive is damaged or incomplete, so it was not unpacked.', memory: 'This device ran out of memory. Try fewer or smaller files, or the command-line version.', selfcheck: 'The self-check failed, so nothing was saved. Please keep the original.', version: 'This archive needs a newer version of Crimp.', big: 'This archive is too big for a browser. Use the command-line version.' };
let last = null, action = null;
async function go(files, sample) {
  if (!files.length) return;
  const id = ++run; for (const w of live) w.terminate(); live.clear();
  last = { files, sample }; $('list').replaceChildren(); $('save').hidden = true; $('stop').hidden = false; say(''); t0 = performance.now();
  const one = files.length === 1 ? files[0].name : files.length + ' files';
  $('name').textContent = (sample ? 'Example: ' : '') + one;
  try {
    const arc = files.length === 1 ? await findCrimp(files[0]) : null;
    if (arc) {
      label = 'Unpacking'; progress(0); const out = await unpack(arc, id), n = out.reduce((s, f) => s + f.blob.size, 0);
      bars([{ label: 'Archive', n: arc.size, me: 1 }, { label: 'Unpacked', n }]); say(out.length + (out.length === 1 ? ' file' : ' files') + ', checked and intact.');
      $('list').replaceChildren(...out.slice(0, 300).map(f => {
        const li = document.createElement('li'), s = document.createElement('span'), b = document.createElement('button');
        s.textContent = f.name + ' · ' + size(f.blob.size); b.textContent = 'Save'; b.setAttribute('aria-label', 'Save ' + f.name); b.onclick = () => save(f.name, f.blob); li.append(s, b); return li;
      }));
      $('save').hidden = out.length < 2; $('save').textContent = 'Save all as ZIP';
      action = async () => save(files[0].name.replace(/(\.crimp)?(\.zip)?$/i, '') + '-unpacked.zip', await zip(out.filter(f => !/(^|[\\/])\.\.([\\/]|$)|^[\\/]/.test(f.name))));
    } else {
      const total = files.reduce((s, f) => s + f.size, 0);
      if (total > LIMIT) { bars([]); return say('That is ' + size(total) + '. The page handles up to 1 GB; use the command-line version for more.'); }
      label = 'Packing and checking'; progress(0); const level = +document.querySelector('[name=lv]:checked').value;
      const z = await pack(files, level, id), secs = (performance.now() - t0) / 1000; let zs = null; try { zs = await zipSize(files); } catch {}
      if (id !== run) return;
      bars([{ label: 'Original', n: total }, ...(zs == null ? [] : [{ label: 'ZIP', n: zs }]), { label: 'Crimp', n: z.size, me: 1 }]);
      say((z.size < total ? (100 - 100 * z.size / total).toFixed(1) + '% smaller' : 'No smaller: this data is already compressed') + '. Unpacked again and checked, in ' + secs.toFixed(1) + ' s.');
      $('save').hidden = false; $('save').textContent = 'Save archive';
      action = () => save((files.length === 1 ? files[0].name : 'files') + '.crimp', z);
    }
  } catch (e) { if (id === run) { bars([]); say(ERR[e.message] || 'Something went wrong: ' + e.message); for (const w of live) w.terminate(); live.clear(); run++; } }
  finally { if (id === run || !live.size) $('stop').hidden = true; }
}
$('file').onchange = e => { const f = [...e.target.files]; e.target.value = ''; go(f); };
$('save').onclick = () => action?.();
$('stop').onclick = () => { run++; for (const w of live) w.terminate(); live.clear(); bars([]); $('stop').hidden = true; say('Cancelled.'); };
$('lv').onchange = () => { if (last) go(last.files, last.sample); };
for (const t of ['dragover', 'dragleave', 'drop']) addEventListener(t, e => { e.preventDefault(); $('drop').classList.toggle('over', t === 'dragover'); if (t === 'drop') go([...e.dataTransfer.files]); });

// ---- benchmark (measured with the command-line version, sizes in bytes: raw, 7-Zip, Crimp Max)
const B = /*BENCH*/[["Server logs A", 2643554, 164092, 99736], ["Server logs B", 1815321, 137903, 88811], ["CO2 data (CSV)", 15242657, 3129273, 2085954], ["Dictionary", 41458703, 8370658, 5586293], ["Raw photo 1", 786486, 518983, 353135], ["Windows DLL", 6152192, 2424759, 1650189], ["Polish book (PDF)", 6627202, 1316211, 899677], ["XML files", 5345280, 435212, 297587], ["MRI scan", 9970564, 2748446, 1885338], ["Raw photo 2", 720054, 505513, 368914], ["Dickens novels", 10192446, 2831068, 2087058], ["Chemical database", 33553445, 1449349, 1075233], ["MySQL database", 10085684, 2845835, 2221644], ["Samba source", 21606400, 3731466, 2996614], ["Django source", 49960960, 6675331, 5395859], ["X-ray image", 8474240, 4479871, 3660516], ["Linux library", 25094609, 4252661, 3505764], ["Mozilla programs", 51220480, 13312902, 11468532], ["Star catalogue", 7251944, 4413926, 3857106], ["PNG image", 466706, 466891, 466070]]/*END*/;
$('bench').innerHTML = B.map(([n, r, z, m]) => `<div class="b"><span>${n}</span><i style="width:${(m / z * 100).toFixed(1)}%"></i><span>${(100 * m / z).toFixed(0)}%</span></div>`).join('');

// ---- opening example, really compressed on load
let s = 7; const rnd = n => (s = s * 48271 % 2147483647) % n, rooms = ['kitchen', 'hallway', 'bedroom', 'balcony'], L = [];
for (let i = 0; i < 6000; i++) L.push(`2026-12-30 ${String(i / 250 | 0).padStart(2, '0')}:${String((i * 60 / 250 | 0) % 60).padStart(2, '0')}:${String(rnd(60)).padStart(2, '0')} INFO sensor.${rooms[rnd(4)]}_temperature changed to ${(18 + rnd(70) / 10).toFixed(1)}`);
go([new File([L.join('\n')], 'made-up sensor log.txt')], true);
}
