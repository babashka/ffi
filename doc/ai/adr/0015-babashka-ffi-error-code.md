# ADR 0015: error codes with :error-code

## Status

Proposed 2026-12-30. Not implemented. Probes of the mechanism ran on macOS
arm64 only.

## Context

Many C functions return -1 or NULL on failure and store the reason in `errno`,
or on Windows in the value that `GetLastError` returns. Today a program binds
the accessor and calls it after the function:

```clojure
(ffi/defcfn c-close "close" [:int] :int)
(ffi/defcfn errno-location "__error" [] :pointer) ; macOS

(when (neg? (c-close fd))
  (ffi/read (ffi/reinterpret (errno-location) 4) :int))
```

The host can change `errno` between the two calls. The GraalVM source says in
`LibC.java`: "A safepoint or a Java-to-native transition between them can run
code that overwrites `errno`." FFM has `Linker.Option.captureCallState` for
this reason.

A test on macOS did not reproduce the problem. A `close(-1)` followed by a read
of `errno` returned 9 in all 105,000 calls on the JVM, and in all 105,000 calls
in bb 1.13.233.

## Proposal

The `:error-code` option names the place where the C function stores its error
code. The binding then returns `[result code]`.

```clojure
(ffi/defcfn c-fopen {:error-code :errno} "fopen" [:string :string] :pointer)
(ffi/defcfn strerror "strerror" [:int] :string)

(let [[f errno] (c-fopen path "r")]
  (when (ffi/null? f)
    (throw (ex-info (strerror errno) {:path path :errno errno})))
  f)
```

| value | macOS, Linux | Windows | for |
|---|---|---|---|
| `:errno` | `errno` | `errno` | functions of the C library, such as `fopen` |
| `:last-error` | `errno` | `GetLastError` | functions of the system, such as `connect` and `SetEvent` |

- In `defcfn` the option goes in the attribute map, next to `:library`. Like
  `:library`, it is removed from the metadata of the var, in ffi.clj and in
  ffi.cljs.
- In `cfn` it goes in an options map after the return type, see below.
- The result is converted as it is without the option. For `:void` it is nil.
- The code is an int. It has a meaning only if the result reports a failure. A
  successful call can leave the code of an earlier call.
- Any other value throws when the binding is made, and the message lists the
  two valid values.
- A binding without the option returns the plain result and costs the same as
  today.
- A struct as the return type throws when the binding is made. None of the
  checked programs needs it, and it can be added later.

The arities of `cfn`:

| call | meaning |
|---|---|
| `(cfn sym argtypes rettype)` | as today |
| `(cfn lib sym argtypes rettype)` | as today, the last argument is a keyword or a vector |
| `(cfn sym argtypes rettype opts)` | new, the last argument is a map |
| `(cfn lib sym argtypes rettype opts)` | new |

With four arguments, a map in the last position means options. A return type is
a keyword or a layout vector, never a map.

## Other libraries

A pair as the result:

| library | form |
|---|---|
| Go cgo | `n, err := C.setenv(key, value, 1)` |
| Go on Windows | `Proc.Call` returns two results and the value of `GetLastError` |
| OCaml ctypes | `return_errno` changes the result "from a single value to a pair of values" |
| Chez Scheme | `__errno` and `__get_last_error` make a procedure return two values |
| jolt.ffi | `:capture-native-error true` returns `[result code]` |

A saved copy per thread, read with a second call:

| library | option | reader |
|---|---|---|
| Python ctypes | `use_errno`, `use_last_error` | `get_errno`, `get_last_error` |
| Python cffi | none | `ffi.errno`, `ffi.getwinerror` |
| .NET | `SetLastError = true` | `Marshal.GetLastPInvokeError` |
| Racket | `#:save-errno 'posix` or `'windows` | `saved-errno` |
| JNA | none | `Native.getLastError` |
| Ruby FFI | not checked | `FFI.errno` |

FFM writes the code to a segment that the caller passes as an extra argument.
Nothing was found in coffi. dtype-next has a `check-error` hook around a call
and does not capture the code.

These come from the documentation or the source of each library. None was run.

## Use in jolt programs

Eight projects outside jolt with `:capture-native-error` were checked. They use
it for sockets, files, file locks, `futex`, `mmap` and Win32 processes. The
common form is `(let [[r e] (c-connect fd addr len)] ...)`. Some pass the pair
to a function that throws or returns the result. Several branch on the code, for
example to retry after `EINTR`.

## Alternatives

| design | reason against it |
|---|---|
| a function `errno` that reads the saved code of the thread | a later call with the option replaces the code, and a binding without the option leaves an old code |
| a function `errno` that reads the C variable | the host can change it first |
| capture on every call | in bb it moves calls from a trampoline of 30 ns to libffi at 1 us, and on the JVM one rough measurement gave 7 ns extra on a call of 3 to 6 ns |
| a map `{:result r :errno e}` | the libraries above that return the code use a pair, and a map took 8 ns more than a vector in bb |
| throw on failure | the failure value differs per function, and programs branch on the code |
| a `:check` function in the options | a function on the pair does the same, and it can be added later |
| both codes in one call | no use was found, and a vector as the value can be added later |

