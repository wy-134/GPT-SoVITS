package com.yingfanqaq.gptsovits.offline

import android.content.Context
import android.content.ContentValues
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class AppSettings(
  val device: InferenceDevice = InferenceDevice.CPU,
  val numThreads: Int = min(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1)),
  val topK: Int = 5,
  val postGain: Float = 1.0f,
  val normalize: Boolean = false,
  val trimSilence: Boolean = false,
  val trimThreshold: Float = 0.01f,
  val autoPlay: Boolean = true,
  // 0 = never auto purge
  val cacheRetentionDays: Int = 30,
)

private const val APP_TITLE = "MyGo文本转语音助手"
private const val TTS_LOG_TAG = "MyGoTTS"
// Bump this when text->phone behavior changes to avoid stale/wrong cache hits.
private const val CACHE_SCHEMA_VERSION = 3

@Composable
fun OfflineTtsApp() {
  val context = LocalContext.current

  var uiText by remember { mutableStateOf("") }
  var status by remember { mutableStateOf("准备就绪") }
  var lastOutput by remember { mutableStateOf<File?>(null) }
  var settings by remember { mutableStateOf(AppSettings()) }
  var isGenerating by remember { mutableStateOf(false) }
  var isDownloading by remember { mutableStateOf(false) }

  var voiceIndex by remember { mutableStateOf(VoicepackIndex.empty()) }
  var symbols by remember { mutableStateOf(SymbolsV2.empty()) }
  var selectedVoiceId by remember { mutableStateOf<String?>(null) }
  var selectedReferenceId by remember { mutableStateOf<String?>(null) }
  var player by remember { mutableStateOf<MediaPlayer?>(null) }
  var playingPath by remember { mutableStateOf<String?>(null) }
  var playbackIsPlaying by remember { mutableStateOf(false) }
  var playbackPositionMs by remember { mutableStateOf(0) }
  var playbackDurationMs by remember { mutableStateOf(0) }
  var playbackSpeed by remember { mutableStateOf(1.0f) }

  val scope = rememberCoroutineScope()
  val engine = remember { TorchVoiceEngine(context) }
  val navController = rememberNavController()

  fun setSettings(newSettings: AppSettings) {
    settings = newSettings
    AppPreferences.saveSettings(context, newSettings)
    engine.configure(newSettings.device, newSettings.numThreads)
  }

  fun releasePlayer() {
    try {
      player?.release()
    } catch (_: Exception) {
    }
    player = null
    playingPath = null
    playbackIsPlaying = false
    playbackPositionMs = 0
    playbackDurationMs = 0
  }

  fun ensurePlayer(file: File): MediaPlayer {
    val abs = file.absolutePath
    val current = player
    if (current != null && playingPath == abs) {
      applyPlaybackSpeed(current, playbackSpeed)
      return current
    }

    try {
      current?.release()
    } catch (_: Exception) {
    }

    val mp = MediaPlayer()
    mp.setDataSource(abs)
    mp.setOnCompletionListener {
      playbackIsPlaying = false
      playbackPositionMs = playbackDurationMs
    }
    mp.prepare()
    applyPlaybackSpeed(mp, playbackSpeed)

    player = mp
    playingPath = abs
    playbackIsPlaying = false
    playbackDurationMs = mp.duration.coerceAtLeast(0)
    playbackPositionMs = 0
    return mp
  }

  fun cyclePlaybackSpeed() {
    val options = listOf(0.75f, 1.0f, 1.25f, 1.5f)
    val idx = options.indexOfFirst { kotlin.math.abs(it - playbackSpeed) < 0.001f }
    val next = if (idx < 0) options.first() else options[(idx + 1) % options.size]
    playbackSpeed = next
    player?.let { applyPlaybackSpeed(it, next) }
  }

  fun togglePlayPause(file: File) {
    val mp = ensurePlayer(file)
    if (playbackIsPlaying) {
      mp.pause()
      playbackIsPlaying = false
      playbackPositionMs = mp.currentPosition.coerceAtLeast(0)
    } else {
      mp.start()
      playbackIsPlaying = true
    }
  }

  fun seekTo(file: File, positionMs: Int) {
    val mp = ensurePlayer(file)
    val duration = playbackDurationMs.coerceAtLeast(0)
    val target = positionMs.coerceIn(0, duration)
    mp.seekTo(target)
    playbackPositionMs = target
  }

  fun skipBy(file: File, deltaMs: Int) {
    seekTo(file, playbackPositionMs + deltaMs)
  }

  LaunchedEffect(player, playbackIsPlaying) {
    while (playbackIsPlaying) {
      val mp = player ?: break
      playbackPositionMs = mp.currentPosition.coerceAtLeast(0)
      delay(120L)
    }
  }

  DisposableEffect(Unit) {
    onDispose { releasePlayer() }
  }

  suspend fun reloadVoicepacks() {
    status = "正在加载语音包..."
    voiceIndex = VoicepackIndex.loadFromAssets(context)
    symbols = SymbolsV2.loadFromAssets(context)
    selectedVoiceId = voiceIndex.voices.firstOrNull()?.id
    selectedReferenceId = voiceIndex.voices.firstOrNull()?.defaultReferenceId
    status = if (voiceIndex.voices.isEmpty()) {
      val ext = context.getExternalFilesDir(null)?.absolutePath
      if (ext != null) {
        "未找到语音包。请把导出的 voicepacks 放到：$ext/voicepacks（或打包进 assets/voicepacks）。"
      } else {
        "未找到语音包。请把导出的 voicepacks 打包进 assets/voicepacks。"
      }
    } else {
      "准备就绪"
    }
  }

  LaunchedEffect(Unit) {
    setSettings(AppPreferences.loadSettings(context))
    reloadVoicepacks()
  }

  LaunchedEffect(selectedVoiceId, voiceIndex) {
    val voice = voiceIndex.voices.firstOrNull { it.id == selectedVoiceId }
    if (voice == null) {
      selectedReferenceId = null
      return@LaunchedEffect
    }
    val current = selectedReferenceId
    if (current == null || voice.references.none { it.id == current }) {
      selectedReferenceId = voice.defaultReferenceId
    }
  }

  MaterialTheme {
    NavHost(
      navController = navController,
      startDestination = "home",
      modifier = Modifier.fillMaxSize(),
    ) {
      composable("home") {
        HomeScreen(
          uiText = uiText,
          onUiTextChange = { uiText = it },
          status = status,
          isGenerating = isGenerating,
          lastOutput = lastOutput,
          playbackIsPlaying = playbackIsPlaying,
          playbackPositionMs = playbackPositionMs,
          playbackDurationMs = playbackDurationMs,
          playbackSpeed = playbackSpeed,
          isDownloading = isDownloading,
          settings = settings,
          onSettingsChange = { setSettings(it) },
          voiceIndex = voiceIndex,
          symbols = symbols,
          selectedVoiceId = selectedVoiceId,
          onSelectedVoiceIdChange = { selectedVoiceId = it },
          selectedReferenceId = selectedReferenceId,
          onSelectedReferenceIdChange = { selectedReferenceId = it },
          onOpenSettings = { navController.navigate("settings") },
          onGenerate = { voiceId, referenceId, text ->
            scope.launch {
              isGenerating = true
              status = "正在生成..."
              try {
                val voice = voiceIndex.voices.firstOrNull { it.id == voiceId }
                  ?: throw IllegalStateException("未知角色：$voiceId")
                val reference = voice.resolveReference(referenceId)

                val output = withContext(Dispatchers.Default) {
                  synthesizeToWav(
                    context = context,
                    engine = engine,
                    symbols = symbols,
                    voice = voice,
                    reference = reference,
                    text = text,
                    settings = settings,
                  )
                }
                lastOutput = output.wavFile
                val deviceName = output.usedDevice.displayName()
                status = if (output.cacheHit) {
                  "命中缓存，语音已就绪（设备：$deviceName）"
                } else {
                  "语音生成完成（设备：$deviceName）"
                }
                if (output.fellBackToCpu) {
                  status += "（GPU 回退到 CPU）"
                }
                Log.i(
                  TTS_LOG_TAG,
                  "完成 voice=${voice.id}, ref=${reference.id}, cacheHit=${output.cacheHit}, file=${output.wavFile.absolutePath}"
                )
                val mp = ensurePlayer(output.wavFile)
                mp.seekTo(0)
                playbackPositionMs = 0
                if (settings.autoPlay) {
                  mp.start()
                  playbackIsPlaying = true
                } else {
                  if (mp.isPlaying) mp.pause()
                  playbackIsPlaying = false
                }
              } catch (e: Exception) {
                status = "错误：${e.message}"
              } finally {
                isGenerating = false
              }
            }
          },
          onTogglePlayPause = { file ->
            try {
              togglePlayPause(file)
            } catch (e: Exception) {
              status = "播放器错误：${e.message}"
            }
          },
          onSeekTo = { file, ms ->
            try {
              seekTo(file, ms)
            } catch (e: Exception) {
              status = "播放器错误：${e.message}"
            }
          },
          onSkipBy = { file, delta ->
            try {
              skipBy(file, delta)
            } catch (e: Exception) {
              status = "播放器错误：${e.message}"
            }
          },
          onCyclePlaybackSpeed = {
            try {
              cyclePlaybackSpeed()
            } catch (e: Exception) {
              status = "播放器错误：${e.message}"
            }
          },
          onDownload = { file ->
            scope.launch {
              if (isDownloading) return@launch
              isDownloading = true
              try {
                val savedMsg = withContext(Dispatchers.IO) { exportWavToMediaLibrary(context, file) }
                Toast.makeText(context, savedMsg, Toast.LENGTH_SHORT).show()
                status = "下载完成"
              } catch (e: Exception) {
                val msg = e.message ?: "未知错误"
                Toast.makeText(context, "下载失败：$msg", Toast.LENGTH_LONG).show()
                status = "下载失败：$msg"
              } finally {
                isDownloading = false
              }
            }
          },
        )
      }

      composable("settings") {
        SettingsScreen(
          settings = settings,
          onSettingsChange = { setSettings(it) },
          onBack = { navController.popBackStack() },
          onClearModelCache = { engine.clearCache() },
          onClearWavCache = { WavCache.clearAll(context) },
          onReloadVoicepacks = { scope.launch { reloadVoicepacks() } },
        )
      }
    }
  }
}

