# Examples

Each of these uses `babashka.ffi` and runs on either host.
The raylib examples and `tcc.clj` also use
[babashka.artifact](https://github.com/babashka/babashka.artifact).
`javascriptcore.clj` also needs squint. In babashka it adds the dep with
`add-deps`. On the JVM, put squint on the classpath. `quickjs.clj` uses
cheshire and babashka.fs, which babashka includes.

In babashka the namespace is built in:

    bb sqlite.cljc

On the JVM, add this library as a dependency and start with native access
enabled:

    clojure -Sdeps '{:deps {io.github.babashka/ffi {:git/url "https://github.com/babashka/ffi" :git/sha "..."}}}' \
            -J--enable-native-access=ALL-UNNAMED -M sqlite.cljc

The `.cljc` examples also run on Node.js 26.1 or newer with nbb:

    nbb --classpath ../src sqlite.cljc

## Raylib examples

The raylib examples download raylib on first use. To play one without a checkout
of this repository, run its namespace from a git dep:

    bb -Sdeps '{:deps {io.github.babashka/ffi {:git/sha "..." :deps/root "examples"}}}' -m pacman

The other namespaces are `pinball`, `doom` and `helitorus`.

On the JVM, run them from this directory. Leave out `:mac` on Linux and Windows:

    clojure -M:jvm:mac -m pacman

On Node.js, `pinball.cljc` needs an installed raylib (`brew install raylib`, or
the raylib package of your distribution).

## All examples

The guide in [doc/guide.md](../doc/guide.md) explains the API these use.

- `sqlite.cljc` queries an in-memory sqlite database. It needs the sqlite3
  shared library, which macOS and most Linux systems already have.
- `sqlite_vtab.cljc` queries a Clojure vector of maps with SQL, through a sqlite
  virtual table. The module struct is made with `alloc-from`. It needs the
  sqlite3 shared library.
- `structs.clj` returns a struct by value and compares its speed with a
  primitive call.
- `libffi.clj` binds libffi through `babashka.ffi` itself, then calls a
  function that returns a struct by value. The bounded FFI bootstraps an
  unbounded one.
- `javascriptcore.clj` embeds JavaScriptCore: squint compiles ClojureScript
  and the engine evaluates it, without Node.js. JavaScript calls a registered
  bb function back. macOS ships the library. On Linux it is in the
  libjavascriptcoregtk-4.1-0 package.
- `quickjs.clj` embeds QuickJS: it loads squint from node_modules and
  compiles and evaluates ClojureScript inside the engine, without Node.js.
  JavaScript calls a registered bb function back, and `js-require` turns the
  functions of an npm package into a bb namespace. It needs libqjs (`brew install quickjs-ng`, or the source build in the
  header of the script).
- `python.cljc` embeds CPython: it evaluates Python expressions and registers
  a Clojure function as a Python callable. It needs libpython3.
- `helitorus.clj` draws a helix around a torus with raylib.
- `doom.clj` is a raycaster with textures and sprites, also through raylib.
- `pacman.clj` is pac-man with the classic ghost personalities, also through
  raylib. An optional argument limits the run to that many seconds.
- `pinball.cljc` is TheGeez's scittle pinball on raylib: two balls, bumpers,
  a lambda and two flippers. Same optional argument.
- `portaudio.clj` plays an arpeggio through a realtime audio callback and
  reports whether the stream underran (`brew install portaudio`, or the
  PortAudio package of your distribution).
- `gtk4.clj` opens a native window that renders from an atom. A button counts
  clicks and a background thread updates a clock (`brew install gtk4`, or the
  GTK 4 package of your distribution).
- `sdl3.cljc` is a paint program on SDL3. Drag to paint, click a swatch or
  press 1 to 6 to pick a color.
  Every input is read out of the SDL_Event union (`brew install sdl3`, or the
  SDL3 package of your distribution). On macOS the JVM run needs
  `-XstartOnFirstThread` as well, because SDL uses thread 0 for the Cocoa
  event loop.
- `tcc.clj` compiles C functions in memory with TinyCC and calls them. The C
  code calls Clojure functions back. It downloads libtcc on first use. On Linux
  it needs the C library development files, such as libc6-dev.
- `libusb.cljc` lists the USB devices with their IDs and names, like
  `lsusb` (`brew install libusb`, or the libusb package of your
  distribution).
