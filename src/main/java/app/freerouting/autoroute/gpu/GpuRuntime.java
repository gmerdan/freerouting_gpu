package app.freerouting.autoroute.gpu;

import app.freerouting.logger.FRLogger;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * Loads the native {@code frgpu} CUDA library through the Foreign Function and Memory API.
 *
 * <p>The library is optional. Its location comes from the {@code freerouting.gpu.library} system
 * property or the {@code FREEROUTING_GPU_LIBRARY} environment variable, otherwise the operating
 * system's library search path is used. Any failure (no library, no driver, no device, ABI
 * mismatch) leaves {@link #isAvailable()} false so callers use their CPU implementation; loading is
 * attempted once per process.
 */
public final class GpuRuntime {

  /** ABI version this binding was written against; must match {@code FRGPU_ABI_VERSION}. */
  static final int EXPECTED_ABI_VERSION = 3;

  private static final String LIBRARY_PROPERTY = "freerouting.gpu.library";
  private static final String LIBRARY_ENV = "FREEROUTING_GPU_LIBRARY";

  /** Status of {@code frgpu_close}: the device is released. */
  static final int RELEASED = 0;

  /** Status of {@code frgpu_close}: a job was still running at the deadline. */
  static final int BUSY = 1;

  /** Status of {@code frgpu_close}: work queued on the device did not finish by the deadline. */
  static final int STUCK = 2;

  /** The release call had not returned when its time was up. */
  static final int UNANSWERED = -1;

  /** The release call threw. */
  static final int FAILED = -2;

  /** Exit status of a process the shutdown hook ended because the device was not released. */
  public static final int DEVICE_NOT_RELEASED_EXIT_STATUS = 3;

  private static final String SHUTDOWN_TIMEOUT_PROPERTY = "freerouting.gpu.shutdown_timeout_ms";

  /** Time the running jobs and their queued work get at shutdown (milliseconds). */
  static final int DEFAULT_SHUTDOWN_TIMEOUT_MS = 15_000;

  /** Time the reset of the device gets on top of that (milliseconds). */
  static final int RESET_ALLOWANCE_MS = 10_000;

  private static volatile GpuRuntime instance;

  private final boolean available;
  private final String description;
  private final SymbolLookup symbols;

  private GpuRuntime(boolean available, String description, SymbolLookup symbols) {
    this.available = available;
    this.description = description;
    this.symbols = symbols;
  }

  /** Returns the process-wide runtime, loading and probing the library on first use. */
  public static GpuRuntime get() {
    GpuRuntime current = instance;
    if (current == null) {
      synchronized (GpuRuntime.class) {
        current = instance;
        if (current == null) {
          current = load();
          instance = current;
        }
      }
    }
    return current;
  }

  /** Whether the native library loaded and a CUDA device passed the probe. */
  public boolean isAvailable() {
    return available;
  }

  /** A one-line device description, or the reason the GPU path is unavailable. */
  public String getDescription() {
    return description;
  }

  /** Looks up an exported native function; only valid when {@link #isAvailable()} is true. */
  public MethodHandle downcall(String name, FunctionDescriptor descriptor) {
    if (!available) {
      throw new IllegalStateException("GPU runtime is not available: " + description);
    }
    MemorySegment address =
        symbols
            .find(name)
            .orElseThrow(() -> new IllegalStateException("frgpu does not export " + name));
    return Linker.nativeLinker().downcallHandle(address, descriptor);
  }

  private static GpuRuntime load() {
    SymbolLookup lookup;
    try {
      lookup = openLibrary();
    } catch (Throwable e) {
      return unavailable("frgpu library not loaded (" + e.getMessage() + ")");
    }
    try {
      Linker linker = Linker.nativeLinker();
      MethodHandle abiVersion =
          linker.downcallHandle(
              lookup.find("frgpu_abi_version").orElseThrow(),
              FunctionDescriptor.of(ValueLayout.JAVA_INT));
      int abi = (int) abiVersion.invokeExact();
      if (abi != EXPECTED_ABI_VERSION) {
        return unavailable(
            "frgpu ABI version " + abi + " does not match expected " + EXPECTED_ABI_VERSION);
      }
      MethodHandle probe =
          linker.downcallHandle(
              lookup.find("frgpu_probe").orElseThrow(),
              FunctionDescriptor.of(
                  ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
      try (Arena arena = Arena.ofConfined()) {
        MemorySegment buffer = arena.allocate(256);
        int result = (int) probe.invokeExact(buffer, 256);
        if (result <= 0) {
          return unavailable("no usable CUDA device (frgpu_probe returned " + result + ")");
        }
        String device = buffer.getString(0);
        FRLogger.info("GPU acceleration available: " + device);
        registerShutdown(linker, lookup);
        return new GpuRuntime(true, device, lookup);
      }
    } catch (Throwable e) {
      return unavailable("frgpu probe failed (" + e + ")");
    }
  }

  /**
   * Releases the device when the JVM shuts down ({@code frgpu_close}, or {@code frgpu_shutdown} in
   * libraries that predate it). Otherwise the CUDA runtime cleans up only while the process exits,
   * under the loader lock and after the other threads are gone. Three routing processes hung there
   * for good: they had saved their results, one native thread spun, and Windows refused to
   * terminate them because they were already exiting. They had held the device through a burst of
   * PCIe errors on the GPU.
   *
   * <p>The release gets {@link #shutdownTimeoutMs()} for the running jobs and their queued work,
   * plus {@link #RESET_ALLOWANCE_MS} for the reset. When it reports that the device did not finish
   * or does not return in time, the hook ends the process at once, without the libraries' exit
   * path: a normal exit would wait for the device forever, in a process nothing can stop. The
   * functions that end it are looked up here, while the process is healthy.
   */
  private static void registerShutdown(Linker linker, SymbolLookup lookup) {
    ReleaseCall release = releaseCall(linker, lookup);
    if (release == null) {
      return;
    }
    IntConsumer end = processEnd(linker);
    int timeoutMs = shutdownTimeoutMs();
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> releaseOrEnd(release, timeoutMs, timeoutMs + RESET_ALLOWANCE_MS, end),
                "frgpu-shutdown"));
  }

  /** Releases the device and returns a {@code frgpu_close} status. */
  @FunctionalInterface
  interface ReleaseCall {
    int release(int timeoutMs) throws Throwable;
  }

  private static ReleaseCall releaseCall(Linker linker, SymbolLookup lookup) {
    Optional<MemorySegment> close = lookup.find("frgpu_close");
    if (close.isPresent()) {
      MethodHandle handle =
          linker.downcallHandle(
              close.get(), FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
      return timeoutMs -> (int) handle.invokeExact(timeoutMs);
    }
    Optional<MemorySegment> shutdown = lookup.find("frgpu_shutdown");
    if (shutdown.isPresent()) {
      MethodHandle handle = linker.downcallHandle(shutdown.get(), FunctionDescriptor.ofVoid());
      return timeoutMs -> {
        handle.invokeExact();
        return RELEASED;
      };
    }
    return null;
  }

  /**
   * Releases the device, waiting at most {@code waitMs}; unless it is released, calls {@code end}
   * with {@link #DEVICE_NOT_RELEASED_EXIT_STATUS}.
   */
  static void releaseOrEnd(ReleaseCall release, int timeoutMs, long waitMs, IntConsumer end) {
    int status = releaseWithin(release, timeoutMs, waitMs);
    if (status == RELEASED) {
      return;
    }
    // The log may already be shut down; the console is not.
    System.err.println(
        "GPU device not released at shutdown ("
            + describe(status)
            + "); ending the process now, since a normal exit would wait for the device and could"
            + " no longer be stopped.");
    System.err.flush();
    end.accept(DEVICE_NOT_RELEASED_EXIT_STATUS);
  }

  /**
   * Runs the release on a thread of its own, so a driver call that never returns cannot keep the
   * JVM from exiting, and returns its status, or {@link #UNANSWERED} when it had not returned
   * within {@code waitMs}.
   */
  static int releaseWithin(ReleaseCall release, int timeoutMs, long waitMs) {
    AtomicInteger status = new AtomicInteger(UNANSWERED);
    Thread worker =
        Thread.ofPlatform()
            .daemon()
            .name("frgpu-close")
            .unstarted(
                () -> {
                  try {
                    status.set(release.release(timeoutMs));
                  } catch (Throwable e) {
                    status.set(FAILED);
                  }
                });
    worker.start();
    try {
      worker.join(waitMs);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return status.get();
  }

  private static String describe(int status) {
    return switch (status) {
      case BUSY -> "a GPU job was still running";
      case STUCK -> "work queued on the device did not finish";
      case UNANSWERED -> "the release did not return";
      case FAILED -> "the release failed";
      default -> "status " + status;
    };
  }

  static int shutdownTimeoutMs() {
    String configured = System.getProperty(SHUTDOWN_TIMEOUT_PROPERTY);
    if (configured != null) {
      try {
        return Math.max(0, Integer.parseInt(configured.trim()));
      } catch (NumberFormatException e) {
        FRLogger.warn(
            "Ignoring " + SHUTDOWN_TIMEOUT_PROPERTY + "=" + configured + " (not a number).");
      }
    }
    return DEFAULT_SHUTDOWN_TIMEOUT_MS;
  }

  /**
   * Ends the process with a status, without running the exit code of the loaded libraries: {@code
   * TerminateProcess} on Windows, {@code _exit} elsewhere, {@link Runtime#halt} if neither can be
   * called.
   */
  private static IntConsumer processEnd(Linker linker) {
    MethodHandle terminate = null;
    MemorySegment self = MemorySegment.NULL;
    MethodHandle exit = null;
    try {
      if (System.getProperty("os.name", "").startsWith("Windows")) {
        SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
        MethodHandle current =
            linker.downcallHandle(
                kernel32.find("GetCurrentProcess").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS));
        self = (MemorySegment) current.invokeExact();
        terminate =
            linker.downcallHandle(
                kernel32.find("TerminateProcess").orElseThrow(),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
      } else {
        exit =
            linker.downcallHandle(
                linker.defaultLookup().find("_exit").orElseThrow(),
                FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT));
      }
    } catch (Throwable e) {
      FRLogger.debug("GPU shutdown: no immediate process end available (" + e + ")");
    }
    MethodHandle terminateProcess = terminate;
    MemorySegment currentProcess = self;
    MethodHandle exitProcess = exit;
    return status -> {
      try {
        if (terminateProcess != null) {
          int ignored = (int) terminateProcess.invokeExact(currentProcess, status);
        } else if (exitProcess != null) {
          exitProcess.invokeExact(status);
        }
      } catch (Throwable e) {
        // fall through to halt
      }
      Runtime.getRuntime().halt(status);
    };
  }

  private static SymbolLookup openLibrary() {
    Optional<String> configured =
        Optional.ofNullable(System.getProperty(LIBRARY_PROPERTY))
            .or(() -> Optional.ofNullable(System.getenv(LIBRARY_ENV)))
            .filter(s -> !s.isBlank());
    if (configured.isPresent()) {
      Path path = Path.of(configured.get());
      if (!Files.isRegularFile(path)) {
        throw new IllegalArgumentException("no file at " + path);
      }
      return SymbolLookup.libraryLookup(path, Arena.global());
    }
    return SymbolLookup.libraryLookup(System.mapLibraryName("frgpu"), Arena.global());
  }

  private static GpuRuntime unavailable(String reason) {
    FRLogger.debug("GPU acceleration unavailable: " + reason);
    return new GpuRuntime(false, reason, null);
  }
}
