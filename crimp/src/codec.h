// Crimp block codec: context mixing + binary arithmetic coding.
// Freestanding (no libc, integer-only at run time) so the native build and the
// WebAssembly build produce and read exactly the same bytes.
#pragma once
#include <stdint.h>
#include <stddef.h>

namespace crimp {
typedef uint8_t u8; typedef uint16_t u16; typedef uint32_t u32; typedef uint64_t u64;
#define CR_INL inline __attribute__((always_inline))

const int MAXCTX = 20, FASTCTX = 8, MAXIN = 48;
const u32 SEG = 1 << 17;             // data type is chosen per 128 KiB segment
const u32 SEGHDR = 3;                // bytes of parameters per segment
const u32 MAXBLOCK = 1u << 26;
const int ST_LIM = 2815;             // stretch domain: ln(p/(1-p)) * 256, about +-11

enum { TEXT = 0, BINARY = 1, NUM16 = 2, NUM8 = 3 };

// ---------------------------------------------------------------- tables
struct Tables {
  u16 sq[2 * ST_LIM + 1];
  int16_t st[65536];
  u8 next[256][2];
  u16 init[256];
  int nstates;

  static double exp_(double x) {     // plain IEEE + and *, identical everywhere
    double t = 1, s = 1; x /= 64;
    for (int i = 1; i < 14; i++) { t = t * x / i; s = s + t; }
    for (int i = 0; i < 6; i++) s = s * s;
    return s;
  }
  static bool ok(int a, int b) {
    static const u8 lim[6] = {41, 21, 10, 7, 6, 6};
    int lo = a < b ? a : b, hi = a < b ? b : a;
    return lo < 6 && hi <= lim[lo];
  }
  static int disc(int n) { return n <= 2 ? n : n < 5 ? n - 1 : n < 10 ? 4 : n < 20 ? 5 : 6; }

  void build() {
    for (int i = -ST_LIM; i <= ST_LIM; i++) {
      double p = 65536.0 / (1.0 + exp_(-i / 256.0));
      int v = (int)(p + 0.5);
      sq[i + ST_LIM] = v < 1 ? 1 : v > 65535 ? 65535 : v;
    }
    int j = -ST_LIM;
    for (int p = 0; p < 65536; p++) {
      while (j < ST_LIM && sq[j + ST_LIM] < p) j++;
      st[p] = j;
    }
    // Bit-history states: (count of 0s, count of 1s, last bit), ordered by total
    // count so that the state number doubles as a replacement priority.
    static short id[42][42][2];
    int n = 0;
    u8 A[256], B[256];
    for (int t = 0; t <= 82; t++)
      for (int a = 0; a <= t; a++) {
        int b = t - a;
        if (a > 41 || b > 41 || !ok(a, b)) continue;
        if (a == 0 || b == 0) {
          A[n] = a; B[n] = b; id[a][b][0] = id[a][b][1] = n++;
        } else for (int l = 0; l < 2; l++) {
          A[n] = a; B[n] = b; id[a][b][l] = n++;
        }
      }
    nstates = n;
    for (int s = 0; s < n; s++) {
      for (int y = 0; y < 2; y++) {
        int c[2] = {A[s], B[s]};
        c[y]++; c[1 - y] = disc(c[1 - y]);
        while (!ok(c[0], c[1])) c[c[1] > c[0]]--;
        next[s][y] = id[c[0]][c[1]][y];
      }
      init[s] = (u16)((B[s] * 65536u * 2 + 65536u) / ((A[s] + B[s]) * 2 + 2) * 65535ull >> 16);
    }
  }
};

CR_INL int clampi(int x, int a, int b) { return x < a ? a : x > b ? b : x; }
CR_INL u32 mix32(u32 h) { h ^= h >> 15; h *= 0x9E3779B1u; h ^= h >> 13; h *= 0x85EBCA6Bu; return h ^ h >> 16; }
CR_INL u32 hsh(u32 a, u32 b, u32 c = 0) {
  return mix32(a * 0x2F0B4C47u + (b ^ b >> 17) * 0x6F4F2A35u + c * 0x3D4D51CBu + 0x1B873593u);
}
CR_INL u32 rd32(const u8* p) { return p[0] | p[1] << 8 | p[2] << 16 | (u32)p[3] << 24; }

// ---------------------------------------------------------------- mixer
typedef int32_t vi __attribute__((vector_size(32), aligned(4), may_alias));

struct Mixer {
  int32_t* w; int n;                                       // n is a multiple of 8
  CR_INL int dot(const int32_t* x, u32 set) const {
    const int32_t* v = w + set * MAXIN; vi s = {0};
    for (int i = 0; i < n; i += 8) s += (*(const vi*)(x + i) * *(const vi*)(v + i)) >> 8;
    int32_t t = 0; for (int k = 0; k < 8; k++) t += s[k];
    return clampi(t >> 8, -ST_LIM, ST_LIM);
  }
  CR_INL void train(const int32_t* x, u32 set, int err) {  // err: 16-bit error * rate
    int32_t* v = w + set * MAXIN;
    const vi e = {err, err, err, err, err, err, err, err}, r = e * 0 + (1 << 13), H = e * 0 + 520000, L = -H;
    for (int i = 0; i < n; i += 8) {
      vi t = *(const vi*)(v + i) + ((*(const vi*)(x + i) * e + r) >> 14);
      vi g = t > H, l = t < L;
      *(vi*)(v + i) = (t & ~(g | l)) | (H & g) | (L & l);
    }
  }
};

// ---------------------------------------------------------------- model
struct Match { u32 ptr, len, *tab; int minlen, expbit, pbyte; u32 ctx; };

struct Model {
  Tables T;
  int level, nctx, nin;
  u32 hbits;
  const u8* buf; u32 pos;             // history (already coded bytes)
  const u8* segs;
  // segment
  int type, stride, parity; u32 width;
  // context slots
  u8* ht[MAXCTX]; u32 hv[MAXCTX]; u8* slot[MAXCTX]; u8* sp[MAXCTX];
  u32 (*sm)[MAXCTX][256];             // state -> probability (22 bit) + count (10 bit)
  u32* smrow[MAXCTX];
  u16 recip[1024];
  Match mm[2]; u32 msm[2][64 * 2]; u32 hmask;
  u32 o0[4 * 2 * 256]; u32 o0i;
  int32_t x[MAXIN];
  Mixer m1; u32 sets[4]; int po[4]; int32_t x2[8]; Mixer m2; u32 set2;
  u16* apm[3]; u32 api[3]; int apw;
  int c0, bitn, pmix, pr;
  u32 c4, c8, word, word1, word2, linehash, field, fieldhash, lastnl, prevnl, tokmask;
  u32 *ind1, *ind2; u32 ind1i, ind2i;
  int gsel;

