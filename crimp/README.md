# Crimp

A small file compressor that trades time for size. One C++ engine (context mixing and
arithmetic coding), two front ends that read and write the same `.crimp` files:

- **Command line** (Linux, macOS): `make`, then `./crimp` for help.
- **Web page** (phone or computer, nothing uploaded): `web/index.html`, with `app.js` and `crimp.wasm.js` beside it.
  `make web` rebuilds the WebAssembly part (needs clang and wasm-ld).

```
./crimp c out.crimp FILE|FOLDER...    # add --max for smaller but slower
./crimp x out.crimp -o FOLDER
```

Every archive is unpacked and compared before it is kept, unless you pass `--no-verify`.
Permissions, dates, links and empty folders are not stored.
The format is new and only Crimp reads it: do not make it your only backup.

`make test` runs round trips, damaged archives and hostile file names.
