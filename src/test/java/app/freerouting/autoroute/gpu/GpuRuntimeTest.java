package app.freerouting.autoroute.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import org.junit.jupiter.api.Test;

class GpuRuntimeTest {

  @Test
  void loadingNeverThrowsAndAlwaysExplainsItself() {
    GpuRuntime runtime = GpuRuntime.get();
    assertNotNull(runtime.getDescription());
    assertFalse(runtime.getDescription().isBlank());
    assertSame(runtime, GpuRuntime.get(), "the runtime is loaded once per process");
  }

  @Test
  void configuredLibraryIsUsable() throws Throwable {
    // Only meaningful on machines that configure the library (CUDA GPU present); elsewhere the
    // runtime must simply report itself unavailable, which the test above covers.
    boolean configured =
        System.getProperty("freerouting.gpu.library") != null
            || System.getenv("FREEROUTING_GPU_LIBRARY") != null;
    GpuRuntime runtime = GpuRuntime.get();
    if (!configured) {
      return;
    }
    assertTrue(runtime.isAvailable(), runtime.getDescription());
    MethodHandle abi =
        runtime.downcall("frgpu_abi_version", FunctionDescriptor.of(ValueLayout.JAVA_INT));
    assertEquals(GpuRuntime.EXPECTED_ABI_VERSION, (int) abi.invokeExact());
  }
}
