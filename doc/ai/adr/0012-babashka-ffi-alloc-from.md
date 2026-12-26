# ADR 0012: alloc-from writes an init value to new memory

## Status

Accepted 2026-12-26. Proposed 2026-11-24. Implemented on branch
`alloc-from-bulk` of babashka/ffi.

## Context

Many C APIs take an options struct in which a zero field means the default.
C callers fill one with a designated initializer, `&(cui_box){ .pad = 32 }`,
and set two of forty fields. CUI, sokol and libuv options structs work this
way.

`write` takes a struct value only with every field present, so the caller
either writes each field through a place or merges the value over a map of
zeros. Neither coffi nor jolt.ffi has a shorter form. coffi throws a
NullPointerException on a missing number field, and jolt.ffi has the same
rule as babashka.ffi. LuaJIT FFI (`ffi.new(ct, init)`) and Python ctypes
(`Box(pad=32)`) fill the named fields and zero the rest.

Cost of one `cui_box` with two fields set, in ns:

| approach | bb | JVM |
|---|---|---|
| alloc only | 265 | 262 |
| alloc, a place made per field | 830 | 613 |
| alloc, cached places | 673 | 359 |
| alloc, write merged over zeros | 3580 | 1463 |

## Decision

`(alloc-from arena t init)` allocates zeroed memory of type t, with natural
alignment, and writes init to it. t is a type keyword or a layout. A struct
value may omit fields, and an array value may omit trailing elements. An
unknown field and an array value longer than the layout are errors. A union
value is a member pair, as in `write`. A string for a `:string` field, or for
t `:string`, is copied into the same arena, so it lives as long as the
memory.

The name follows FFM's `SegmentAllocator.allocateFrom(layout, value)`. It
differs from FFM in two ways. FFM's varargs `allocateFrom(JAVA_INT, 1, 2, 3)`
takes its size from the values, and alloc-from takes it from the layout and
pads a short value with zeros. A struct init value is a babashka.ffi
addition.

The encoder takes an `init?` flag and the init codec is cached per layout,
next to the encode and decode codecs.

A Java array of the element type is copied in bulk, as `write-array` does. On
Node.js this is a typed array. `:bool` and `:pointer` elements are encoded one by
one, because their values are not raw bytes. The element encoders of an array
are made on first use, so a bulk copy does not create one per element.

alloc-from takes no alignment. A 4-arity `(alloc-from arena t alignment
init)` can be added later.

## Alternatives

Let the third argument of `alloc` be the alignment if it is an integer and
init otherwise. FFM, coffi and jolt.ffi take an alignment on the allocator,
and none reads one argument as an alignment or a value by its type.
`(alloc arena [:array :int 4] 8)` and `(alloc arena [:array :int 4] [8])`
would look alike and do different things, and LuaJIT's
`ffi.new("int[4]", 8)` fills all four elements with 8. `(alloc arena :int 42)`
must stay an alignment, so a scalar could not take a start value. An
alignment given as `8.0` or `nil` with a layout would become init and throw a
struct error.

Let `write` take a partial struct value. On memory that was written before,
the omitted fields keep their old bytes, and the missing-field error stops
catching a typo in a full value.

## Consequences

ffi.cljs encoder functions take `(arena base v)`, as in ffi.clj, so a
`:string` field can be copied into the init arena on Node.js too.

Mean times on the JVM with criterium, for `cui_box`, in ns. The arena
returns the same 4 KB block on each allocation, which takes 3.5 ns, so the
times show the work babashka.ffi does around it:

| change | call | before | after |
|---|---|---|---|
| size-and-alignment resolves the layout once | alloc of a layout | 114 | 75 |
| a type keyword goes to write | alloc-from :int 42 | 109 | 51 |
| alloc-from resolves the layout once | alloc-from, 2 fields | 218 | 99 |

A cache from the layout vector to its size, alignment and init encoder
brought alloc-from with 2 fields to 52 ns. It was dropped because it is a
third cache on the same key as the layout and codec caches. Most of the
difference is the layout-of lookup, 38 ns for this layout, which a faster
layout cache would remove for every caller.

## Amendment 2026-12-26: use cases, other FFIs, and later additions

