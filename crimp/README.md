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

## Benchmark

Bytes, smaller is better. 7-Zip 23.01 `-mx=9 -m0=lzma2:d=256m:fb=273`, ZPAQ 7.15 `-m5`. Every Crimp archive was unpacked and
compared with the original. "Held out" files were never used while tuning; the list was fixed before the first run.

| File | Held out | Original | 7-Zip | ZPAQ | Crimp | Crimp Max |
|---|---|--:|--:|--:|--:|--:|
| dickens |  | 10,192,446 | 2,831,068 | 2,094,795 | 2,163,597 | 2,087,058 |
| logs2k |  | 2,643,554 | 164,092 | 114,417 | 111,537 | 99,736 |
| mozilla |  | 51,220,480 | 13,312,902 | 12,041,107 | 12,456,966 | 11,468,532 |
| mr |  | 9,970,564 | 2,748,446 | 2,181,357 | 1,993,542 | 1,885,338 |
| nci |  | 33,553,445 | 1,449,349 | 1,251,157 | 1,178,933 | 1,075,233 |
| ooffice |  | 6,152,192 | 2,424,759 | 1,766,602 | 1,827,112 | 1,650,189 |
| osdb |  | 10,085,684 | 2,845,835 | 2,204,790 | 2,324,021 | 2,221,644 |
| reymont |  | 6,627,202 | 1,316,211 | 956,551 | 981,149 | 899,677 |
| samba |  | 21,606,400 | 3,731,466 | 3,053,870 | 3,152,101 | 2,996,614 |
| sao |  | 7,251,944 | 4,413,926 | 3,899,306 | 3,969,908 | 3,857,106 |
| webster |  | 41,458,703 | 8,370,658 | 5,666,884 | 5,987,657 | 5,586,293 |
| x-ray |  | 8,474,240 | 4,479,871 | 3,669,751 | 3,716,202 | 3,660,516 |
| xml |  | 5,345,280 | 435,212 | 326,995 | 326,814 | 297,587 |
| already-compressed.png | yes | 466,706 | 466,891 | 466,550 | 466,218 | 466,070 |
| countries.csv | yes | 15,242,657 | 3,129,273 | 2,844,373 | 2,448,754 | 2,085,954 |
| django-source.tar | yes | 49,960,960 | 6,675,331 | 5,464,897 | 5,723,032 | 5,395,859 |
| other-logs | yes | 1,815,321 | 137,903 | 102,043 | 99,564 | 88,811 |
| photo-astronaut.bmp | yes | 786,486 | 518,983 | 402,144 | 373,982 | 353,135 |
| photo-coffee.bmp | yes | 720,054 | 505,513 | 381,855 | 398,614 | 368,914 |
| program.so | yes | 25,094,609 | 4,252,661 | 3,981,239 | 4,092,874 | 3,505,764 |

- Totals against 7-Zip: Max is 22% smaller on both groups; Normal is 17% smaller on the tuning group and 13% on the held-out one.
- Speed, one thread per job, four jobs at once on a 2.1 GHz Xeon: 7-Zip packs at about 1.1 MB/s, Crimp 0.5, Crimp Max 0.3, ZPAQ 0.4.
- **Unpacking is as slow as packing** (0.5 and 0.3 MB/s). 7-Zip unpacks many times faster.
- ZPAQ still wins on `osdb`. Research compressors such as paq8 and cmix were not tested and are likely to be smaller still.
- Already compressed files (JPEG, PNG, MP4, ZIP) do not shrink in any useful way.

Sources: Silesia corpus; loghub 2k samples (first ten systems, then six others); Django 5.0; OWID CO2 data;
the largest library in the SciPy wheel; scikit-image sample photos saved as BMP.
