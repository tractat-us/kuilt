;; startfill.wat — a `(start)` function that fails on an instruction an engine may
;; refuse with an error of the host language: `memory.fill` over 2^31 - 1 bytes of a
;; one-page memory. The spec makes that a trap. Chicory 1.7.5 throws the JDK's own
;; NullPointerException, where `unreachable` gives its ordinary trap.
;;
;; The module is otherwise the startbomb.wat kernel: memory `1 16` and both ABI
;; exports, so every load-time guard passes and only `(start)` can fail it.
;;
;; To reproduce the START_FILL_PAST_MEMORY bytes in WasmKernelFixtures.kt:
;;   wat2wasm startfill.wat -o startfill.wasm
(module
  (memory (export "memory") 1 16)
  (func (export "warp_alloc") (param i32) (result i32)
    i32.const 0)
  (func (export "warp_run") (param i32 i32) (result i64)
    i64.const 0)
  (func $start
    i32.const 1
    i32.const 0
    i32.const 0x7fffffff
    memory.fill)
  (start $start))