The need came from a CUI demo. `cui_box` has 36 fields and a widget sets one
or two. The `write` function rejects the partial map, so the demo carried its own helper
that writes each field through a place. Two examples in this repository also
get shorter. In `examples/python.cljc`, the method table omits `:ml-doc` and
passes the name as a string. In `examples/libffi.clj`, the element list ends in
NULL, which an array layout with one element more than the value writes.

Other libraries with structs that callers fill in part:

| library | struct | fields | evidence |
|---|---|---|---|
| sokol | `sapp_desc` | 36 | the header gives zero-initialized fields a default |
| SQLite | `sqlite3_module` | 25 | `series.c` sets 10 and leaves the others 0 |
| libuv | `uv_process_options_t` | 10 | the `spawn` example sets 3 of a zeroed struct |
| SDL3 GPU | `SDL_GPUColorTargetInfo` | 13 | the test program zeroes it and sets 4 or 5 |

In llama.cpp and miniaudio a C function fills the defaults, so a zeroed struct
is wrong there.

`examples/sqlite_vtab.cljc` uses alloc-from for `sqlite3_module`. It sets 10 of
25 fields and runs on the JVM, babashka and Node.js. SQLite keeps the pointer
after `sqlite3_create_module`, so the arena of the struct and its callbacks
must stay open until the database is closed.

Time per struct of 36 fields in ns, median of a timing loop with 200 structs
per confined arena, on macOS arm64:

| approach | bb, 2 fields | bb, 8 fields | JVM, 2 fields | JVM, 8 fields |
|---|---|---|---|---|
| alloc-from | 215 | 348 | 139 | 202 |
| alloc, a place made per field | 603 | 1907 | 429 | 1189 |
| alloc, cached places | 466 | 1341 | 180 | 315 |
| alloc, write merged over zeros | 1165 | 1362 | 782 | 905 |

Array speed is not a reason for alloc-from. Since
[#86](https://github.com/babashka/ffi/pull/86), `write` copies a Java array of
the element type in bulk.

What others do with an incomplete value for new memory:

| | short array | missing struct field | source |
|---|---|---|---|
| C | rest zero | zero | run |
| Python ctypes | rest zero | zero | run |
| LuaJIT FFI | rest zero, one value is repeated | zero | manual |
| Common Lisp CFFI | rest not written | not written | source code |
| FFM `allocateFrom` | size follows from the values | no struct form | run |
| Go | rest zero | zero | run |
| Rust | compile error | compile error | run |
| Zig | compile error | compile error without a default | run |

alloc-from follows C, ctypes and LuaJIT, without LuaJIT's repeat of a single
value. A short value can hide a wrong length. An `alloc` and a `write` check for a
complete value. ctypes makes the same split: its array constructor takes a
short value and a slice assignment of another length throws.

A Java array with a type keyword, `(alloc-from arena :byte bytes)`, was
implemented on the branch and reverted. With `:byte` and 42 the call allocates
one byte, and with `:byte` and a byte array it allocates one byte per element.
An array therefore takes an array layout.

An array layout without a count, `[:array t]`, has the length of the value.
This replaces the rule above that the size always comes from the layout.
Python cffi `ffi.new("int[]", [1, 2, 3])`, C `int a[] = {1, 2, 3}`, Common Lisp
CFFI and FFM also take the length from the value. Only alloc-from accepts this
layout, and only as t itself. A struct field, an array element, `alloc`, `read`
and `write` need a count. An empty value returns a non-NULL pointer of size 0,
as FFM `allocateFrom` does for an empty array.

A string is copied into the arena of the struct, as in coffi, whose string
type calls `arena.allocateFrom(String)`. ctypes and JNA tie the string to the
struct object. LuaJIT and Python cffi leave its lifetime to the caller, as
`write` does. `write` takes no arena, like FFM `MemorySegment.set`, so it never
allocates.

These calls are errors, so each can be added later:

- A map from index to value for a sparse array, as C and Go allow by index.
- An array layout with count 0.
- An alignment argument.

A frame loop needs a confined arena per frame. Each alloc-from takes new
memory, so a longer-lived arena grows with every frame.
