package com.yingfanqaq.gptsovits.offline

import android.content.Context
import java.io.File
import kotlin.math.max

object WavCache {
  private const val ROOT_DIR_NAME = "tts_cache"

  fun rootDir(context: Context): File {
    return File(context.filesDir, ROOT_DIR_NAME).apply { mkdirs() }
  }

  fun voiceDir(context: Context, voiceId: String): File {
    return File(rootDir(context), voiceId).apply { mkdirs() }
  }

  fun purge(context: Context, retentionDays: Int): Int {
    if (retentionDays <= 0) return 0 // 0 = never auto purge
    val cutoffMs = System.currentTimeMillis() - max(1, retentionDays) * 24L * 60L * 60L * 1000L
    var deleted = 0
    val root = rootDir(context)
    root.listFiles()?.forEach { voice ->
      if (!voice.isDirectory) return@forEach
      voice.listFiles()?.forEach { f ->
        if (!f.isFile) return@forEach
        if (f.lastModified() < cutoffMs) {
          if (f.delete()) deleted += 1
        }
      }
      // Best-effort cleanup empty dirs.
      voice.listFiles()?.let { children ->
        if (children.isEmpty()) voice.delete()
      }
    }
    return deleted
  }

  fun clearAll(context: Context): Boolean {
    val root = rootDir(context)
    return root.deleteRecursively()
  }
}

