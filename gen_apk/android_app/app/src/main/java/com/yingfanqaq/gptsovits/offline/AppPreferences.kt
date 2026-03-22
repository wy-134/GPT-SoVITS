package com.yingfanqaq.gptsovits.offline

import android.content.Context

object AppPreferences {
  private const val PREFS_NAME = "offline_tts_prefs"

  private const val KEY_DEVICE = "device"
  private const val KEY_THREADS = "threads"
  private const val KEY_TOP_K = "top_k"
  private const val KEY_POST_GAIN = "post_gain"
  private const val KEY_NORMALIZE = "normalize"
  private const val KEY_TRIM_SILENCE = "trim_silence"
  private const val KEY_TRIM_THRESHOLD = "trim_threshold"
  private const val KEY_AUTO_PLAY = "auto_play"
  private const val KEY_CACHE_RETENTION_DAYS = "cache_retention_days"

  fun loadSettings(context: Context): AppSettings {
    val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val devName = p.getString(KEY_DEVICE, InferenceDevice.CPU.name) ?: InferenceDevice.CPU.name
    val device = runCatching { InferenceDevice.valueOf(devName) }.getOrDefault(InferenceDevice.CPU)
    return AppSettings(
      device = device,
      numThreads = p.getInt(KEY_THREADS, AppSettings().numThreads),
      topK = p.getInt(KEY_TOP_K, AppSettings().topK),
      postGain = p.getFloat(KEY_POST_GAIN, AppSettings().postGain),
      normalize = p.getBoolean(KEY_NORMALIZE, AppSettings().normalize),
      trimSilence = p.getBoolean(KEY_TRIM_SILENCE, AppSettings().trimSilence),
      trimThreshold = p.getFloat(KEY_TRIM_THRESHOLD, AppSettings().trimThreshold),
      autoPlay = p.getBoolean(KEY_AUTO_PLAY, AppSettings().autoPlay),
      cacheRetentionDays = p.getInt(KEY_CACHE_RETENTION_DAYS, AppSettings().cacheRetentionDays),
    )
  }

  fun saveSettings(context: Context, settings: AppSettings) {
    val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    p.edit()
      .putString(KEY_DEVICE, settings.device.name)
      .putInt(KEY_THREADS, settings.numThreads)
      .putInt(KEY_TOP_K, settings.topK)
      .putFloat(KEY_POST_GAIN, settings.postGain)
      .putBoolean(KEY_NORMALIZE, settings.normalize)
      .putBoolean(KEY_TRIM_SILENCE, settings.trimSilence)
      .putFloat(KEY_TRIM_THRESHOLD, settings.trimThreshold)
      .putBoolean(KEY_AUTO_PLAY, settings.autoPlay)
      .putInt(KEY_CACHE_RETENTION_DAYS, settings.cacheRetentionDays)
      .apply()
  }
}

