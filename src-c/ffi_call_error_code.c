/* Calls ffi_call and stores the error codes before anything else runs. */
#include <errno.h>
#ifdef _WIN32
#include <windows.h>
#endif

extern void ffi_call(void *cif, void (*fn)(void), void *rvalue, void **avalues);

/* codes[0] is errno, codes[1] is GetLastError, or errno outside Windows. */
void babashka_ffi_call_error_code(void *cif, void (*fn)(void), void *rvalue,
                                  void **avalues, int *codes) {
    errno = 0;
#ifdef _WIN32
    SetLastError(0);
#endif
    ffi_call(cif, fn, rvalue, avalues);
#ifdef _WIN32
    codes[1] = (int) GetLastError();
    codes[0] = errno;
#else
    codes[0] = codes[1] = errno;
#endif
}
