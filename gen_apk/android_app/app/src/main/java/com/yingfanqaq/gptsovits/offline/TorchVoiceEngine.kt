package com.yingfanqaq.gptsovits.offline

import android.content.Context
import org.pytorch.IValue
import org.pytorch.Module
import org.pytorch.PyTorchAndroid
import org.pytorch.Tensor
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap

class TorchVoiceEngine(private val context: Context) {
  private val moduleCache = ConcurrentHashMap<String, Module>()
  private val refTensorCache = ConcurrentHashMap<String, Array<Tensor>>()
  private var bertZerosBuf: FloatArray = FloatArray(0)
  private var device: InferenceDevice = InferenceDevice.CPU
  private var numThreads: Int = 4

  data class SynthesisResult(
    val audio: FloatArray,
    val usedDevice: InferenceDevice,
    val fellBackToCpu: Boolean,
  )

  fun configure(device: InferenceDevice, numThreads: Int) {
    val maxThreads = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    val threads = numThreads.coerceIn(1, maxThreads)
    if (threads != this.numThreads) {
      this.numThreads = threads
      PyTorchAndroid.setNumThreads(threads)
    }
    if (device != this.device) {
      clearCache()
      this.device = device
    }
  }

  fun clearCache() {
    moduleCache.values.forEach { destroyModule(it) }
    moduleCache.clear()
    refTensorCache.clear()
  }

  fun synthesize(voiceId: String, phoneIds: LongArray): SynthesisResult {
    return synthesize(voiceId = voiceId, modelFile = "model.pt", refFile = null, phoneIds = phoneIds, topK = 5)
  }

  fun synthesize(voiceId: String, modelFile: String, phoneIds: LongArray): SynthesisResult {
    return synthesize(voiceId = voiceId, modelFile = modelFile, refFile = null, phoneIds = phoneIds, topK = 5)
  }

  fun synthesize(voiceId: String, phoneIds: LongArray, topK: Int): SynthesisResult {
    return synthesize(voiceId = voiceId, modelFile = "model.pt", refFile = null, phoneIds = phoneIds, topK = topK)
  }

  fun synthesize(voiceId: String, modelFile: String, phoneIds: LongArray, topK: Int): SynthesisResult {
    return synthesize(voiceId = voiceId, modelFile = modelFile, refFile = null, phoneIds = phoneIds, topK = topK)
  }

  fun synthesize(
    voiceId: String,
    modelFile: String,
    refFile: String?,
    phoneIds: LongArray,
    topK: Int,
  ): SynthesisResult {
    PyTorchAndroid.setNumThreads(numThreads)
    val k = topK.coerceIn(1, 100)
    return try {
      SynthesisResult(
        audio = runOnDevice(
          voiceId = voiceId,
          modelFile = modelFile,
          refFile = refFile,
          phoneIds = phoneIds,
          topK = k,
          device = device
        ),
        usedDevice = device,
        fellBackToCpu = false,
      )
    } catch (e: Exception) {
      if (device != InferenceDevice.VULKAN) throw e
      // Vulkan is experimental; fall back to CPU automatically.
      clearCache()
      SynthesisResult(
        audio = runOnDevice(
          voiceId = voiceId,
          modelFile = modelFile,
          refFile = refFile,
          phoneIds = phoneIds,
          topK = k,
          device = InferenceDevice.CPU
        ),
        usedDevice = InferenceDevice.CPU,
        fellBackToCpu = true,
      )
    }
  }

  private fun runOnDevice(
    voiceId: String,
    modelFile: String,
    refFile: String?,
    phoneIds: LongArray,
    topK: Int,
    device: InferenceDevice,
  ): FloatArray {
    val normalizedModelFile = modelFile.trim().ifEmpty { "model.pt" }
    val cacheKey = "${voiceId}/${normalizedModelFile}@${device.name}"
    val module = moduleCache.getOrPut(cacheKey) { loadVoiceModule(voiceId, normalizedModelFile, device) }
    val input = Tensor.fromBlob(phoneIds, longArrayOf(1, phoneIds.size.toLong()))
    val textLen = phoneIds.size
    val need = textLen * 1024
    if (bertZerosBuf.size < need) {
      bertZerosBuf = FloatArray(need)
    } else {
      Arrays.fill(bertZerosBuf, 0, need, 0.0f)
    }
    val bert = Tensor.fromBlob(bertZerosBuf, longArrayOf(textLen.toLong(), 1024))
    val topKTensor = Tensor.fromBlob(longArrayOf(topK.toLong()), longArrayOf(1))

    val normalizedRef = refFile?.trim()?.takeIf { it.isNotEmpty() }
    val refTensors = normalizedRef?.let { loadReferenceTensors(voiceId = voiceId, refFile = it) }

    // Preferred (reference-aware) signature:
    //   (text_seq, text_bert, prompts, ref_seq, refer, sv_emb, top_k)
    // Fallbacks:
    //   (text_seq, text_bert, top_k)
    //   (text_seq, text_bert)
    val out = if (refTensors != null) {
      try {
        module.forward(
          IValue.from(input),
          IValue.from(bert),
          IValue.from(refTensors[0]),
          IValue.from(refTensors[1]),
          IValue.from(refTensors[2]),
          IValue.from(refTensors[3]),
          IValue.from(topKTensor),
        ).toTensor()
      } catch (_: Exception) {
        try {
          module.forward(IValue.from(input), IValue.from(bert), IValue.from(topKTensor)).toTensor()
        } catch (_: Exception) {
          module.forward(IValue.from(input), IValue.from(bert)).toTensor()
        }
      }
    } else {
      try {
        module.forward(IValue.from(input), IValue.from(bert), IValue.from(topKTensor)).toTensor()
      } catch (_: Exception) {
        module.forward(IValue.from(input), IValue.from(bert)).toTensor()
      }
    }
    return out.dataAsFloatArray
  }

