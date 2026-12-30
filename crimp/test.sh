#!/bin/sh
# Round trips, damaged input and unsafe archives. Needs python3.
set -e
C=$PWD/crimp; D=$(mktemp -d); trap 'rm -rf "$D"' EXIT; cd "$D"
python3 - <<'P'
import os, random, struct, math
r = random.Random(1); os.makedirs('in/sub/深い'); w = lambda n, b: open('in/' + n, 'wb').write(b)
w('empty', b''); w('one', b'x'); w('zeros', bytes(300000)); w('noise.jpg', r.randbytes(200000))
w('sub/深い/文字.txt', ('Home Assistant 溫度 21.5\n' * 3000).encode())
w('sub/log.txt', ''.join(f'2026-01-{i%28+1:02} INFO sensor.{i%7} value={r.random():.3f}\n' for i in range(5000)).encode())
for e in '<>':
    for off in (0, 1): w(f'pcm{ord(e)}{off}', b'q' * off + b''.join(struct.pack(e + 'h', int(9000 * math.sin(i / 30) + r.gauss(0, 60))) for i in range(150000)))
w('rgb.bmp', b'BM' + bytes(52) + bytes((x + y * k + r.randrange(6)) & 255 if x + y * k < 256 else 255 for y in range(200) for x in range(300) for k in (0, 1, 1)))
w('prog.exe', b'MZ' + bytes(r.choice(b'\xe8\xe8\xe9\x00\xff\x01\x90') for _ in range(300000)))
for n in (2, 5, 13, 131071, 131072, 131073): w(f'edge{n}', bytes(r.choice(b'ab\n ') for _ in range(n)))
P
for m in "" --max; do
  "$C" c -q $m a$m.crimp in; "$C" t -q a$m.crimp; "$C" x -q a$m.crimp -o out$m; diff -r in out$m/in
done
"$C" l a.crimp | grep -q 文字
if "$C" x -q a.crimp -o out 2>/dev/null; then echo "overwrote without -f"; exit 1; fi
if "$C" c -q a.crimp in 2>/dev/null; then echo "overwrote archive without -f"; exit 1; fi
"$C" x -q -f a.crimp -o out
# every kind of damage must be reported, never crash
"$C" c -q small.crimp in/sub in/pcm601 in/one
python3 - "$C" <<'P'
import subprocess, sys, random, struct, zlib
d = open('small.crimp', 'rb').read(); r = random.Random(2); C = sys.argv[1]
from concurrent.futures import ThreadPoolExecutor
pool = ThreadPoolExecutor(4); jobs = []
def check(b, why, f):
    open(f, 'wb').write(b); p = subprocess.run([C, 't', '-q', '-t', '1', f], capture_output=True)
    assert p.returncode == 1, (why, p.returncode, p.stdout, p.stderr)
def bad(b, why): jobs.append(pool.submit(check, b, why, f'bad{len(jobs)}.crimp'))
for i in list(range(0, 5)) + list(range(8, 28)) + [r.randrange(28, len(d)) for _ in range(40)]:
    b = bytearray(d); b[i] ^= 1 << r.randrange(8); bad(bytes(b), i)
for n in (0, 4, 8, 20, len(d) // 2, len(d) - 1): bad(d[:n], n)
for j in jobs: j.result()
def blk(raw): h = struct.pack('<IIIBBH', len(raw), len(raw), zlib.crc32(raw), 0, 0, 0); return h + struct.pack('<I', zlib.crc32(h)) + raw
for name in (b'../evil', b'/tmp/evil', b'a/../../evil', b'C:\\evil', b''):
    open('evil.crimp', 'wb').write(b'CRMP\1\0\0\0' + blk(struct.pack('<IH', 1, len(name)) + name + struct.pack('<Q', 2)) + blk(b'hi'))
    p = subprocess.run([C, 'x', '-q', 'evil.crimp', '-o', 'safe'], capture_output=True); assert p.returncode == 1 and b'unsafe' in p.stderr, (name, p.stderr)
P
mkdir -p link/in; ln -s /tmp link/in/sub
if "$C" x -q a.crimp -o link 2>/dev/null; then echo "followed a link outside the target"; exit 1; fi
echo "all tests passed"
