// crimp: command-line archiver.  Format: see README.md
#include "block.h"
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
namespace fs = std::filesystem;
using namespace crimp;
using std::string; using std::vector;

static const Mem HEAP{[](u64 n) { return calloc(1, n); }, free};
[[noreturn]] static void die(const string& s) { fprintf(stderr, "crimp: %s\n", s.c_str()); exit(1); }
struct Entry { string name; u64 size; fs::path src; };

static std::atomic<u64> doneBytes; static u64 totalBytes; static thread_local u32 lastTick; static bool quiet;
static std::mutex ioMx;
static void tick(u32 i) {
  doneBytes += i >= lastTick ? i - lastTick : 0; lastTick = i;
  if (!quiet && totalBytes) { std::lock_guard<std::mutex> l(ioMx); fprintf(stderr, "\r%3d%%", (int)std::min<u64>(99, doneBytes * 100 / totalBytes)); }
}

template <class F> static void parallel(size_t n, int threads, F f) {
  std::atomic<size_t> next{0}; vector<std::thread> t;
  for (int k = 0; k < std::max(1, std::min<int>(threads, n)); k++) t.emplace_back([&] { for (size_t i; (i = next++) < n;) f(i); });
  for (auto& x : t) x.join();
}

// ---- entry table: "u32 count, then per file: u16 name length, name (UTF-8, '/'), u64 size"
static void put(vector<u8>& v, u64 x, int n) { while (n--) { v.push_back(x); x >>= 8; } }

static string ext(const string& s) { auto d = s.find_last_of("./"); return d == string::npos || s[d] == '/' ? "" : s.substr(d); }

static int compress(const string& out, const vector<string>& in, int level, int threads, bool force, bool verify) {
  if (fs::exists(out) && !force) die(out + " already exists (use -f to replace it)");
  vector<Entry> e; std::error_code ec;
  auto outAbs = fs::weakly_canonical(out, ec);
  auto add = [&](const fs::path& p, const string& name) {
    if (fs::exists(outAbs) && fs::equivalent(p, outAbs, ec)) return;
    if (name.size() > 65535) die("name too long");
    e.push_back({name, fs::file_size(p), p});
  };
  for (auto& s : in) {
    fs::path p = fs::path(s).lexically_normal(); if (p.filename().empty()) p = p.parent_path();
    if (!fs::exists(p)) die("not found: " + s);
    fs::path abs = fs::absolute(p).lexically_normal(); if (abs.filename().empty()) abs = abs.parent_path();
    string base = abs.filename().generic_string();
    if (fs::is_directory(p)) {
      for (auto it = fs::recursive_directory_iterator(p); it != fs::recursive_directory_iterator(); ++it) {
        if (it->is_symlink()) { fprintf(stderr, "skipping link %s\n", it->path().c_str()); if (it->is_directory()) it.disable_recursion_pending(); continue; }
        if (it->is_regular_file()) add(it->path(), base + "/" + it->path().lexically_relative(p).generic_string());
      }
    } else if (fs::is_regular_file(p)) add(p, base);
    else die("not a regular file: " + s);
  }
  if (e.empty()) die("nothing to compress");
  std::stable_sort(e.begin(), e.end(), [](const Entry& a, const Entry& b) { return std::make_pair(ext(a.name), a.name) < std::make_pair(ext(b.name), b.name); });
  for (size_t i = 1; i < e.size(); i++) for (size_t j = i; j-- > 0 && ext(e[j].name) == ext(e[i].name);) { if (e[j].name == e[i].name) die("two inputs have the same name: " + e[i].name); break; }

  vector<u8> table; put(table, e.size(), 4);
  for (auto& x : e) { put(table, x.name.size(), 2); table.insert(table.end(), x.name.begin(), x.name.end()); put(table, x.size, 8); }
  if (table.size() > MAXBLOCK) die("too many files");

  // Plan blocks: small neighbours share a block; x86 programs get their own.
  struct Piece { size_t f; u64 off; u32 len; }; struct Plan { vector<Piece> p; u32 n = 0; bool x86 = false; };
  vector<Plan> plan;
  for (size_t f = 0; f < e.size(); f++) {
    u8 h[20] = {0}; { std::ifstream s(e[f].src, std::ios::binary); s.read((char*)h, 20); }
    bool x86 = (h[0] == 'M' && h[1] == 'Z') || (!memcmp(h, "\x7f" "ELF", 4) && (h[18] == 3 || h[18] == 62));
    u64 off = 0;
    while (off < e[f].size) {
      if (plan.empty() || plan.back().n == MAXBLOCK || plan.back().x86 != x86) { plan.emplace_back(); plan.back().x86 = x86; }
      Plan& q = plan.back(); u32 l = std::min<u64>(MAXBLOCK - q.n, e[f].size - off);
      q.p.push_back({f, off, l}); q.n += l; off += l;
    }
  }
  totalBytes = 0; for (auto& x : e) totalBytes += x.size; u64 raw = totalBytes; if (verify) totalBytes *= 2;

  string tmp = out + ".part"; FILE* o = fopen(tmp.c_str(), "wb"); if (!o) die("cannot write " + tmp);
  auto w = [&](const void* p, size_t n) { if (fwrite(p, 1, n, o) != n) { fclose(o); fs::remove(tmp); die("write failed (disk full?)"); } };
  u8 hdr[8] = {'C', 'R', 'M', 'P', 1, 0, 0, 0}; w(hdr, 8);
  vector<u8> tb(bound(table.size())); w(tb.data(), packBlock(table.data(), table.size(), 1, 22, false, tb.data(), HEAP, 0));
  vector<vector<u8>> res(plan.size()); size_t flushed = 0; std::mutex mx; string err;
  parallel(plan.size(), threads, [&](size_t i) {
    { std::lock_guard<std::mutex> l(mx); if (!err.empty()) return; }
    auto fail = [&](const string& s) { std::lock_guard<std::mutex> l(mx); if (err.empty()) err = s; };
    try {
      Plan& q = plan[i]; vector<u8> b(q.n), z(bound(q.n)); u32 at = 0;
      for (auto& p : q.p) {
        std::ifstream s(e[p.f].src, std::ios::binary); s.seekg(p.off); s.read((char*)b.data() + at, p.len);
        if (s.gcount() != p.len) return fail("cannot read (or it changed while reading): " + e[p.f].src.string());
        at += p.len;
      }
      lastTick = 0; u32 n = packBlock(b.data(), q.n, level, 25, q.x86, z.data(), HEAP, tick);
      if (!n) return fail("out of memory (try -t 1)");
      z.resize(n); z.shrink_to_fit();
      if (verify) { lastTick = 0; int r = unpackBlock(z.data(), b.data(), HEAP, tick); if (r) return fail(r == 2 ? "out of memory (try -t 1)" : "self-check failed; nothing was written"); }
      std::lock_guard<std::mutex> l(mx); res[i] = std::move(z);
      while (flushed < res.size() && !res[flushed].empty()) { w(res[flushed].data(), res[flushed].size()); vector<u8>().swap(res[flushed]); flushed++; }
    } catch (std::bad_alloc&) { fail("out of memory (try -t 1)"); }
  });
  if (fclose(o) && err.empty()) err = "write failed (disk full?)";
  if (!err.empty()) { fs::remove(tmp); die(err); }
  fs::rename(tmp, out); u64 z = fs::file_size(out);
  if (!quiet) fprintf(stderr, "\r");
  if (!quiet) printf("%zu file%s, %llu -> %llu bytes (%.1f%% smaller)%s\n", e.size(), e.size() == 1 ? "" : "s", (unsigned long long)raw, (unsigned long long)z, raw ? 100.0 - 100.0 * z / raw : 0.0, verify ? ", verified" : "");
  return 0;
}