  // Memory layout: caller hands over one zeroed arena.
  static u64 arena(int level, u32 hbits, u32 mbits) {
    int n = level == 1 ? FASTCTX : MAXCTX;
    return ((u64)n << hbits) + 64 + sizeof(u32) * 4 * MAXCTX * 256 + (8ull << mbits) +
      sizeof(int32_t) * MAXIN * (1024 + 2048 + 1024 + 2048 + 256) + 2 * 33 * (1024 + 65536 * 2) +
      4 * 256 + 4 * 65536 + 4096;
  }
  static u32 pickH(int level, u32 n, u32 cap) {
    u32 b = 16; while (b < cap && (1u << b) < n * 8ull) b++; return b;
  }
  static u32 pickM(u32 n) { u32 b = 12; while (b < 22 && (1u << b) < n) b++; return b; }

  void init(int lev, u32 hb, u32 n, const u8* b, const u8* sg, u8* mem) {
    level = lev; nctx = lev == 1 ? FASTCTX : MAXCTX; hbits = hb; buf = b; segs = sg; pos = 0;
    T.build();
    mem = (u8*)(((size_t)mem + 63) & ~(size_t)63);
    for (int i = 0; i < nctx; i++) { ht[i] = mem; mem += (size_t)1 << hb; }
    auto take = [&](size_t s) { u8* p = mem; mem += (s + 63) & ~(size_t)63; return p; };
    sm = (u32(*)[MAXCTX][256])take(sizeof(u32) * 4 * MAXCTX * 256);
    for (int t = 0; t < 4; t++) for (int i = 0; i < MAXCTX; i++) for (int s = 0; s < 256; s++)
      sm[t][i][s] = (u32)(s < T.nstates ? T.init[s] : 32768) << 16 | 4;
    for (int i = 0; i < 1024; i++) recip[i] = 65536 / (i + 1.5);
    u32 mb = pickM(n); hmask = (1u << mb) - 1;
    for (int k = 0; k < 2; k++) {
      mm[k].tab = (u32*)take((size_t)4 << mb);
      mm[k].ptr = mm[k].len = 0; mm[k].minlen = k ? 5 : 12; mm[k].expbit = -1; mm[k].ctx = 0;
      for (int i = 0; i < 128; i++) msm[k][i] = 0x80000000u;
    }
    for (int i = 0; i < 2048; i++) o0[i] = 0x80000000u;
    nin = nctx * 2 + 2 * 2 + 1 + 1;
    m1.w = (int32_t*)take(sizeof(int32_t) * MAXIN * (1024 + 2048 + 1024 + 2048)); m1.n = (nin + 7) & ~7;
    for (int i = 0; i < 6144 * MAXIN; i++) m1.w[i] = (i % MAXIN) < nctx * 2 && !(i & 1) ? (lev == 1 ? 18000 : 11000) : 0;
    m2.w = (int32_t*)take(sizeof(int32_t) * MAXIN * 256); m2.n = 8;
    for (int i = 0; i < 256 * MAXIN; i++) m2.w[i] = (i % MAXIN) < 4 ? 16384 : 0;
    for (int k = 0; k < 3; k++) {
      int c = k ? 65536 : 1024; apm[k] = (u16*)take(2 * 33 * c);
      for (int i = 0; i < c; i++) for (int j = 0; j < 33; j++)
        apm[k][i * 33 + j] = T.sq[clampi((j - 16) * 176, -ST_LIM, ST_LIM) + ST_LIM];
    }
    ind1 = (u32*)take(4 * 256); ind2 = (u32*)take(4 * 65536); ind1i = ind2i = 0;
    for (int i = 0; i < MAXIN; i++) x[i] = 0;
    for (int i = 0; i < 8; i++) x2[i] = 0;
    c0 = 1; bitn = 0; c4 = c8 = word = word1 = word2 = linehash = field = fieldhash = tokmask = 0;
    lastnl = prevnl = 0; gsel = 0;
    newbyte(); predict();
  }

