package babashka.ffi.impl;

import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunction.Transition;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.word.PointerBase;
import org.graalvm.word.WordFactory;

/** Libffi entry points that bind at link time.
 * Native images that link libffi make this class reachable. */
public final class Libffi {
    private Libffi() {}

    // ffi_call can block or call Java through a callback.
    @CFunction(value = "ffi_prep_cif", transition = Transition.TO_NATIVE)
    private static native int ffi_prep_cif(PointerBase cif, int abi, int nargs,
                                           PointerBase rtype, PointerBase atypes);

    @CFunction(value = "ffi_call", transition = Transition.TO_NATIVE)
    private static native void ffi_call(PointerBase cif, PointerBase fn,
                                        PointerBase rvalue, PointerBase avalues);

    // src-c/ffi_call_error_code.c, linked next to libffi
    @CFunction(value = "babashka_ffi_call_error_code", transition = Transition.TO_NATIVE)
    private static native void ffi_call_error_code(PointerBase cif, PointerBase fn,
                                                   PointerBase rvalue, PointerBase avalues,
                                                   PointerBase codes);

    @CFunction(value = "ffi_prep_cif_var", transition = Transition.TO_NATIVE)
    private static native int ffi_prep_cif_var(PointerBase cif, int abi,
                                               int nfixed, int ntotal,
                                               PointerBase rtype, PointerBase atypes);

    @CFunction(value = "ffi_closure_alloc", transition = Transition.TO_NATIVE)
    private static native PointerBase ffi_closure_alloc(long size, PointerBase code);

    @CFunction(value = "ffi_prep_closure_loc", transition = Transition.TO_NATIVE)
    private static native int ffi_prep_closure_loc(PointerBase closure, PointerBase cif,
                                                   PointerBase fun, PointerBase userData,
                                                   PointerBase codeloc);

    @CFunction(value = "ffi_closure_free", transition = Transition.TO_NATIVE)
    private static native void ffi_closure_free(PointerBase closure);

    // This leaf function returns a constant.
    @CFunction(value = "ffi_get_version", transition = Transition.NO_TRANSITION)
    private static native CCharPointer ffi_get_version();

    /** Returns the linked libffi version. */
    public static String version() {
        return CTypeConversion.toJavaString(ffi_get_version());
    }

    public static int prepCifVar(long cif, int abi, int nfixed, int ntotal,
                                 long rtype, long atypes) {
        return ffi_prep_cif_var(WordFactory.pointer(cif), abi, nfixed, ntotal,
                                WordFactory.pointer(rtype), WordFactory.pointer(atypes));
    }

    public static int prepCif(long cif, int abi, int nargs, long rtype, long atypes) {
        return ffi_prep_cif(WordFactory.pointer(cif), abi, nargs,
                            WordFactory.pointer(rtype), WordFactory.pointer(atypes));
    }

    public static void call(long cif, long fn, long rvalue, long avalues) {
        ffi_call(WordFactory.pointer(cif), WordFactory.pointer(fn),
                 WordFactory.pointer(rvalue), WordFactory.pointer(avalues));
    }

    /** Calls ffi_call and writes errno and the last error, two ints, to codes. */
    public static void callErrorCode(long cif, long fn, long rvalue, long avalues, long codes) {
        ffi_call_error_code(WordFactory.pointer(cif), WordFactory.pointer(fn),
                            WordFactory.pointer(rvalue), WordFactory.pointer(avalues),
                            WordFactory.pointer(codes));
    }

    public static long closureAlloc(long size, long code) {
        return ffi_closure_alloc(size, WordFactory.pointer(code)).rawValue();
    }

    public static int prepClosureLoc(long closure, long cif, long fun, long userData, long codeloc) {
        return ffi_prep_closure_loc(WordFactory.pointer(closure), WordFactory.pointer(cif),
                                    WordFactory.pointer(fun), WordFactory.pointer(userData),
                                    WordFactory.pointer(codeloc));
    }

    public static void closureFree(long closure) {
        ffi_closure_free(WordFactory.pointer(closure));
    }
}
