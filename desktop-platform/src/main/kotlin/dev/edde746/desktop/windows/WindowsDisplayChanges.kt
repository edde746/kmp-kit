package dev.edde746.desktop.windows

import dev.edde746.desktop.DesktopLog
import dev.edde746.desktop.LastError
import dev.edde746.desktop.bind
import dev.edde746.desktop.int
import dev.edde746.desktop.upcall
import dev.edde746.desktop.w
import dev.edde746.desktop.wide
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_SHORT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Calls [onChange] on every `WM_DISPLAYCHANGE` (a display's mode changed, or one came or went) and [onResume] each time
 * the system wakes from sleep (`WM_POWERBROADCAST`; Windows may tell of one wake twice, by its broadcast and by this
 * window's registration, without which it tells nothing on a computer with Modern Standby). Windows broadcasts both to
 * top-level windows only, and the app's window host keeps its own window procedure, so each instance has a hidden
 * top-level window of its own, of a window class of its own, on a thread of its own with its own message pump.
 *
 * The constructor returns once that window is up, and throws [IllegalStateException] when Windows refuses the class or
 * the window. The callbacks run on that thread: hand the work off. What one throws goes to [log] and never reaches
 * Windows. Once [close] returns no callback runs.
 */
public class WindowsDisplayChanges(
    onResume: () -> Unit,
    onChange: () -> Unit,
    private val log: DesktopLog = DesktopLog.SystemLogger,
) : AutoCloseable {
    /** The window's registration for sleep and wake messages (`HPOWERNOTIFY`), on its thread. */
    private var suspendResume: MemorySegment = MemorySegment.NULL

    private val procedure = DisplayChangeProcedure(
        onResume, onChange, log,
        default = { hwnd, msg, wParam, lParam -> Api.defWindowProcW.invokeWithArguments(hwnd, msg, wParam, lParam) as Long },
        quit = {
            if (suspendResume.address() != 0L) Api.unregisterSuspendResumeNotification.invokeWithArguments(suspendResume)
            Api.postQuitMessage.invokeWithArguments(0)
        },
    )

    private val created = CompletableFuture<MemorySegment>()
    private var closed = false

    private val thread = Thread(::run, "display-changes").apply { isDaemon = true; start() }

    /** The hidden window. */
    internal val window: MemorySegment = try {
        created.join()
    } catch (e: CompletionException) {
        thread.join()
        throw e.cause ?: e
    }

    /**
     * Stops listening: the window and its class go, and the thread ends. Called from a callback, it doesn't wait. When
     * Windows refuses the request while the window is still up, it throws [IllegalStateException] and a later call tries
     * again.
     */
    override fun close() {
        synchronized(this) {
            if (closed) return
            // A window is destroyed on its own thread: WM_CLOSE asks it there (DefWindowProc destroys it, and WM_DESTROY
            // ends the pump). A pump that already ended took its window down itself.
            check(Api.postMessageW.int(window, WM_CLOSE, 0L, 0L) != 0 || !thread.isAlive) { "PostMessageW(WM_CLOSE) failed" }
            closed = true
        }
        if (Thread.currentThread() != thread) thread.join()
    }

    private fun run() {
        try {
            Arena.ofConfined().use(::pump)
        } catch (e: Throwable) {
            if (!created.completeExceptionally(e)) log.w(TAG, e) { "the display change window failed" }
        }
    }

    /** Makes the window and dispatches its messages until it is destroyed; [a] holds the window procedure as long. */
    private fun pump(a: Arena) {
        val instance = Api.getModuleHandleW.invokeWithArguments(MemorySegment.NULL) as MemorySegment
        val className = a.wide("dev.edde746.desktop.DisplayChanges.${classes.incrementAndGet()}")
        val error = LastError.allocate(a)
        val wc = a.allocate(80, 8) // WNDCLASSEXW
        wc.set(JAVA_INT, 0, 80)
        wc.set(ADDRESS, 8, procedure.stub(a))
        wc.set(ADDRESS, 24, instance)
        wc.set(ADDRESS, 64, className)
        if (Api.registerClassExW.invokeWithArguments(error, wc) as Short == 0.toShort()) {
            throw IllegalStateException("RegisterClassExW failed: error ${LastError.of(error)}")
        }
        try {
            val hwnd = Api.createWindowExW.invokeWithArguments(
                error, 0, className, className, 0, 0, 0, 0, 0, MemorySegment.NULL, MemorySegment.NULL, instance, MemorySegment.NULL,
            ) as MemorySegment
            if (hwnd.address() == 0L) throw IllegalStateException("CreateWindowExW failed: error ${LastError.of(error)}")
            suspendResume = Api.registerSuspendResumeNotification.invokeWithArguments(error, hwnd, DEVICE_NOTIFY_WINDOW_HANDLE) as MemorySegment
            if (suspendResume.address() == 0L) log.w(TAG) { "RegisterSuspendResumeNotification failed: error ${LastError.of(error)}" }
            created.complete(hwnd)
            val msg = a.allocate(48, 8) // MSG
            // 0 is WM_QUIT: the window is gone. GetMessageW fails (-1) only on an invalid window or message pointer.
            while (Api.getMessageW.int(msg, MemorySegment.NULL, 0, 0) > 0) Api.dispatchMessageW.invokeWithArguments(msg)
        } finally {
            Api.unregisterClassW.invokeWithArguments(className, instance)
        }
    }

    private object Api {
        private val user32 = SymbolLookup.libraryLookup("user32", Arena.global())
        private val kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global())

        val defWindowProcW: MethodHandle = user32.bind("DefWindowProcW", FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG))
        val registerClassExW: MethodHandle = user32.bind("RegisterClassExW", FunctionDescriptor.of(JAVA_SHORT, ADDRESS), LastError.capture)
        val unregisterClassW: MethodHandle = user32.bind("UnregisterClassW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
        val createWindowExW: MethodHandle = user32.bind(
            "CreateWindowExW",
            FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS),
            LastError.capture,
        )
        val getMessageW: MethodHandle = user32.bind("GetMessageW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT))
        val dispatchMessageW: MethodHandle = user32.bind("DispatchMessageW", FunctionDescriptor.of(JAVA_LONG, ADDRESS))
        val postMessageW: MethodHandle = user32.bind("PostMessageW", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG))
        val postQuitMessage: MethodHandle = user32.bind("PostQuitMessage", FunctionDescriptor.ofVoid(JAVA_INT))
        val registerSuspendResumeNotification: MethodHandle =
            user32.bind("RegisterSuspendResumeNotification", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT), LastError.capture)
        val unregisterSuspendResumeNotification: MethodHandle = user32.bind("UnregisterSuspendResumeNotification", FunctionDescriptor.of(JAVA_INT, ADDRESS))
        val getModuleHandleW: MethodHandle = kernel32.bind("GetModuleHandleW", FunctionDescriptor.of(ADDRESS, ADDRESS))
    }

    private companion object {
        const val TAG = "display"
        const val WM_CLOSE = 0x0010
        const val DEVICE_NOTIFY_WINDOW_HANDLE = 0

        /** Numbers each instance's window class, so no instance's window gets another's window procedure. */
        val classes = AtomicInteger()
    }
}