  CR_INL u8* find(u8* t, u32 h) {       // 16-byte buckets: 1 check byte + 15 states
    u32 i = (h & ((1u << (hbits - 4)) - 1)); u8 chk = h >> 24;
    u8* a = t + (size_t)i * 16; if (a[0] == chk) return a;
    u8* b = t + (size_t)(i ^ 1) * 16; if (b[0] == chk) return b;
    u8* c = t + (size_t)(i ^ 2) * 16; if (c[0] == chk) return c;
    if (b[1] < a[1]) a = b;
    if (c[1] < a[1]) a = c;
    for (int k = 1; k < 16; k++) a[k] = 0;
    a[0] = chk; return a;
  }

  CR_INL int px(u32 d) const {            // sample d bytes back from the current sample
    int ph = type == NUM16 ? ((pos ^ parity) & 1) : 0;
    if (pos < d + ph) return 0;
    u32 p = pos - ph;
    return type == NUM16 ? buf[p - d] << 8 | buf[p - d + 1] : buf[p - d];
  }

  void numctx(u32* c) {
    bool n16 = type == NUM16; int ph = n16 ? ((pos ^ parity) & 1) : 0;
    u32 s = stride, w = width;
    int W = px(s), WW = px(2 * s), N = w ? px(w) : W, NW = w ? px(w + s) : WW, NE = w > s ? px(w - s) : N, NN = w ? px(2 * w) : N;
    int WWW = px(3 * s);
    int hi = ph ? (int)(c4 & 255) << 8 : 0, mx = n16 ? 65535 : 255;
    int g = clampi(W + N - NW, 0, mx), mn = W < N ? W : N, Mx = W < N ? N : W;
    int med = NW >= Mx ? mn : NW <= mn ? Mx : W + N - NW;
    int av = (W + N) >> 1, a2 = (W * 2 + N + NE) >> 2, a3 = clampi((3 * (W + N) - 2 * NW) >> 2, 0, mx);
    int lw = clampi(2 * W - WW, 0, mx), ln = clampi(2 * N - NN, 0, mx), l3 = clampi(3 * W - 3 * WW + WWW, 0, mx);
    int ne = clampi(W + NE - N, 0, mx);
    auto A = [](int v) { return v < 0 ? -v : v; };
    int act = A(W - NW) + A(N - NW) + A(N - NE), q = 0;
    while (q < 11 && act >> (q + (n16 ? 2 : 1))) q++;
    gsel = q;
    int ch = n16 ? 0 : pos % s;
    // Low byte: how far the prediction is from the known high byte's range.
    auto Q = [&](int p, int sh) -> u32 {
      if (!n16) return (p >> sh) + 512;
      if (!ph) return (p >> sh >> 3) + 4096;
      return (clampi(p - hi, -256, 511) >> sh) + 1024;
    };
    u32 k = ph * 4 + ch, e = k * 16 + q, cc = s > 1 && !n16 ? c4 & 255 : 0;
    int i = 0;
    c[i++] = hsh(1, Q(med, 0), k);      c[i++] = hsh(2, Q(a3, 1), e);
    c[i++] = hsh(3, Q(W, 0), k);        c[i++] = hsh(4, Q(N, 0), k);
    c[i++] = hsh(5, Q(av, 0), k);       c[i++] = hsh(6, Q(g, 1), e);
    c[i++] = hsh(7, Q(W, 2) << 12 | Q(N, 2), k);  c[i++] = hsh(8, Q(a2, 2), e);
    c[i++] = hsh(9, Q(med, 3), e);      c[i++] = hsh(10, Q(lw, 1), k);
    c[i++] = hsh(11, Q(ln, 1), k);      c[i++] = hsh(12, Q(l3, 2), k);
    c[i++] = hsh(13, Q(ne, 1), k);      c[i++] = hsh(14, Q((av + med) >> 1, 1) , e);
    c[i++] = hsh(15, Q(W, 3) << 12 | Q(NE, 3), Q(N, 3) << 3 | k);
    c[i++] = hsh(16, cc << 8 | (c4 >> 8 & 255), Q(med, 2) << 3 | k);
    c[i++] = hsh(17, Q(med, 4), k);     c[i++] = hsh(18, c4 & 0xffff, k);
    c[i++] = hsh(19, Q(a3, 0), k);      c[i++] = hsh(20, cc, Q(W, 0) << 3 | k);
  }