static bool safeName(const string& s) {
  if (s.empty() || s[0] == '/' || s.find('\\') != string::npos || s.find(':') != string::npos || s.find('\0') != string::npos) return false;
  for (auto& c : fs::path(s)) if (c == ".." || c == "." || c.empty()) return false;
  return true;
}

static int extract(char mode, const string& arc, const string& dir, int threads, bool force) {
  std::ifstream f(arc, std::ios::binary); if (!f) die("cannot open " + arc);
  u64 size = fs::file_size(arc); u8 h[8]; f.read((char*)h, 8);
  if (size < 8 || memcmp(h, "CRMP", 4)) die("not a crimp archive");
  if (h[4] != 1) die("made by a newer version of crimp");
  struct Blk { u64 off; BlockInfo bi; u64 raw; }; vector<Blk> bl; u64 at = 8, raw = 0;
  while (at < size) {
    u8 b[BHDR]; f.seekg(at); f.read((char*)b, BHDR); BlockInfo bi;
    if (f.gcount() != BHDR || peekBlock(b, size - at, bi)) die("archive is damaged or cut short");
    if (!bl.empty()) { bl.push_back({at, bi, raw}); raw += bi.raw; } else bl.push_back({at, bi, 0});
    at += bi.total;
  }
  if (bl.empty()) die("archive is damaged or cut short");
  auto load = [&](const Blk& b, vector<u8>& out, std::ifstream& s) {
    vector<u8> z(b.bi.total); s.clear(); s.seekg(b.off); s.read((char*)z.data(), z.size()); out.resize(b.bi.raw);
    return (u64)s.gcount() != z.size() ? 1 : unpackBlock(z.data(), out.data(), HEAP, tick);
  };
  quiet = quiet || mode == 'l'; totalBytes = raw;
  vector<u8> t; { bool q = quiet; quiet = true; if (load(bl[0], t, f)) die("archive is damaged (file list)"); quiet = q; }
  vector<Entry> e; size_t p = 0; u64 sum = 0;
  auto get = [&](int n) { if (p + n > t.size()) die("archive is damaged (file list)"); u64 v = 0; for (int i = 0; i < n; i++) v |= (u64)t[p + i] << 8 * i; p += n; return v; };
  for (u64 c = get(4); c--;) {
    size_t l = get(2); if (p + l > t.size()) die("archive is damaged (file list)");
    string nm((char*)t.data() + p, l); p += l; u64 s = get(8); if (s > raw - sum) die("archive is damaged (file list)");
    e.push_back({nm, s, {}}); sum += s;
  }
  if (sum != raw) die("archive is damaged or cut short");
  if (mode == 'l') { for (auto& x : e) printf("%12llu  %s\n", (unsigned long long)x.size, x.name.c_str()); return 0; }

  vector<u64> start(e.size() + 1); for (size_t i = 0; i < e.size(); i++) start[i + 1] = start[i] + e[i].size;
  if (mode == 'x') {
    fs::path base = dir.empty() ? "." : dir; fs::create_directories(base); fs::path cb = fs::canonical(base);
    for (auto& x : e) {
      if (!safeName(x.name)) die("unsafe file name in archive: " + x.name);
      x.src = base / fs::path(x.name);
      if (fs::exists(fs::symlink_status(x.src)) && !force) die(x.src.string() + " already exists (use -f to replace files)");
    }
    for (auto& x : e) {
      fs::create_directories(x.src.parent_path());
      auto rel = fs::canonical(x.src.parent_path()).lexically_relative(cb);       // a link must not lead outside
      if (rel.empty() || *rel.begin() == "..") die("refusing to write outside the target folder: " + x.name);
      if (fs::is_symlink(x.src)) fs::remove(x.src);
      std::ofstream o(x.src, std::ios::binary | std::ios::trunc); if (!o) die("cannot write " + x.src.string());
      o.close(); fs::resize_file(x.src, x.size);
    }
  }
  std::mutex mx; string err;
  parallel(bl.size() - 1, threads, [&](size_t k) {
    { std::lock_guard<std::mutex> l(mx); if (!err.empty()) return; }
    auto fail = [&](const string& s) { std::lock_guard<std::mutex> l(mx); if (err.empty()) err = s; };
    try {
      const Blk& b = bl[k + 1]; std::ifstream s(arc, std::ios::binary); vector<u8> d; lastTick = 0;
      int r = load(b, d, s); if (r) return fail(r == 2 ? "out of memory (try -t 1)" : "archive is damaged; extracted files are incomplete");
      if (mode != 'x') return;
      size_t i = std::upper_bound(start.begin(), start.end(), b.raw) - start.begin() - 1;
      for (; i < e.size() && start[i] < b.raw + d.size(); i++) {
        u64 a = std::max(start[i], b.raw), z = std::min(start[i + 1], b.raw + d.size()); if (a >= z) continue;
        std::fstream o(e[i].src, std::ios::binary | std::ios::in | std::ios::out); o.seekp(a - start[i]); o.write((char*)d.data() + (a - b.raw), z - a); o.close();
        if (!o) return fail("cannot write " + e[i].src.string());
      }
    } catch (std::bad_alloc&) { fail("out of memory (try -t 1)"); }
  });
  if (!err.empty()) { fprintf(stderr, "\n"); die(err); }
  if (!quiet) fprintf(stderr, "\r");
  if (!quiet) printf("%zu file%s, %llu bytes: %s\n", e.size(), e.size() == 1 ? "" : "s", (unsigned long long)raw, mode == 't' ? "archive is intact" : "extracted");
  return 0;
}

