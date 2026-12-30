package babashka.ffi.impl;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Optional;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.word.PointerBase;
import org.graalvm.word.WordFactory;

/** Calls ffi_call through an FFM downcall that captures the error code.
 * The image has to export ffi_call. */
public final class LibffiCapture {
    private LibffiCapture() {}

    // A constant of the image, so the call compiles to a direct stub call. The
    // image build of GraalVM 25.0.x fails on it, so there it is null.
    private static final MethodHandle CONSTANT =
        System.getProperty("java.vendor.version", "").contains("GraalVM 25.0.") ? null : makeHandle();

    // Made on first use if CONSTANT is null. A call through it takes about 5 us.
    private static MethodHandle handle;

    private static MethodHandle makeHandle() {
        return Linker.nativeLinker().downcallHandle(
            FunctionDescriptor.ofVoid(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                                      ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
            Linker.Option.captureCallState(
                Linker.Option.captureStateLayout().memberLayouts().stream()
                    .map(MemoryLayout::name).flatMap(Optional::stream).toArray(String[]::new)));
    }

    private static final class Posix {
        @CFunction("dlsym")
        static native PointerBase dlsym(PointerBase handle, PointerBase name);
    }

    private static final class Windows {
        @CFunction("GetModuleHandleA")
        static native PointerBase getModuleHandle(PointerBase name);

        @CFunction("GetProcAddress")
        static native PointerBase getProcAddress(PointerBase module, PointerBase name);
    }

    // Found on first use: an address from the image build is not valid later.
    private static MemorySegment ffiCall;

    private static synchronized MemorySegment ffiCall() {
        if (ffiCall == null) {
            PointerBase name = WordFactory.pointer(Arena.global().allocateFrom("ffi_call").address());
            long address;
            if (Platform.includedIn(Platform.WINDOWS.class)) {
                address = Windows.getProcAddress(Windows.getModuleHandle(WordFactory.nullPointer()), name)
                    .rawValue();
            } else {
                // RTLD_DEFAULT
                long handle = Platform.includedIn(Platform.DARWIN.class) ? -2L : 0L;
                address = Posix.dlsym(WordFactory.pointer(handle), name).rawValue();
            }
            if (CONSTANT == null) handle = makeHandle();
            ffiCall = MemorySegment.ofAddress(address);
        }
        return ffiCall;
    }

    /** Returns true if the image exports ffi_call. */
    public static boolean available() {
        return ffiCall().address() != 0;
    }

    /** Calls ffi_call and writes the error codes to state. */
    public static void call(MemorySegment state, long cif, long fn, long rvalue, long avalues) {
        try {
            MemorySegment target = ffiCall();
            if (CONSTANT != null) {
                CONSTANT.invokeExact(target, state, cif, fn, rvalue, avalues);
            } else {
                handle.invokeExact(target, state, cif, fn, rvalue, avalues);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }
}