  void setctx() {
    u32 c[MAXCTX]; u32 c1 = c4 & 255;
    if (type >= NUM16) numctx(c);
    else {
      u32 i1 = ind1[c1], i2 = ind2[c4 & 0xffff];
      int i = 0;
      c[i++] = hsh(1, c1);              c[i++] = hsh(2, c4 & 0xffff);
      c[i++] = hsh(3, c4 & 0xffffff);   c[i++] = hsh(4, c4);
      c[i++] = hsh(6, c4, c8 & 0xffff);
      if (type == TEXT) {
        u32 col = pos - lastnl, ab = lastnl > prevnl && prevnl + col < lastnl ? buf[prevnl + col] : 0;
        c[i++] = hsh(7, word, c1);      c[i++] = hsh(8, word, word1);
        c[i++] = hsh(9, ab << 8 | c1, field);
        c[i++] = hsh(5, c4, c8 & 0xff); c[i++] = hsh(10, c4, c8);
        c[i++] = hsh(11, word, word2);  c[i++] = hsh(12, word, word1 * 31 + word2);
        c[i++] = hsh(13, linehash, field * 65537 + fieldhash);
        c[i++] = hsh(14, col < 255 ? col : 255, ab);
        c[i++] = hsh(15, i1 & 0xffff, c1);  c[i++] = hsh(16, i2 & 0xffffff, c1);
        c[i++] = hsh(17, tokmask);      c[i++] = hsh(18, c4 & 0xffff00);
        c[i++] = hsh(19, fieldhash, field); c[i++] = hsh(20, tokmask & 0xffff, c4 & 0xffff);
      } else {
        u32 r = width ? width : 4, a = pos >= r ? buf[pos - r] : 0, a2 = pos >= 2 * r ? buf[pos - 2 * r] : 0;
        u32 an = pos >= r ? buf[pos - r + 1 < pos ? pos - r + 1 : pos - 1] : 0;
        u32 col = pos % r;
        c[i++] = hsh(27, a << 8 | c1, col < 4096 ? col : 0);
        c[i++] = hsh(28, a, col);       c[i++] = hsh(29, c4 & 0xff00, pos & 3);
        c[i++] = hsh(30, col, c1);      c[i++] = hsh(31, a << 16 | a2 << 8 | c1);
        c[i++] = hsh(32, a << 16 | (c4 & 0xffff));  c[i++] = hsh(33, c4 & 0xffff00);
        c[i++] = hsh(34, c4 & 0xff0000);  c[i++] = hsh(35, c4 & 0xff000000, a);
        c[i++] = hsh(36, i1 & 0xffff, c1);  c[i++] = hsh(37, i2 & 0xffffff, c1);
        c[i++] = hsh(38, c4 & 0xf0f0f0f0, c8 & 0xf0f0);
        c[i++] = hsh(39, a << 8 | an, c1);  c[i++] = hsh(40, c4 & 0xffffff00);
        c[i++] = hsh(41, word, c1);
      }
    }
    for (int i = 0; i < nctx; i++) {
      hv[i] = c[i] + type * 0x3C6EF372u;
      __builtin_prefetch(ht[i] + (size_t)(hv[i] & ((1u << (hbits - 4)) - 1)) * 16, 1);
    }
  }