int main(int argc, char** argv) try {
  int level = 1, threads = std::min(4u, std::max(1u, std::thread::hardware_concurrency())); bool force = false, verify = true; string dir; vector<string> a;
  bool opts = true;
  for (int i = 1; i < argc; i++) {
    string s = argv[i];
    if (!opts || s.size() < 2 || s[0] != '-') { a.push_back(s); continue; }
    if (s == "--") opts = false;
    else if (s == "--max") level = 2; else if (s == "-f") force = true; else if (s == "-q") quiet = true;
    else if (s == "--no-verify") verify = false;
    else if (s == "-t" && i + 1 < argc) threads = std::max(1, atoi(argv[++i]));
    else if (s == "-o" && i + 1 < argc) dir = argv[++i];
    else die("unknown option " + s);
  }
  string c = a.empty() ? "" : a[0];
  if (c == "c" && a.size() >= 3) return compress(a[1], {a.begin() + 2, a.end()}, level, threads, force, verify);
  if ((c == "x" || c == "t" || c == "l") && a.size() == 2) return extract(c[0], a[1], dir, threads, force);
  puts("crimp c out.crimp FILE|FOLDER...   compress      (--max smaller but slower, -f replace, --no-verify)\n"
       "crimp x in.crimp [-o FOLDER]       extract       (-f replace existing files)\n"
       "crimp t in.crimp                   test\n"
       "crimp l in.crimp                   list\n"
       "-t N: threads (each needs about 80 MB, or up to 700 MB with --max), -q: quiet");
  return a.empty() ? 0 : 2;
} catch (std::exception& e) { die(e.what()); }
