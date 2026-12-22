/* Compiled twice, with VERSION 1 and 2, to test a change of library. */

#include <stdarg.h>
#include <stdint.h>
#include <string.h>

#ifdef _WIN32
#define EXPORT __declspec(dllexport)
#else
#define EXPORT
#endif

typedef struct { int32_t x, y; } P2;

static int32_t calls = 0;

EXPORT int32_t lib_version(void) { return VERSION; }
EXPORT int32_t lib_calls(void) { return ++calls; }
EXPORT int32_t lib_strlen(const char *s) { return VERSION * 100 + (int32_t)strlen(s); }
EXPORT P2 lib_swap(P2 p) { P2 r = {p.y, p.x * VERSION}; return r; }
EXPORT int32_t lib_sum(int32_t n, ...) {
  va_list args;
  int32_t total = VERSION * 100;
  va_start(args, n);
  while (n--) total += va_arg(args, int32_t);
  va_end(args);
  return total;
}
EXPORT int32_t lib_apply(int32_t (*f)(int32_t), int32_t x) { return f(x) + VERSION; }
