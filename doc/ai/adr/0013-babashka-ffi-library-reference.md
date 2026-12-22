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

On the JVM the comparison is a `guardWithTest` in the `MutableCallSite` of the
generated class. The other paths use the `Following` type, which keeps the
binding made for the last value.

ADR 0007 still applies: a call does not resolve unless the value changed.

## Cost

Medians in ns on macOS, Apple silicon:

| call | before | library map | atom |
|---|---|---|---|
| JVM, `add(int, int)` | 3.1 | 3.1 | 3.0 |
| JVM, 8 bindings in turn | 5.9 | 5.9 | 6.1 |
| JVM, a struct argument and return | 136 | 139 | 137 |
| native image, `add(int, int)` | 32.8 | 32.6 | 35.9 |
| native image, 8 bindings in turn | 33.4 | 33.1 | 36.4 |
| native image, a struct argument and return | 568 | 559 | 563 |

## Consequences

- A binding with an atom or var no longer keeps the library of its first call.
  Code that needs that passes the library map.
- A cleanup function with an atom frees memory of the old library with the
  new library. Bind it with the library map at the time of the allocation.
- A changed C signature needs a new `defcfn`.
- On Node.js a binding keeps the library of the first call. `ffi.cljs` is not
  changed.