  void newbyte() {                     // called at every byte boundary
    if (pos % SEG == 0) {
      const u8* g = segs + pos / SEG * SEGHDR;
      type = g[0] & 3; stride = (g[0] >> 2 & 3) + 1; parity = g[0] >> 4 & 1; width = g[1] | g[2] << 8;
      if (type == NUM16) stride = 2;
      for (int i = 0; i < nctx; i++) smrow[i] = sm[type][i];
    }
    setctx();
    for (int i = 0; i < nctx; i++) slot[i] = find(ht[i], hv[i]);
    for (int k = 0; k < 2; k++) {
      Match& m = mm[k];
      if (m.len) { if (buf[m.ptr] == (c4 & 255)) { m.ptr++; if (m.len < 65535) m.len++; } else m.len = 0; }
      if (pos >= 12) {
        const u8* e = buf + pos; u32 h;
        if (k) h = hsh(rd32(e - 4), e[-5]);
        else h = hsh(rd32(e - 4), rd32(e - 8), rd32(e - 12));
        h &= hmask;
        if (!m.len) {
          m.ptr = m.tab[h];
          if (m.ptr) { u32 l = 0; while (l < 400 && l < m.ptr && buf[m.ptr - 1 - l] == e[-1 - (int)l]) l++; m.len = l >= (u32)m.minlen ? l : 0; }
        }
        m.tab[h] = pos;
      }
      m.pbyte = m.len ? buf[m.ptr] | 256 : 0;
      u32 l = m.len, b;
      b = l < 16 ? l : l < 32 ? 16 + (l - 16) / 4 : l < 64 ? 20 + (l - 32) / 8 : l < 512 ? 24 + (l - 64) / 64 : l < 2048 ? 31 : 32;
      m.ctx = b;
    }
  }

  void bytedone() {
    u32 c = c0 & 255, c1 = c4 & 255;
    ind1[c1] = ind1[c1] << 8 | c; ind2[c4 & 0xffff] = ind2[c4 & 0xffff] << 8 | c;
    c8 = c8 << 8 | c4 >> 24; c4 = c4 << 8 | c; pos++;
    u32 lc = c >= 'A' && c <= 'Z' ? c + 32 : c;
    bool al = (lc >= 'a' && lc <= 'z') || c >= 128, dg = c >= '0' && c <= '9';
    if (al || (dg && word)) word = mix32(word + lc + 1);
    else if (word) { word2 = word1; word1 = word; word = 0; }
    u32 cls = al ? 1 : dg ? 2 : c;
    if (cls > 2 || (tokmask & 255) != cls) tokmask = tokmask << 8 | cls;
    if (c == '\n') { prevnl = lastnl; lastnl = pos; linehash = field = fieldhash = 0; }
    else {
      if (pos - lastnl <= 3) linehash = linehash * 271 + cls;
      if (c == ' ' || c == '\t' || c == ',' || c == '|' || c == '<' || c == ':' || c == '=') { field++; fieldhash = 0; }
      else fieldhash = mix32(fieldhash + c + 1);
    }
  }

