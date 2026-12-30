# ADR 0015: error codes with :error-code

## Status

Proposed 2026-12-30. Not implemented. The native image part is untested.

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

- In `defcfn` the option goes in the attribute map, next to `:library`. In
  `cfn` it goes in an options map after the return type.
- The result is converted as it is without the option. For `:void` it is nil.
- The code is an int. It has a meaning only if the result reports a failure. A
  successful call can leave the code of an earlier call.
- Any other value throws when the binding is made, and the message lists the
  two valid values.
- A binding without the option returns the plain result and costs the same as
  today.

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
| JVM | `captureCallState` on the handle in the generated class |
| native image with libffi | one registered downcall to `ffi_call` with `captureCallState`, used for every binding with the option |
| native image without libffi | an error when the binding is made |
| Node.js | an error when the binding is made, the documentation of node:ffi does not mention `errno` |

The trampolines use `InvokeCFunctionPointer`. No public way was found to
capture the code there.

## Limits

- The numbers differ per platform. `ECONNRESET` is 54 on macOS, 104 on Linux
  and 10054 in Winsock. A program that branches on a code needs its own table.
- On Windows each C runtime has its own `errno`. The code of a library that uses
  another C runtime is not visible. The documentation of ctypes and of Chez
  Scheme has the same limit.
- On macOS and Linux both values read `errno`. A wrong choice shows only on
  Windows.
- Some functions, such as `strtol`, report an error only through `errno`. They
  need `errno` set to 0 before the call. FFM does not do this, see
  [JDK-8378559](https://bugs.openjdk.org/browse/JDK-8378559).

## Open questions

- Whether the `ffi_call` downcall returns the right code on macOS, Linux and
  Windows, what it costs per call and what it adds to the size of bb.
- Whether the option works with `:&`, `:string` arguments and a callback that
  runs during the call. The functions `open` and `fcntl` are variadic, and
  `open` takes a string that is freed after the call.
- Whether a struct result is supported in the first version. None of the
  checked programs needs it.