The option was first called `:capture`, after `captureCallState`. That name
suggests that a call can capture other things too. The name `:error-code` is a
noun like `:library` and names the second element of the result.

The option changes the return value, so adding it to a binding changes the
callers. The shape is fixed per binding and does not differ per call.

## GetLastError and WSAGetLastError

The documentation of Microsoft calls `WSAGetLastError` "the Windows Sockets
substitute for the Windows GetLastError function". It does not say that both
return the same value. FFM captures them separately.

The proposal reads `GetLastError` for sockets too. The socket code of .NET and
the Winsock bindings of Go do the same. The standard library of Rust calls
`WSAGetLastError`. A `:socket-error` value can be added later.

## Implementation

| host | mechanism |
|---|---|
| JVM | `captureCallState` on the FFM handle |
| native image with libffi | one downcall handle for `ffi_call` with `captureCallState`, used for every binding with the option |
| native image without libffi | an error when the binding is made |
| Node.js | an error when the binding is made, the documentation of node:ffi does not mention `errno` |

An error when the binding is made means that a shared .cljc namespace with such
a `defcfn` does not load on that host. This is intended. A reader conditional
around the binding avoids it.

### JVM

The option `captureCallState` adds a `MemorySegment` parameter in front of the C
arguments. The generated class for scalars takes only longs. The class of `struct-invoker`
in binding.clj has a slot type for a segment, so bindings with the option use
that one. Each call allocates the segment in a confined arena.

| signature | with the option |
|---|---|
| scalars, up to 19 arguments | `struct-invoker` with a segment slot in front |
| `:string` arguments | the same, the C strings go in the same arena |
| struct arguments | the same, the struct path already has an arena per call |
| variadic, tail declared | the same, with `firstVariadicArg` as a second linker option |
| variadic, tail inferred | the same, one cached binding per tail shape |
| more than 19 arguments | the handle with `invokeWithArguments` |
| `:library` is an atom or var | the binding is made again with the option when the value changes |

The limit is 19 because the class takes 20 slots and the segment uses one.

A prototype called `close` and the variadic `open` through the current
`struct-invoker`. They returned -1 with 9 and -1 with 2. In one rough
measurement `close(-1)` took 124 ns with the arena and the pair, and 97 ns
without the option.

### Native image

The trampolines use `InvokeCFunctionPointer`. No public way was found to
capture the code there.

The downcall needs the address of `ffi_call`. The libffi in bb is linked
statically and does not export its symbols, so `(ffi/find-symbol "ffi_call")`
returns nil in bb 1.13.233. Results on macOS arm64 with GraalVM 25.6.5.1:

| route | result |
|---|---|
| symbol exported with a linker flag, FFM default lookup | not found |
| symbol exported with a linker flag, `dlsym` through `@CFunction` | works |
| `CGlobalDataFactory.forSymbol` | works, internal API |

The proposal exports the symbol and uses `dlsym`. The package of
`CGlobalDataFactory` differs between GraalVM 25.0.4 and 25.6.5.1. On macOS the
flag is `-Wl,-exported_symbol,_ffi_call`. Linux needs its own flag.
Windows probably needs `/EXPORT:ffi_call` and `GetProcAddress`.

The handle is a static final field that is initialized when the image is built.
The address is an argument of the call. In this form `close(-1)` returned the
right code in all of 1,000,000 calls, and the capture added about 5 ns to an
`ffi_call` of 100 ns. The Clojure layer is not part of that number.

## Limits

- The numbers differ per platform. `ECONNRESET` is 54 on macOS, 104 on Linux
  and 10054 in Winsock. A program that branches on a code needs its own table.
- On Windows each C runtime has its own `errno`. The code of a library that uses
  another C runtime is not visible. The documentation of ctypes and of Chez
  Scheme has the same limit.
- The function `strerror` is for `:errno`. On Windows the text of a
  `:last-error` code comes from `FormatMessage`.
- A callback that runs during the call can leave its code in the result of the
  outer call. In a test `qsort` returned the 9 of a failed `close` in its
  comparator.
- On macOS and Linux both values read `errno`. A wrong choice shows only on
  Windows.
- Some functions, such as `strtol`, report an error only through `errno`. They
  need `errno` set to 0 before the call. FFM does not do this, see
  [JDK-8378559](https://bugs.openjdk.org/browse/JDK-8378559).

## Open questions

- Whether the `ffi_call` downcall returns the right code on Linux and Windows,
  and what it costs there.
- Which linker flags export `ffi_call` on Linux and Windows, and whether `dlsym`
  finds it in a fully static image.
- What the downcall adds to the size of bb.
- Whether `:&`, `:string` arguments and callbacks work with the option in an
  image. On the JVM, FFM returned the right code for the variadic `open` with a
  string, and for a call with a callback that captures too.