  CR_INL void predict() {
    int n = 0;
    int nib = bitn < 4 ? c0 : (c0 & ((1 << (bitn - 4)) - 1)) | 1 << (bitn - 4);
    for (int i = 0; i < nctx; i++) {
      u8* p = sp[i] = slot[i] + nib; int s = *p;
      if (s) { int q = smrow[i][s] >> 16; x[n] = T.st[q]; x[n + 1] = (q - 32768) >> 5; }
      else x[n] = x[n + 1] = 0;
      n += 2;
    }
    int ms = 0;
    for (int k = 0; k < 2; k++) {
      Match& m = mm[k]; m.expbit = -1; x[n] = x[n + 1] = 0;
      if (m.pbyte && (m.pbyte >> (8 - bitn)) == c0) {
        m.expbit = m.pbyte >> (7 - bitn) & 1;
        int q = msm[k][m.ctx * 2 + (bitn > 0)] >> 16, st = T.st[q], l = (q - 32768) >> 5;
        x[n] = m.expbit ? st : -st; x[n + 1] = m.expbit ? l : -l;
        if (!ms) ms = 1 + (m.ctx < 16 ? 0 : m.ctx < 24 ? 1 : m.ctx < 31 ? 2 : 3) + k * 4;
      }
      n += 2;
    }
    o0i = type << 9 | (type == NUM16 ? ((pos ^ parity) & 1) : 0) << 8 | c0;
    x[n++] = T.st[o0[o0i] >> 16]; x[n++] = 256;
    u32 c1 = c4 & 255;
    sets[0] = type << 8 | c0;
    sets[1] = 1024 + (type * 9 + ms) * 8 + bitn;
    sets[2] = 3072 + (type << 8 | (type >= NUM16 ? gsel * 16 + (type == NUM16 ? ((pos ^ parity) & 1) * 8 : 0) + bitn : c1));
    sets[3] = 4096 + (type == TEXT ? 1024 + (c4 >> 8 & 255) : type == BINARY ? (pos % (width ? width : 4) & 127) * 8 + bitn : 1280 + (type & 1) * 256 + c1);
    int ns = level == 1 ? 2 : 4;
    for (int k = 0; k < ns; k++) { po[k] = m1.dot(x, sets[k]); x2[k] = po[k]; }
    if (ns == 2) { x2[2] = po[0]; x2[3] = po[1]; }
    set2 = c0;
    int s = m2.dot(x2, set2); pmix = T.sq[s + ST_LIM];
    // adaptive probability maps
    int t = clampi(s + 2816, 0, 5631), j = t / 176; apw = t - j * 176;
    u32 a[3] = {(u32)(type << 8 | c0), hsh(c0, type >= NUM16 ? gsel : c1, type) & 65535, hsh(c0, type >= NUM16 ? c1 + 999 : c4 & 0xffffff, type) & 65535};
    int v[3];
    for (int k = 0; k < 3; k++) {
      u32 b = a[k] * 33 + j; api[k] = b + (apw >= 88);
      v[k] = (apm[k][b] * (176 - apw) + apm[k][b + 1] * apw) / 176;
    }
    pr = clampi((pmix * 3 + v[0] + v[1] * 2 + v[2] * 2 + 4) >> 3, 1, 65535);
  }

  CR_INL void upd(u32& e, int y, int lim) {
    int n = e & 1023; u32 p = e >> 10;
    int d = ((y << 22) - (int)p) >> 3;
    p += (int)((long long)d * recip[n] >> 13);
    if (p > 4194303) p = 4194303;
    e = p << 10 | (n < lim ? n + 1 : n);
  }