  private fun loadReferenceTensors(voiceId: String, refFile: String): Array<Tensor> {
    val normalized = refFile.trim().ifEmpty { throw IllegalArgumentException("refFile is empty") }
    val key = "${voiceId}/${normalized}"
    return refTensorCache.getOrPut(key) {
      val path = assetFilePath(context, "voicepacks/$voiceId/$normalized")
      val module = Module.load(path)
      try {
        val values = module.forward().toTuple()
        if (values.size < 4) {
          throw IllegalStateException("invalid reference pack: voice=$voiceId, ref=$normalized")
        }
        arrayOf(
          values[0].toTensor(),
          values[1].toTensor(),
          values[2].toTensor(),
          values[3].toTensor(),
        )
      } finally {
        destroyModule(module)
      }
    }
  }

  private fun loadVoiceModule(voiceId: String, modelFile: String, device: InferenceDevice): Module {
    val candidates = if (modelFile == "model.pt") {
      listOf("model.pt")
    } else {
      listOf(modelFile, "model.pt")
    }
    var lastError: Exception? = null
    for (mf in candidates) {
      try {
        val assetPath = "voicepacks/$voiceId/$mf"
        val filePath = assetFilePath(context, assetPath)
        return loadModuleOnDevice(filePath, device)
      } catch (e: Exception) {
        lastError = e
      }
    }
    throw IllegalStateException("加载角色模型失败: voice=$voiceId, model=$modelFile", lastError)
  }

  private fun assetFilePath(context: Context, assetName: String): String {
    // Bump cache dir when packaged assets layout/signature changes.
    val outDir = File(context.filesDir, "asset_cache_v2").apply { mkdirs() }
    val outFile = File(outDir, assetName.replace("/", "__"))
    if (outFile.exists() && outFile.length() > 0) {
      return outFile.absolutePath
    }

    // Prefer bundled assets first to keep APK behavior deterministic.
    try {
      context.assets.open(assetName).use { input ->
        FileOutputStream(outFile).use { output ->
          val buffer = ByteArray(8 * 1024)
          while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
          }
          output.flush()
        }
      }
      return outFile.absolutePath
    } catch (_: Exception) {
    }

    // Fallback to external voicepacks only when bundled asset is missing.
    if (assetName.startsWith("voicepacks/")) {
      val rel = assetName.removePrefix("voicepacks/")
      val extRoot = context.getExternalFilesDir(null)?.let { File(it, "voicepacks") }
      if (extRoot != null) {
        val extFile = File(extRoot, rel)
        if (extFile.exists() && extFile.length() > 0) {
          return extFile.absolutePath
        }
      }
    }
    throw FileNotFoundException("Missing asset: $assetName")
  }

  private fun loadModuleOnDevice(filePath: String, device: InferenceDevice): Module {
    if (device == InferenceDevice.CPU) return Module.load(filePath)
    val torchDevice = device.resolveTorchDeviceOrNull()
      ?: throw IllegalStateException("PyTorch Device.${device.name} not available in this build")
    // Common signatures across versions:
    // - Module.load(String, Map, Device)
    // - Module.load(String, Device)
    return tryLoadModule(filePath, torchDevice)
      ?: throw IllegalStateException("PyTorch Module.load(...) does not support Device.${device.name}")
  }

  private fun tryLoadModule(filePath: String, torchDevice: Any): Module? {
    val deviceCls = Class.forName("org.pytorch.Device")
    // Find a `load` overload whose last argument is Device and first is String.
    val candidates = Module::class.java.methods.filter { it.name == "load" }
    for (m in candidates) {
      val p = m.parameterTypes
      if (p.isEmpty()) continue
      if (p[0] != String::class.java) continue
      if (p.last() != deviceCls) continue
      try {
        return when (p.size) {
          2 -> m.invoke(null, filePath, torchDevice) as Module
          3 -> {
            // Assume middle arg is a Map for extra files.
            m.invoke(null, filePath, emptyMap<String, String>(), torchDevice) as Module
          }
          else -> null
        }
      } catch (_: Exception) {
        // Try next overload.
      }
    }
    return null
  }

  private fun destroyModule(module: Module) {
    // Some pytorch_android versions have `destroy()`. Others rely on GC.
    try {
      val meth = module.javaClass.methods.firstOrNull { it.name == "destroy" && it.parameterTypes.isEmpty() }
      if (meth != null) {
        meth.invoke(module)
        return
      }
    } catch (_: Exception) {
    }
    try {
      if (module is AutoCloseable) {
        module.close()
      }
    } catch (_: Exception) {
    }
  }
}