@Composable
private fun HomeScreen(
  uiText: String,
  onUiTextChange: (String) -> Unit,
  status: String,
  isGenerating: Boolean,
  lastOutput: File?,
  playbackIsPlaying: Boolean,
  playbackPositionMs: Int,
  playbackDurationMs: Int,
  playbackSpeed: Float,
  isDownloading: Boolean,
  settings: AppSettings,
  onSettingsChange: (AppSettings) -> Unit,
  voiceIndex: VoicepackIndex,
  symbols: SymbolsV2,
  selectedVoiceId: String?,
  onSelectedVoiceIdChange: (String?) -> Unit,
  selectedReferenceId: String?,
  onSelectedReferenceIdChange: (String?) -> Unit,
  onOpenSettings: () -> Unit,
  onGenerate: (voiceId: String, referenceId: String, text: String) -> Unit,
  onTogglePlayPause: (File) -> Unit,
  onSeekTo: (File, Int) -> Unit,
  onSkipBy: (File, Int) -> Unit,
  onCyclePlaybackSpeed: () -> Unit,
  onDownload: (File) -> Unit,
) {
  val selectedVoice = voiceIndex.voices.firstOrNull { it.id == selectedVoiceId }
  val selectedReference = selectedVoice?.resolveReference(selectedReferenceId)

  Column(
    modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Text(APP_TITLE, style = MaterialTheme.typography.titleLarge)
      TextButton(onClick = onOpenSettings) { Text("设置") }
    }

    Text(status, style = MaterialTheme.typography.bodySmall)

    AnimatedVisibility(visible = isGenerating) {
      LinearProgressIndicator(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(99.dp)),
      )
    }

    VoicePickerWithPortrait(
      voices = voiceIndex.voices,
      selectedId = selectedVoiceId,
      onSelected = {
        onSelectedVoiceIdChange(it)
      },
      enabled = voiceIndex.voices.isNotEmpty(),
    )

    ReferencePicker(
      references = selectedVoice?.references.orEmpty(),
      selectedReferenceId = selectedReference?.id,
      onSelected = onSelectedReferenceIdChange,
      enabled = selectedVoice != null && selectedVoice.references.isNotEmpty(),
    )

    OutlinedTextField(
      value = uiText,
      onValueChange = onUiTextChange,
      label = { Text("文本（日语）") },
      modifier = Modifier.fillMaxWidth(),
      keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
      minLines = 3,
    )

    Row(verticalAlignment = Alignment.CenterVertically) {
      Checkbox(
        checked = settings.autoPlay,
        onCheckedChange = { onSettingsChange(settings.copy(autoPlay = it)) },
      )
      Text("生成后自动播放")
    }

    Button(
      modifier = Modifier.fillMaxWidth(),
      enabled = selectedVoiceId != null && selectedReference != null && voiceIndex.voices.isNotEmpty() && !isGenerating,
      onClick = {
        val voiceId = selectedVoiceId ?: return@Button
        val referenceId = selectedReference?.id ?: return@Button
        val text = uiText.trim()
        if (text.isEmpty()) return@Button
        if (!symbols.isReady()) return@Button
        onGenerate(voiceId, referenceId, text)
      },
    ) { Text("生成") }

    if (lastOutput != null) {
      PlaybackPanel(
        isPlaying = playbackIsPlaying,
        positionMs = playbackPositionMs,
        durationMs = playbackDurationMs,
        speed = playbackSpeed,
        isDownloading = isDownloading,
        onTogglePlayPause = { onTogglePlayPause(lastOutput) },
        onSeekTo = { ms -> onSeekTo(lastOutput, ms) },
        onSkipBy = { deltaMs -> onSkipBy(lastOutput, deltaMs) },
        onCycleSpeed = onCyclePlaybackSpeed,
        onDownload = { onDownload(lastOutput) },
      )
    }

    Text(
      text = "Author: yingfanqaq",
      style = MaterialTheme.typography.bodySmall,
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
private fun PlaybackPanel(
  isPlaying: Boolean,
  positionMs: Int,
  durationMs: Int,
  speed: Float,
  isDownloading: Boolean,
  onTogglePlayPause: () -> Unit,
  onSeekTo: (Int) -> Unit,
  onSkipBy: (Int) -> Unit,
  onCycleSpeed: () -> Unit,
  onDownload: () -> Unit,
) {
  val safeDuration = durationMs.coerceAtLeast(0)
  val safePosition = positionMs.coerceIn(0, safeDuration)
  val progress = if (safeDuration > 0) safePosition.toFloat() / safeDuration.toFloat() else 0f

  Column(
    modifier = Modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Slider(
      value = progress,
      onValueChange = { v ->
        if (safeDuration > 0) {
          onSeekTo((v * safeDuration).toInt())
        }
      },
      valueRange = 0f..1f,
      enabled = safeDuration > 0,
      modifier = Modifier.fillMaxWidth(),
    )

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Text(formatDuration(safePosition), style = MaterialTheme.typography.bodySmall)
      Text(formatDuration(safeDuration), style = MaterialTheme.typography.bodySmall)
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.Center,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Button(
        enabled = safeDuration > 0,
        onClick = { onSkipBy(-500) },
      ) { Text("⏪ 0.5s") }
      Column(
        modifier = Modifier.padding(horizontal = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Button(onClick = onTogglePlayPause) { Text(if (isPlaying) "⏸" else "▶") }
        Button(onClick = onCycleSpeed) { Text("语速 %.2fx".format(Locale.US, speed)) }
      }
      Button(
        enabled = safeDuration > 0,
        onClick = { onSkipBy(500) },
      ) { Text("0.5s ⏩") }
    }

    Button(
      modifier = Modifier.fillMaxWidth(),
      enabled = !isDownloading,
      onClick = onDownload,
    ) {
      Text(if (isDownloading) "下载中..." else "下载到本地")
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
  settings: AppSettings,
  onSettingsChange: (AppSettings) -> Unit,
  onBack: () -> Unit,
  onClearModelCache: () -> Unit,
  onClearWavCache: () -> Unit,
  onReloadVoicepacks: () -> Unit,
) {
  val maxThreads = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
  Column(
    modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Text("设置", style = MaterialTheme.typography.titleLarge)
      TextButton(onClick = onBack) { Text("返回") }
    }

    Text("推理设备（GPU 为实验功能，失败会自动回退 CPU）：", style = MaterialTheme.typography.bodySmall)
    DevicePicker(
      selected = settings.device,
      onSelected = { onSettingsChange(settings.copy(device = it)) },
    )
    Text(
      "说明：CPU 最稳定；Vulkan 会尝试调用手机 GPU 加速，部分机型可能不兼容。",
      style = MaterialTheme.typography.bodySmall,
    )

    Text("线程数：${settings.numThreads} / $maxThreads", style = MaterialTheme.typography.bodySmall)
    Slider(
      value = settings.numThreads.toFloat(),
      onValueChange = { onSettingsChange(settings.copy(numThreads = it.toInt().coerceIn(1, maxThreads))) },
      valueRange = 1f..maxThreads.toFloat(),
      steps = (maxThreads - 2).coerceAtLeast(0),
    )
    Text("说明：线程越高 CPU 占用越高，速度通常更快，但可能更耗电。", style = MaterialTheme.typography.bodySmall)

    Text("Top-k：${settings.topK}", style = MaterialTheme.typography.bodySmall)
    Slider(
      value = settings.topK.toFloat(),
      onValueChange = { onSettingsChange(settings.copy(topK = it.toInt().coerceIn(1, 50))) },
      valueRange = 1f..50f,
      steps = 48,
    )
    Text("说明：控制语义采样范围。值小更稳定，值大变化更多。", style = MaterialTheme.typography.bodySmall)

    Text("输出增益：${"%.2f".format(settings.postGain)}", style = MaterialTheme.typography.bodySmall)
    Slider(
      value = settings.postGain,
      onValueChange = { onSettingsChange(settings.copy(postGain = it)) },
      valueRange = 0.5f..2.0f,
    )
    Text("说明：对波形整体放大/缩小，不改变音色。", style = MaterialTheme.typography.bodySmall)

    Row(verticalAlignment = Alignment.CenterVertically) {
      Checkbox(
        checked = settings.normalize,
        onCheckedChange = { onSettingsChange(settings.copy(normalize = it)) },
      )
      Text("归一化输出")
    }
    Text("说明：将音量自动拉齐到安全上限，避免过小或过爆。", style = MaterialTheme.typography.bodySmall)

    Row(verticalAlignment = Alignment.CenterVertically) {
      Checkbox(
        checked = settings.trimSilence,
        onCheckedChange = { onSettingsChange(settings.copy(trimSilence = it)) },
      )
      Text("去除首尾静音（阈值法）")
    }
    Text("说明：自动裁掉开头和结尾的静音段。", style = MaterialTheme.typography.bodySmall)

    if (settings.trimSilence) {
      Text("静音阈值：${"%.3f".format(settings.trimThreshold)}", style = MaterialTheme.typography.bodySmall)
      Slider(
        value = settings.trimThreshold,
        onValueChange = { onSettingsChange(settings.copy(trimThreshold = it)) },
        valueRange = 0.001f..0.05f,
      )
    }

    CacheRetentionPicker(
      retentionDays = settings.cacheRetentionDays,
      onSelected = { onSettingsChange(settings.copy(cacheRetentionDays = it)) },
    )
    Text("说明：缓存用于相同文本秒出结果；超出保留期会自动删除。", style = MaterialTheme.typography.bodySmall)

    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Button(onClick = onReloadVoicepacks) { Text("刷新语音包") }
      Button(onClick = onClearModelCache) { Text("清空模型缓存") }
      Button(onClick = onClearWavCache) { Text("清空语音缓存") }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CacheRetentionPicker(
  retentionDays: Int,
  onSelected: (Int) -> Unit,
) {
  var expanded by remember { mutableStateOf(false) }
  val items = listOf(
    7 to "保留 7 天",
    30 to "保留 30 天（默认）",
    90 to "保留 90 天",
    0 to "永久保留（不自动清理）",
  )
  val label = items.firstOrNull { it.first == retentionDays }?.second ?: "保留 ${retentionDays} 天"

  Text("缓存保留时间：", style = MaterialTheme.typography.bodySmall)
  ExposedDropdownMenuBox(
    expanded = expanded,
    onExpandedChange = { expanded = !expanded },
  ) {
    TextField(
      value = label,
      onValueChange = {},
      readOnly = true,
      label = { Text("缓存保留") },
      trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
      modifier = Modifier.menuAnchor().fillMaxWidth(),
    )
    ExposedDropdownMenu(
      expanded = expanded,
      onDismissRequest = { expanded = false },
    ) {
      items.forEach { (days, text) ->
        DropdownMenuItem(
          text = { Text(text) },
          onClick = {
            onSelected(days)
            expanded = false
          },
        )
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoicePicker(
  voices: List<VoiceMeta>,
  selectedId: String?,
  onSelected: (String) -> Unit,
  enabled: Boolean,
) {
  var expanded by remember { mutableStateOf(false) }
  val selected = voices.firstOrNull { it.id == selectedId }

  ExposedDropdownMenuBox(
    expanded = expanded,
    onExpandedChange = { if (enabled) expanded = !expanded },
  ) {
    TextField(
      value = selected?.displayName ?: "（请选择角色）",
      onValueChange = {},
      readOnly = true,
      enabled = enabled,
      label = { Text("角色") },
      trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
      modifier = Modifier.menuAnchor().fillMaxWidth(),
    )
    ExposedDropdownMenu(
      expanded = expanded,
      onDismissRequest = { expanded = false },
    ) {
      voices.forEach { v ->
        DropdownMenuItem(
          text = { Text(v.displayName) },
          onClick = {
            onSelected(v.id)
            expanded = false
          },
        )
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReferencePicker(
  references: List<VoiceReference>,
  selectedReferenceId: String?,
  onSelected: (String?) -> Unit,
  enabled: Boolean,
) {
  var expanded by remember { mutableStateOf(false) }
  val selected = references.firstOrNull { it.id == selectedReferenceId } ?: references.firstOrNull()

  ExposedDropdownMenuBox(
    expanded = expanded,
    onExpandedChange = { if (enabled) expanded = !expanded },
  ) {
    TextField(
      value = selected?.displayName ?: "（请选择参考）",
      onValueChange = {},
      readOnly = true,
      enabled = enabled,
      label = { Text("参考风格") },
      trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
      modifier = Modifier.menuAnchor().fillMaxWidth(),
    )
    ExposedDropdownMenu(
      expanded = expanded,
      onDismissRequest = { expanded = false },
    ) {
      references.forEach { ref ->
        DropdownMenuItem(
          text = { Text(ref.displayName) },
          onClick = {
            onSelected(ref.id)
            expanded = false
          },
        )
      }
    }
  }
}

@Composable
private fun VoicePickerWithPortrait(
  voices: List<VoiceMeta>,
  selectedId: String?,
  onSelected: (String) -> Unit,
  enabled: Boolean,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    VoicePortrait(
      voiceId = selectedId,
      enabled = enabled,
      modifier = Modifier.size(64.dp),
    )
    Box(modifier = Modifier.weight(1f)) {
      VoicePicker(
        voices = voices,
        selectedId = selectedId,
        onSelected = onSelected,
        enabled = enabled,
      )
    }
  }
}

@Composable
private fun VoicePortrait(
  voiceId: String?,
  enabled: Boolean,
  modifier: Modifier = Modifier,
) {
  val resId = when (voiceId) {
    "anon" -> R.drawable.voice_anon
    "rana" -> R.drawable.voice_rana
    "soyo" -> R.drawable.voice_soyo
    "taki" -> R.drawable.voice_taki
    "tomori" -> R.drawable.voice_tomori
    else -> null
  }

  Box(
    modifier = modifier
      .clip(RoundedCornerShape(12.dp))
      .background(MaterialTheme.colorScheme.surfaceVariant),
    contentAlignment = Alignment.Center,
  ) {
    if (resId != null && enabled) {
      Image(
        painter = painterResource(id = resId),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      Text("无", style = MaterialTheme.typography.bodySmall)
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DevicePicker(
  selected: InferenceDevice,
  onSelected: (InferenceDevice) -> Unit,
) {
  var expanded by remember { mutableStateOf(false) }
  val items = listOf(InferenceDevice.CPU, InferenceDevice.VULKAN)

  ExposedDropdownMenuBox(
    expanded = expanded,
    onExpandedChange = { expanded = !expanded },
  ) {
    TextField(
      value = selected.displayName(),
      onValueChange = {},
      readOnly = true,
      label = { Text("设备") },
      trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
      modifier = Modifier.menuAnchor().fillMaxWidth(),
    )
    ExposedDropdownMenu(
      expanded = expanded,
      onDismissRequest = { expanded = false },
    ) {
      items.forEach { d ->
        DropdownMenuItem(
          text = { Text(d.displayName()) },
          onClick = {
            onSelected(d)
            expanded = false
          },
        )
      }
    }
  }
}

private fun synthesizeToWav(
  context: Context,
  engine: TorchVoiceEngine,
  symbols: SymbolsV2,
  voice: VoiceMeta,
  reference: VoiceReference,
  text: String,
  settings: AppSettings,
): SynthesisOutput {
  if (!symbols.isReady()) {
    throw IllegalStateException("缺少 symbols_v2.json（请检查语音包是否完整）")
  }

  // Cache cleanup (best-effort).
  WavCache.purge(context, settings.cacheRetentionDays)

  val cacheKey = sha1(
    buildString {
      append("schema=").append(CACHE_SCHEMA_VERSION)
      append("|voice=").append(voice.id)
      append("|ref=").append(reference.id)
      append("|model=").append(reference.modelFile)
      append("|reffile=").append(reference.refFile ?: "")
      append("|text=").append(text)
      append("|topk=").append(settings.topK)
      append("|gain=").append(String.format(Locale.US, "%.3f", settings.postGain))
      append("|norm=").append(settings.normalize)
      append("|trim=").append(settings.trimSilence)
      append("|thr=").append(String.format(Locale.US, "%.4f", settings.trimThreshold))
    }
  )

  val outDir = WavCache.voiceDir(context, "${voice.id}_${reference.id}".cacheSafe())
  val outFile = File(outDir, "$cacheKey.wav")
  if (outFile.exists() && outFile.length() > 44) {
    // Touch file so retention works like LRU.
    outFile.setLastModified(System.currentTimeMillis())
    return SynthesisOutput(
      wavFile = outFile,
      usedDevice = settings.device,
      fellBackToCpu = false,
      cacheHit = true,
    )
  }

  val ids = JapanesePhonemizer(context, symbols).textToPhoneIds(text)
  if (ids.isEmpty()) {
    throw IllegalArgumentException("无法把文本转换成音素（为空）。请先尝试更短/更简单的日语文本。")
  }

  val result = engine.synthesize(
    voiceId = voice.id,
    modelFile = reference.modelFile,
    refFile = reference.refFile,
    phoneIds = ids,
    topK = settings.topK
  )
  val audio = postProcessAudio(result.audio, settings)
  WavWriter.writeFloat32MonoToWav(outFile, audio, sampleRate = voice.sampleRate)
  outFile.setLastModified(System.currentTimeMillis())
  return SynthesisOutput(
    wavFile = outFile,
    usedDevice = result.usedDevice,
    fellBackToCpu = result.fellBackToCpu,
    cacheHit = false,
  )
}

data class SynthesisOutput(
  val wavFile: File,
  val usedDevice: InferenceDevice,
  val fellBackToCpu: Boolean,
  val cacheHit: Boolean,
)

private fun postProcessAudio(audioIn: FloatArray, settings: AppSettings): FloatArray {
  var audio = audioIn

  if (settings.postGain != 1.0f) {
    val gain = settings.postGain
    val out = audio.copyOf()
    for (i in out.indices) out[i] *= gain
    audio = out
  }

  if (settings.normalize) {
    var maxAbs = 0.0f
    for (v in audio) maxAbs = max(maxAbs, abs(v))
    if (maxAbs > 1e-6f) {
      val target = 0.95f
      val scale = min(10.0f, target / maxAbs)
      val out = audio.copyOf()
      for (i in out.indices) out[i] *= scale
      audio = out
    }
  }

  if (settings.trimSilence) {
    audio = trimSilence(audio, settings.trimThreshold)
  }

  return audio
}

private fun trimSilence(audio: FloatArray, threshold: Float): FloatArray {
  if (audio.isEmpty()) return audio
  val thr = max(0.0f, threshold)

  var start = 0
  while (start < audio.size && abs(audio[start]) < thr) start += 1

  var end = audio.size - 1
  while (end > start && abs(audio[end]) < thr) end -= 1

  return if (start == 0 && end == audio.size - 1) {
    audio
  } else {
    audio.copyOfRange(start, end + 1)
  }
}

private fun sha1(s: String): String {
  val md = MessageDigest.getInstance("SHA-1")
  val bytes = md.digest(s.toByteArray(Charsets.UTF_8))
  return bytes.joinToString("") { "%02x".format(it) }
}

private fun String.cacheSafe(): String {
  return replace(Regex("[^A-Za-z0-9._-]"), "_")
}

private fun InferenceDevice.displayName(): String {
  return when (this) {
    InferenceDevice.CPU -> "CPU（稳定）"
    InferenceDevice.VULKAN -> "Vulkan（GPU 实验）"
  }
}

private fun applyPlaybackSpeed(player: MediaPlayer, speed: Float) {
  try {
    val clamped = speed.coerceIn(0.5f, 2.0f)
    player.playbackParams = player.playbackParams.setSpeed(clamped)
  } catch (_: Exception) {
  }
}

private fun formatDuration(ms: Int): String {
  val totalSec = ms.coerceAtLeast(0) / 1000
  val minPart = totalSec / 60
  val secPart = totalSec % 60
  return String.format(Locale.US, "%02d:%02d", minPart, secPart)
}

private fun exportWavToMediaLibrary(context: Context, sourceFile: File): String {
  if (!sourceFile.exists() || sourceFile.length() <= 44L) {
    throw IllegalStateException("音频文件不存在或为空")
  }

  val displayName = "mygo_tts_${System.currentTimeMillis()}.wav"
  val mimeType = "audio/wav"

  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
      put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
      put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
      put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/MyGoTTS")
      put(MediaStore.Audio.Media.IS_MUSIC, 1)
    }
    val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
      ?: throw IllegalStateException("无法创建系统媒体文件")
    try {
      resolver.openOutputStream(uri)?.use { out ->
        sourceFile.inputStream().use { input ->
          input.copyTo(out)
        }
      } ?: throw IllegalStateException("无法写入系统媒体文件")
    } catch (e: Exception) {
      resolver.delete(uri, null, null)
      throw e
    }
    return "已下载到 音乐/MyGoTTS/$displayName"
  }

  val musicDir = File(
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
    "MyGoTTS",
  ).apply { mkdirs() }
  val outFile = File(musicDir, displayName)
  sourceFile.inputStream().use { input ->
    outFile.outputStream().use { output ->
      input.copyTo(output)
    }
  }
  MediaScannerConnection.scanFile(
    context,
    arrayOf(outFile.absolutePath),
    arrayOf(mimeType),
    null,
  )
  return "已下载到 ${outFile.absolutePath}"
}

data class VoiceReference(
  val id: String,
  val displayName: String,
  val modelFile: String,
  val refFile: String? = null,
  val previewText: String? = null,
)

data class VoiceMeta(
  val id: String,
  val displayName: String,
  val sampleRate: Int,
  val references: List<VoiceReference>,
  val defaultReferenceId: String,
) {
  fun resolveReference(referenceId: String?): VoiceReference {
    return references.firstOrNull { it.id == referenceId }
      ?: references.firstOrNull { it.id == defaultReferenceId }
      ?: references.first()
  }
}

data class VoicepackIndex(
  val voices: List<VoiceMeta>,
) {
  companion object {
    fun empty(): VoicepackIndex = VoicepackIndex(emptyList())

    fun loadFromAssets(context: Context): VoicepackIndex {
      fun parseIndex(jsonStr: String): VoicepackIndex {
        val obj = JSONObject(jsonStr)
        val voicesArr = obj.optJSONArray("voices") ?: JSONArray()
        val voices = mutableListOf<VoiceMeta>()
        for (i in 0 until voicesArr.length()) {
          val v = voicesArr.getJSONObject(i)
          val legacyModelFile = v.optString("model_file", "model.pt").ifBlank { "model.pt" }

          val refs = mutableListOf<VoiceReference>()
          val refsArr = v.optJSONArray("references")
          if (refsArr != null) {
            for (j in 0 until refsArr.length()) {
              val r = refsArr.getJSONObject(j)
              refs.add(
                VoiceReference(
                  id = r.optString("id", "ref${j + 1}").ifBlank { "ref${j + 1}" },
                  displayName = "参考${j + 1}",
                  modelFile = r.optString("model_file", legacyModelFile).ifBlank { legacyModelFile },
                  refFile = r.optString("ref_file").takeIf { it.isNotBlank() },
                  previewText = r.optString("preview_text").takeIf { it.isNotBlank() },
                )
              )
            }
          }
          if (refs.isEmpty()) {
            refs.add(
              VoiceReference(
                id = "default",
                displayName = "默认参考",
                modelFile = legacyModelFile,
              )
            )
          }
          val defaultRef = v.optString("default_reference", refs.first().id).ifBlank { refs.first().id }
          val normalizedDefaultRef = if (refs.any { it.id == defaultRef }) defaultRef else refs.first().id

          voices.add(
            VoiceMeta(
              id = v.getString("id"),
              displayName = v.optString("display_name", v.getString("id")),
              sampleRate = v.optInt("sample_rate", 32000),
              references = refs,
              defaultReferenceId = normalizedDefaultRef,
            )
          )
        }
        return VoicepackIndex(voices)
      }

      val preferred = Assets.readText(context, "voicepacks/index.json") ?: return empty()
      val parsedPreferred = try {
        parseIndex(preferred)
      } catch (_: Exception) {
        empty()
      }
      if (parsedPreferred.voices.isNotEmpty()) return parsedPreferred

      // If external voicepacks exist but are invalid/empty, fall back to bundled assets.
      val bundled = Assets.readTextAssetsOnly(context, "voicepacks/index.json") ?: return parsedPreferred
      return try {
        parseIndex(bundled)
      } catch (_: Exception) {
        parsedPreferred
      }
    }
  }
}

class SymbolsV2(
  val symbols: List<String>,
) {
  private val symbolToId: Map<String, Int> = symbols.withIndex().associate { it.value to it.index }
  private val unkId: Int = symbolToId["UNK"] ?: -1

  fun isReady(): Boolean = symbols.isNotEmpty() && unkId >= 0
  fun idOf(sym: String): Int = symbolToId[sym] ?: unkId

  companion object {
    fun empty(): SymbolsV2 = SymbolsV2(emptyList())

    fun loadFromAssets(context: Context): SymbolsV2 {
      fun parseSymbols(jsonStr: String): SymbolsV2 {
        val arr = JSONArray(jsonStr)
        val list = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) list.add(arr.getString(i))
        return SymbolsV2(list)
      }

      val preferred = Assets.readText(context, "voicepacks/symbols_v2.json") ?: return empty()
      val parsedPreferred = try {
        parseSymbols(preferred)
      } catch (_: Exception) {
        empty()
      }
      if (parsedPreferred.isReady()) return parsedPreferred

      val bundled = Assets.readTextAssetsOnly(context, "voicepacks/symbols_v2.json") ?: return parsedPreferred
      return try {
        parseSymbols(bundled)
      } catch (_: Exception) {
        parsedPreferred
      }
    }
  }
}

object Assets {
  fun readText(context: Context, assetPath: String): String? {
    // Prefer bundled assets first to keep packaged behavior deterministic.
    val bundled = try {
      context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: Exception) {
      null
    }
    if (bundled != null) return bundled

    if (assetPath.startsWith("voicepacks/")) {
      try {
        val root = context.getExternalFilesDir(null)?.let { File(it, "voicepacks") }
        if (root != null) {
          val rel = assetPath.removePrefix("voicepacks/")
          val f = File(root, rel)
          if (f.exists() && f.length() > 0) {
            return f.readText(Charsets.UTF_8)
          }
        }
      } catch (_: Exception) {
      }
    }
    return null
  }

  fun readTextAssetsOnly(context: Context, assetPath: String): String? {
    return try {
      context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: Exception) {
      null
    }
  }
}
