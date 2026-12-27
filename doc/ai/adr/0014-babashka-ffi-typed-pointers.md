# ADR 0014: typed pointer arguments in callbacks

## Status

Proposed 2026-12-27. Not implemented. It waits for a library with several
callbacks that take pointers to fixed-size structs.

## Context

A callback receives a `:pointer` argument as a zero-size pointer. To read it,
the callback gives it a size first:

```clojure
(ffi/callback arena
              (fn [cur] (ffi/read (ffi/reinterpret cur cursor-size) row))
              [:pointer] :int)
```

Five callbacks in `examples/sqlite_vtab.cljc` do this for the cursor.

## Proposal

The argument type `[:pointer T]` passes a pointer with the size of T. T is a
type keyword or a layout.

```clojure
(ffi/callback arena
              (fn [cur] (ffi/read cur row))
              [[:pointer cursor]] :int)
```

- The argument is a view of the memory of C, not a copy. SQLite needs this,
  because the callback writes to the cursor.
- NULL stays a zero-size pointer. FFM gives a NULL pointer the size of T, so
  the JVM side cannot take the FFM result as is.
- The type `[:pointer :int]` covers one int. An access past it throws.
- The size is computed once, when the callback is created. See ADR 0007.
- The C signature is that of `:pointer`.

## Other libraries

| library | type | what the callback gets | checked by |
|---|---|---|---|
| Java FFM | `ADDRESS.withTargetLayout(T)` | a view with the size of T | running it |
| Python ctypes | `POINTER(S)` | a view without bounds | running it |
| Python cffi | `struct s *` | a view without bounds | running it |
| Ruby FFI | `S.ptr` | a struct object on the pointer | reading the source |
| coffi | `[::mem/pointer T]` | a copy, a map for a struct | reading the source |

No typed form was found in jolt.ffi or dtype-next. The notation is that of
coffi with a different meaning, so the guide must say that the argument is not
a copy.

## Cost

Best times of one callback in ns on macOS, Apple silicon, including the call
into C:

| callback body | bb | JVM |
|---|---|---|
| pointer unused | 63 | 35 |
| `reinterpret` | 88 | 42 |
| `reinterpret` and `read` through a place | 113 | 50 |

A typed pointer saves at most the `reinterpret` call, 25 ns in bb and 7 ns on
the JVM.

## Reasons to wait

- Few callbacks have a fixed size to declare. In this repository these are the
  virtual table example and the `qsort` comparator in `examples/tcc.clj`.
- Most callbacks take a pointer and a count, such as `argv` and `argc`. The
  callbacks of `examples/sqlite.cljc`, `examples/quickjs.clj`,
  `examples/javascriptcore.clj` and `examples/portaudio.clj` do. T has a fixed
  size, so `[:pointer T]` does not cover them.
- A wrong T permits out-of-bounds access. A zero-size pointer throws, and
  `reinterpret` shows the size at the place of use.
- The type `[:pointer T]` is an error today, "unknown layout kind :pointer".
  Adding it later breaks no code.

## Open questions

- Whether a `cfn` return type and a struct field take `[:pointer T]` too. The
  `localtime` and `errno` functions of C return pointers to a fixed size.
- Whether a `cfn` argument type takes it, and if so, whether the size of the
  argument is checked.