/**
 * The window procedure of [WindowsDisplayChanges]' window: [onChange] on `WM_DISPLAYCHANGE`, [onResume] on a wake from
 * sleep, [quit] (the pump's end) on `WM_DESTROY`, and [default] (`DefWindowProcW`) for every message. It runs as a
 * native upcall: nothing a callback, the default procedure or [log] throws leaves it (that would end the JVM); a failed
 * callback is logged and the message still gets its default handling, and a failed default handling answers 0.
 */
internal class DisplayChangeProcedure(
    private val onResume: () -> Unit,
    private val onChange: () -> Unit,
    private val log: DesktopLog,
    private val default: (hwnd: MemorySegment, msg: Int, wParam: Long, lParam: Long) -> Long,
    private val quit: () -> Unit,
) {
    /** The procedure as a function pointer, valid while [arena] is open. */
    fun stub(arena: Arena): MemorySegment = Linker.nativeLinker().upcallStub(
        MethodHandles.lookup().findVirtual(
            DisplayChangeProcedure::class.java, "windowProc",
            MethodType.methodType(Long::class.javaPrimitiveType, MemorySegment::class.java, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType),
        ).bindTo(this),
        DESCRIPTOR,
        arena,
    )

    @Suppress("unused") // Called from native code through [stub].
    private fun windowProc(hwnd: MemorySegment, msg: Int, wParam: Long, lParam: Long): Long = upcall(log, TAG, "the window procedure", 0L) {
        when {
            msg == WM_DISPLAYCHANGE -> upcall(log, TAG, "handling a display change", Unit, onChange)
            // Sent on every wake; PBT_APMRESUMESUSPEND only follows it once the user is there.
            msg == WM_POWERBROADCAST && wParam == PBT_APMRESUMEAUTOMATIC ->
                upcall(log, TAG, "handling a wake from sleep", Unit, onResume)
            msg == WM_DESTROY -> quit()
        }
        default(hwnd, msg, wParam, lParam)
    }

    companion object {
        private const val TAG = "display"

        /** `LRESULT CALLBACK WindowProc(HWND, UINT, WPARAM, LPARAM)`. */
        val DESCRIPTOR: FunctionDescriptor = FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG)

        const val WM_DESTROY = 0x0002
        const val WM_DISPLAYCHANGE = 0x007E
        const val WM_POWERBROADCAST = 0x0218
        const val PBT_APMRESUMESUSPEND = 0x7L
        const val PBT_APMRESUMEAUTOMATIC = 0x12L
    }
}
