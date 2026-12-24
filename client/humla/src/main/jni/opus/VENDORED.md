# Vendored libopus

- Version: 1.6.1 (released 2026-01-14)
- Source: <https://downloads.xiph.org/releases/opus/opus-1.6.1.tar.gz>
- SHA-256 of the tarball, as published on <https://opus-codec.org/downloads/>:
  `6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1`

The files are unmodified. Left out because nothing here compiles them: `dnn/` (the neural-network
features), `doc/`, `tests/`, the x86 and MIPS directories, and the autotools / CMake / Meson
top-level files.

Built by `client/native/mumla-audio/build.rs` (fixed-point, NEON intrinsics on armv7, no
neural-network features). To upgrade: replace the directories, compare the source lists in
`build.rs` with the `*_sources.mk` files here, and update `PACKAGE_VERSION` there and the version
test in `mumla-audio/src/lib.rs`. `examples/opus_bench.rs` compares CPU use and stream
compatibility between two builds.
