package com.yingfanqaq.gptsovits.offline

/**
 * Runtime device selection.
 *
 * We keep this as an app-level enum and resolve to PyTorch's `org.pytorch.Device`
 * via reflection to avoid hard-coding API details that may differ across
 * pytorch_android versions.
 */
enum class InferenceDevice {
  CPU,
  VULKAN;

  fun resolveTorchDeviceOrNull(): Any? {
    return try {
      val cls = Class.forName("org.pytorch.Device")
      when {
        cls.isEnum -> {
          @Suppress("UNCHECKED_CAST")
          java.lang.Enum.valueOf(cls as Class<out Enum<*>>, name)
        }
        else -> cls.getField(name).get(null)
      }
    } catch (_: Exception) {
      null
    }
  }
}
