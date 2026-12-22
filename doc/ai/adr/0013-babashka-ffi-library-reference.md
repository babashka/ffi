# ADR 0013: a binding follows an atom or var as :library

## Status

Proposed 2026-12-22. The implementation is on branch `follow-library-ref` of
babashka/ffi and is not merged.

## Context

A binding resolves its symbol on the first call and keeps the address. After
the C code is rebuilt and loaded from a new path, every `defcfn` form must be
evaluated again, and a function value captured before that calls the old
library without an error.

Three designs were tried:

| design | a captured function after a reload | risk |
|---|---|---|
| evaluate the bindings again | calls the old library | none |
| load in an arena, close it to unload | throws | closing a shared arena during a call on another thread crashes a native image |
| resolve again when the library value changes | calls the new library | none found |

## Decision

A binding follows a `:library` value that is an `IRef`. This includes atoms,
vars and the vars of babashka. Every other value keeps the library of the first
call: a library map, a function, a `delay`, a `promise`, a volatile and a custom
`IDeref`. A custom `IDeref` can return a new library map on each `deref`, so
following it could resolve the symbol on every call.

Each call compares the value of the reference with the value of the last
resolution, by identity. A different value resolves the symbol again. The old
library stays loaded, so a call that is running finishes.

The `Binding` type keeps the binding made for the last value and makes a new
one when the value changes. A `guardWithTest` in the `MutableCallSite` of the
generated class was tried for scalar calls on the JVM. It saved 1 to 4 ns per
call and needed a second mechanism.

ADR 0007 still applies: a call does not resolve unless the value changed.

## Cost

Medians in ns on macOS, Apple silicon:

| call | main, library map | library map | atom |
|---|---|---|---|
| JVM, `add(int, int)` | 2.7 | 2.8 | 4.2 |
| JVM, 8 bindings in turn | 2.4 | 2.4 | 6.1 |
| JVM, a struct argument and return | 96 | 95 | 122 |
| native image, `add(int, int)` | 30.1 | 30.0 | 35.1 |
| native image, 8 bindings in turn | 29.3 | 29.3 | 35.1 |
| native image, a struct argument and return | 378 | 383 | 383 |

## Consequences

- A binding with an atom or var no longer keeps the library of its first call.
  Code that needs that passes the library map.
- A cleanup function with an atom frees memory of the old library with the
  new library. Free that memory before the reload, or bind the cleanup function
  with the library map.
- The `reinterpret` function could keep the library that its cleanup function
  has at the time of the call. This is not done. It would not cover a cleanup
  function that wraps the binding.
- A changed C signature needs a new `defcfn`.
- On Node.js a binding keeps the library of the first call. `ffi.cljs` is not
  changed.
