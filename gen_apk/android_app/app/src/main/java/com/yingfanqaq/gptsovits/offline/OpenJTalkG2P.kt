package com.yingfanqaq.gptsovits.offline

import android.content.Context
import java.io.File
import java.io.FileOutputStream

/**
 * Thin JNI wrapper over the OpenJTalk frontend (text -> full-context labels).
 *
 * We ship the UTF-8 MeCab dictionary from pyopenjtalk in APK assets and extract it
 * into app-private storage on first use, then initialize native MeCab once.
 */
object OpenJTalkG2P {
  private const val ASSET_DICT_DIR = "open_jtalk_dic_utf_8-1.11"
  private const val OUT_DICT_DIR = "open_jtalk_dic_utf_8-1.11"

  private val lock = Any()
  private var initOk: Boolean = false
  private var dictDir: File? = null

  init {
    // Provided by externalNativeBuild(CMake).
    System.loadLibrary("openjtalk_g2p")
  }

  fun ensureInitialized(context: Context): Boolean {
    synchronized(lock) {
      if (initOk) return true
      val dir = ensureDictionaryExtracted(context)
      dictDir = dir
      initOk = nativeInit(dir.absolutePath)
      return initOk
    }
  }

  fun makeLabels(context: Context, text: String): List<String> {
    if (!ensureInitialized(context)) return emptyList()
    val arr = nativeMakeLabels(text)
    return arr.toList()
  }

  fun release() {
    synchronized(lock) {
      nativeRelease()
      initOk = false
      dictDir = null
    }
  }

  private fun ensureDictionaryExtracted(context: Context): File {
    val out = File(context.filesDir, OUT_DICT_DIR)
    val sysDic = File(out, "sys.dic")
    if (sysDic.exists() && sysDic.length() > 0) return out

    out.mkdirs()
    val assets = context.assets
    val names = assets.list(ASSET_DICT_DIR)?.toList().orEmpty()
    if (names.isEmpty()) {
      throw IllegalStateException("APK 中缺少 $ASSET_DICT_DIR（请确认已打包字典资源）")
    }
    for (name in names) {
      val assetPath = "$ASSET_DICT_DIR/$name"
      val outFile = File(out, name)
      if (outFile.exists() && outFile.length() > 0) continue
      assets.open(assetPath).use { input ->
        FileOutputStream(outFile).use { output ->
          val buf = ByteArray(128 * 1024)
          while (true) {
            val r = input.read(buf)
            if (r <= 0) break
            output.write(buf, 0, r)
          }
          output.flush()
        }
      }
    }
    return out
  }

  private external fun nativeInit(dictDir: String): Boolean
  private external fun nativeMakeLabels(text: String): Array<String>
  private external fun nativeRelease()
}

