// WebAssembly entry points. One instance handles one block, so a bump allocator is enough.
#include "block.h"
using namespace crimp;
extern "C" {
extern unsigned char __heap_base;
__attribute__((import_module("env"), import_name("tick"))) void js_tick(u32);
void* memset(void* d, int c, size_t n) { u8* p = (u8*)d; while (n--) *p++ = c; return d; }
void* memcpy(void* d, const void* s, size_t n) { u8* p = (u8*)d; const u8* q = (const u8*)s; while (n--) *p++ = *q++; return d; }

static u64 top = 0;
static void* get(u64 n) {                        // fresh pages are already zero
  if (!top) top = (u64)&__heap_base;
  u64 a = (top + 63) & ~63ull, e = a + n, have = (u64)__builtin_wasm_memory_size(0) << 16;
  if (e > 0xFFFF0000ull) return 0;
  if (e > have && __builtin_wasm_memory_grow(0, (e - have + 65535) >> 16) == (size_t)-1) return 0;
  top = e; return (void*)(size_t)a;
}
static const Mem M = {get, [](void*) {}};
__attribute__((export_name("alloc"))) void* alloc(u32 n) { return get(n); }
__attribute__((export_name("bound"))) u32 bound_(u32 n) { return bound(n); }
__attribute__((export_name("pack"))) u32 pack(u8* in, u32 n, int level, u32 hcap, int x86, u8* out) { return packBlock(in, n, level, hcap, x86, out, M, js_tick); }
__attribute__((export_name("peek"))) int peek(const u8* p, u32 avail, u32* info) { BlockInfo b = {0, 0}; int r = peekBlock(p, avail, b); info[0] = b.raw; info[1] = b.total; return r; }
__attribute__((export_name("unpack"))) int unpack(const u8* p, u8* out) { return unpackBlock(p, out, M, js_tick); }
}
