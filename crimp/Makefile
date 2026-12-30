CXXFLAGS ?= -O3 -march=native
# -ffp-contract=off: the start-up tables must come out identical on every machine
crimp: src/main.cpp src/block.h src/codec.h
	$(CXX) -std=c++17 $(CXXFLAGS) -ffp-contract=off -Wall -Wno-psabi -pthread -o $@ src/main.cpp

web/crimp.wasm: src/wasm.cpp src/block.h src/codec.h
	clang++ --target=wasm32 -std=c++17 -O3 -msimd128 -mbulk-memory -ffp-contract=off -fno-exceptions -fno-rtti -fno-threadsafe-statics \
	  -nostdlib -Wl,--no-entry -Wl,--strip-all -Wl,-z,stack-size=262144 -Wl,--max-memory=4294967296 -o $@ src/wasm.cpp

test: crimp
	sh test.sh
clean:
	rm -f crimp
.PHONY: test clean

web/crimp.wasm.js: web/crimp.wasm
	(printf 'const CRIMP_WASM="'; base64 -w0 web/crimp.wasm; printf '";\n') > $@
web: web/crimp.wasm.js
.PHONY: web
