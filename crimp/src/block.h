// One self-contained block: 20-byte header, segment table, payload.
//   u32 raw size | u32 payload size | u32 crc32 of raw data | u8 method | u8 hash bits | u16 0 | u32 header crc
// method: 0 stored, 1 fast, 2 max; +16 = x86 filter applied.
#pragma once
#include "codec.h"
namespace crimp {
const u32 BHDR = 20;
struct Mem { void* (*get)(u64); void (*put)(void*); };   // get() must return zeroed memory or null
inline void wr32(u8* p, u32 v) { p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24; }
inline u32 segbytes(u32 n) { return (n + SEG - 1) / SEG * SEGHDR; }
inline u32 bound(u32 n) { return BHDR + segbytes(n) + n; }

// in is modified. out must hold bound(n). Returns total size, 0 on out of memory.
inline u32 packBlock(u8* in, u32 n, int level, u32 hcap, bool x86, u8* out, Mem mem, void (*tick)(u32)) {
  u32 crc = crc32(in, n), len = 0, hb = Model::pickH(level, n, hcap), sb = segbytes(n);
  u8* seg = out + BHDR; u8* pay = seg + sb;
  if (n) {
    if (x86) e8e9(in, n, true);
    analyse(in, n, seg); swapsegs(in, n, seg);
    Model* m = (Model*)mem.get(sizeof(Model)); u8* a = (u8*)mem.get(Model::arena(level, hb, Model::pickM(n)));
    if (!m || !a) { mem.put(m); mem.put(a); return 0; }
    m->init(level, hb, n, in, seg, a);
    len = encode(*m, in, n, pay, n, tick);
    mem.put(a); mem.put(m);
    if (!len) { swapsegs(in, n, seg); if (x86) e8e9(in, n, false); }
  }
  int method = level | (x86 ? 16 : 0);
  if (!len) { method = 0; pay = out + BHDR; for (u32 i = 0; i < n; i++) pay[i] = in[i]; len = n; }
  wr32(out, n); wr32(out + 4, len); wr32(out + 8, crc);
  out[12] = method; out[13] = hb; out[14] = out[15] = 0; wr32(out + 16, crc32(out, 16));
  return (u32)(pay - out) + len;
}
struct BlockInfo { u32 raw, total; };
// 0 = ok. Checks everything the decoder relies on before any memory is sized from it.
inline int peekBlock(const u8* p, u64 avail, BlockInfo& bi) {
  if (avail < BHDR || rd32(p + 16) != crc32(p, 16)) return 1;
  u32 n = rd32(p), len = rd32(p + 4), me = p[12];
  if (n > MAXBLOCK || len > n || (me != 0 && me != 1 && me != 2 && me != 17 && me != 18)) return 1;
  if (me ? p[13] < 16 || p[13] > 26 : len != n) return 1;
  u64 t = (u64)BHDR + (me ? segbytes(n) : 0) + len;
  if (t > avail) return 1;
  bi.raw = n; bi.total = t; return 0;
}
// 0 ok, 1 damaged, 2 out of memory
inline int unpackBlock(const u8* p, u8* out, Mem mem, void (*tick)(u32)) {
  u32 n = rd32(p), len = rd32(p + 4), me = p[12], hb = p[13];
  if (!me) { for (u32 i = 0; i < n; i++) out[i] = p[BHDR + i]; }
  else if (n) {
    const u8* seg = p + BHDR; int level = me & 15;
    Model* m = (Model*)mem.get(sizeof(Model)); u8* a = (u8*)mem.get(Model::arena(level, hb, Model::pickM(n)));
    if (!m || !a) { mem.put(m); mem.put(a); return 2; }
    m->init(level, hb, n, out, seg, a);
    decode(*m, seg + segbytes(n), len, out, n, tick);
    mem.put(a); mem.put(m);
    swapsegs(out, n, seg); if (me & 16) e8e9(out, n, false);
  }
  return crc32(out, n) != rd32(p + 8);
}
}  // namespace crimp
