# Changelog

[babashka.ffi](https://github.com/babashka/ffi): call C libraries from
Clojure, babashka and Node.js.

## Unreleased

- [#61](https://github.com/babashka/ffi/issues/61): `read-into!` copies elements from memory into an existing array
- [#62](https://github.com/babashka/ffi/issues/62): `write-array` accepts an index and an element count, to write a range of an array

## 0.2.4 (2026-12-28)

- New: `alloc-from` allocates memory and initializes it with a value. Omitted struct fields are zero. This replaces an `alloc` followed by a `write`
- REPL: a function with an atom or var as `:library` uses the new library after its value changes
- Errors: a statically linked executable names static linking as the cause when it cannot load a library ([#74](https://github.com/babashka/ffi/issues/74))
- Errors: in a native image (such as `bb`), a call through a function pointer throws if the arena of the pointer is closed or confined to another thread
- Errors: on the JVM and in babashka, a `write` of a Java array that is longer than the memory throws before it writes any elements
- Performance: `write` is much faster for Java arrays and JavaScript typed arrays
- Performance: using arrays of many different lengths no longer slows down later reads and writes

## 0.1.3 (2026-11-09)

- [#65](https://github.com/babashka/ffi/issues/65): `write-string` writes a NUL-terminated string into existing memory
- [#64](https://github.com/babashka/ffi/issues/64): `cfn` accepts structs in a variadic signature, as return type and as argument
- [#63](https://github.com/babashka/ffi/issues/63): `callback` accepts struct layouts as argument and return types
- In a native image with libffi, `callback` accepts shapes outside the registered upcall set, such as more than 6 arguments or `:float`
- In a native image with libffi, a callback costs about 30 ns instead of 2 us
- The clj-kondo hook checks the arity of a `defcfn` with types after `:&`
- `read-array`, `write-array` and `copy` accept a zero-size pointer for 0 elements
- On the JVM, a `callback` receives a `:uint`, `:uint32`, `:uint16` or `:uint8` argument without sign extension

## 0.1.2

- Squint compatibility

## 0.1.1

First standalone release of `babashka.ffi`, available on Clojars for JVM
Clojure, ClojureScript and nbb. The library is also built into babashka
1.13.220 and newer.

Call C libraries from JVM Clojure on JDK 25 or newer, or from applications
compiled with GraalVM 25 or newer. ClojureScript, nbb and shadow-cljs can
call C libraries on Node.js 26.1 or newer through `node:ffi`.

The library supports structs passed by value, functions with variable
numbers of arguments, and callbacks. It also provides arenas to manage
memory lifetimes and typed access to native memory.