  CR_INL void update(int y) {
    int ns = level == 1 ? 2 : 4;
    int e2 = ((y << 16) - pmix) >> 1;
    int rate = pos < 65536 ? 6 : pos < 1048576 ? 3 : 2;
    for (int k = 0; k < ns; k++)
      m1.train(x, sets[k], clampi((((y << 16) - T.sq[po[k] + ST_LIM]) * rate) >> 4, -200000, 200000));
    m2.train(x2, set2, e2 >> 2);
    for (int i = 0; i < nctx; i++) { int s = *sp[i]; if (s) upd(smrow[i][s], y, 1020); *sp[i] = T.next[s][y]; }
    for (int k = 0; k < 2; k++) if (mm[k].expbit >= 0) {
      upd(msm[k][mm[k].ctx * 2 + (bitn > 0)], mm[k].expbit == y, 1000);
      if (mm[k].expbit != y) { mm[k].len = 0; mm[k].pbyte = 0; }
    }
    upd(o0[o0i], y, 250);
    for (int k = 0; k < 3; k++) { u16& a = apm[k][api[k]]; a += ((y ? 65535 : 0) - a) >> 6; }
    c0 = c0 << 1 | y; bitn++;
    if (bitn == 8) { bytedone(); c0 = 1; bitn = 0; }
  }
  // Call after update(): moves to the next bit's prediction.
  CR_INL void advance() {
    if (bitn == 0) newbyte();
    else if (bitn == 4) {
      u32 h[MAXCTX];
      for (int i = 0; i < nctx; i++) {
        h[i] = mix32(hv[i] + c0 * 0x9E3779B1u);
        __builtin_prefetch(ht[i] + (size_t)(h[i] & ((1u << (hbits - 4)) - 1)) * 16, 1);
      }
      for (int i = 0; i < nctx; i++) slot[i] = find(ht[i], h[i]);
    }
    predict();
  }
};

// ---------------------------------------------------------------- segment analysis (encoder only)
inline void analyse(const u8* b, u32 n, u8* seg) {
  u32 ns = (n + SEG - 1) / SEG;
  for (u32 si = 0; si < ns; si++) {
    const u8* p = b + si * SEG; u32 len = n - si * SEG < SEG ? n - si * SEG : SEG;
    u8* g = seg + si * SEGHDR; g[0] = BINARY; g[1] = g[2] = 0;
    u32 txt = 0, hist[256] = {0};
    for (u32 i = 0; i < len; i++) { hist[p[i]]++; txt += (p[i] >= 32 && p[i] != 127) || p[i] == 9 || p[i] == 10 || p[i] == 13; }
    u32 hib = 0; for (int i = 128; i < 256; i++) hib += hist[i];
    if (txt > len - len / 50 && hib < len / 3) { g[0] = TEXT; continue; }
    if (len < 4096) continue;
    const u32 S = 2048, M = 8192; u32 step = (len - 64) / S;
    auto ab = [](int v) { return (u32)(v < 0 ? -v : v); };
    // 16-bit samples: endianness x alignment, compare neighbour distance with random distance
    int bt = -1; u64 bestr = 1000;
    for (int t = 0; t < 4; t++) {
      u32 par = t & 1; bool be = t >> 1; u64 near = 0, far = 0;
      auto V = [&](u32 i) { return be ? p[i] << 8 | p[i + 1] : p[i + 1] << 8 | p[i]; };
      for (u32 k = 0; k < S; k++) {
        u32 i = ((k * step) & ~1u) + par + 8, j = ((mix32(k) % (len - 32)) & ~1u) + par;
        near += ab(V(i) - V(i + 2)); far += ab(V(i) - V(j));
      }
      u64 r = far ? near * 1000 / far : 1000; if (r < bestr) { bestr = r; bt = t; }
    }
    u64 r8[5] = {1000, 1000, 1000, 1000, 1000};
    for (u32 s = 1; s < 5; s++) {
      u64 near = 0, far = 0;
      for (u32 k = 0; k < S; k++) { u32 i = k * step + 8, j = mix32(k) % (len - 32) / s * s + i % s; near += ab(p[i] - p[i + s]); far += ab(p[i] - p[j]); }
      r8[s] = far ? near * 1000 / far : 1000;
    }
    int b8 = 1; for (int s = 2; s < 5; s++) if (r8[s] * 10 < r8[b8] * 8) b8 = s;
    u32 zero = hist[0] + hist[255];
    bool n16 = bestr < 330 && bestr * 2 < r8[1], n8 = !n16 && r8[b8] < 300 && zero < len / 3;
    if (n16 || n8) {
      u32 par = n16 ? bt & 1 : 0; bool be = n16 && bt >> 1; u32 s = n16 ? 2 : b8;
      auto V = [&](u32 i) { return !n16 ? p[i] : be ? p[i] << 8 | p[i + 1] : p[i + 1] << 8 | p[i]; };
      // row width: best gradient predictor W + N - NW
      u32 bw = 0; u64 bc = ~0ull; u32 mw = len / 3 < M ? len / 3 : M;
      for (u32 w = 0; w < mw; w += s) {
        if (w && w < 16) continue;
        u64 c = 0;
        for (u32 k = 0; k < 1024; k++) {
          u32 i = mw + s + (u32)((u64)k * (len - mw - 2 * s - 8) / 1024); if (n16) i = (i & ~1u) + par;
          int W = V(i - s), e = w ? W + V(i - w) - V(i - w - s) : W; c += ab(V(i) - e);
        }
        if (w == 0) c = c * 95 / 100;
        if (c < bc) { bc = c; bw = w; }
      }
      g[0] = (n16 ? NUM16 : NUM8) | (s - 1) << 2 | (par ^ ((si * SEG) & 1)) << 4 | (n16 && !be ? 32 : 0);
      g[1] = bw; g[2] = bw >> 8; continue;
    }
    // record length: distance at which non-zero bytes repeat most
    u32 br = 0, bc = 0; u32 mw = len / 3 < 2048 ? len / 3 : 2048;
    for (u32 w = 2; w < mw; w++) {
      u32 c = 0;
      for (u32 k = 0; k < S; k++) { u32 i = mw + (u32)((u64)k * (len - mw) / S); c += p[i] && p[i] == p[i - w]; }
      if (c > bc + bc / 8 + 8) { bc = c; br = w; }
    }
    if (bc > S / 16) { g[1] = br; g[2] = br >> 8; }
  }
}
// Little-endian 16-bit segments are coded high byte first.
inline void swapsegs(u8* b, u32 n, const u8* seg) {
  for (u32 si = 0; si * SEG < n; si++) if (seg[si * SEGHDR] & 32) {
    u32 a = si * SEG, e = n - a < SEG ? n : a + SEG;
    for (u32 i = a + (seg[si * SEGHDR] >> 4 & 1); i + 1 < e; i += 2) { u8 t = b[i]; b[i] = b[i + 1]; b[i + 1] = t; }
  }
}
// x86 CALL/JMP targets: relative -> absolute (only for blocks flagged as x86 code).
// Encoding walks backwards and decoding forwards, so that overlapping matches undo exactly.
inline void e8e9(u8* b, u32 n, bool enc) {
  if (n < 8) return;
  for (u32 k = 0; k + 5 <= n; k++) {
    u32 i = enc ? n - 5 - k : k;
    if ((b[i] & 0xFE) == 0xE8 && (b[i + 4] == 0 || b[i + 4] == 0xFF)) {
      u32 v = rd32(b + i + 1); v = enc ? v + i : v - i;
      b[i + 1] = v; b[i + 2] = v >> 8; b[i + 3] = v >> 16; b[i + 4] = v >> 24 & 1 ? 0xFF : 0;
    }
  }
}

inline u32 crc32(const u8* p, u32 n, u32 c = 0) {
  static u32 t[8][256];
  if (!t[0][1]) {
    for (u32 i = 0; i < 256; i++) { u32 r = i; for (int k = 0; k < 8; k++) r = r >> 1 ^ (r & 1 ? 0xEDB88320u : 0); t[1][i] = r; }
    for (u32 i = 255; i; i--) t[0][i] = t[1][i];
  }
  c = ~c; while (n--) c = t[0][(c ^ *p++) & 255] ^ c >> 8; return ~c;
}

// Returns compressed size, or 0 if it would not fit in cap bytes.
inline u32 encode(Model& m, const u8* in, u32 n, u8* out, u32 cap, void (*tick)(u32)) {
  u32 x1 = 0, x2 = ~0u, o = 0;
  for (u32 i = 0; i < n; i++) {
    if (!(i & 0xffff) && tick) tick(i);
    u32 c = in[i];
    for (int b = 7; b >= 0; b--) {
      int y = c >> b & 1; u32 r = x2 - x1, xm = x1 + (u32)((u64)r * m.pr >> 16);
      y ? x2 = xm : x1 = xm + 1;
      m.update(y);
      while (!((x1 ^ x2) >> 24)) { if (o >= cap) return 0; out[o++] = x2 >> 24; x1 <<= 8; x2 = x2 << 8 | 255; }
      if (b || i + 1 < n) m.advance();
    }
  }
  if (o + 4 > cap) return 0;
  for (int k = 0; k < 4; k++) { out[o++] = x1 >> 24; x1 <<= 8; }
  return o;
}
inline void decode(Model& m, const u8* in, u32 len, u8* out, u32 n, void (*tick)(u32)) {
  u32 x1 = 0, x2 = ~0u, x = 0, p = 0;
  for (int k = 0; k < 4; k++) x = x << 8 | (p < len ? in[p++] : 0);
  for (u32 i = 0; i < n; i++) {
    if (!(i & 0xffff) && tick) tick(i);
    int c = 1;
    for (int b = 7; b >= 0; b--) {
      u32 r = x2 - x1, xm = x1 + (u32)((u64)r * m.pr >> 16); int y = x <= xm;
      y ? x2 = xm : x1 = xm + 1;
      c = c << 1 | y; if (!b) out[i] = c;
      m.update(y);
      while (!((x1 ^ x2) >> 24)) { x1 <<= 8; x2 = x2 << 8 | 255; x = x << 8 | (p < len ? in[p++] : 0); }
      if (b || i + 1 < n) m.advance();
    }
  }
}
}  // namespace crimp
