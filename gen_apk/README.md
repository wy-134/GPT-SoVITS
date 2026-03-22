# GPT-SoVITS Offline APK (Scheme B)

目标: 把你当前的 5 个角色 (`anon/rana/soyo/taki/tomori`) 做成一个 **离线** Android APK:
- 可切换角色
- 可切换参考风格
- 输入文本
- 本地生成并播放 `wav`

这里的实现思路是:
1. 在电脑端把每个角色的权重导出成手机端可加载的 TorchScript 模型 (`model.pt`) + 参考包 (`ref_*.pt`)。
2. APK 仅做:
   - 文本 -> phone ids (OpenJTalk 前端，尽量对齐桌面 G2P)
   - PyTorch 推理 -> 音频
   - 写 `wav` + 播放

## 目录
- `gen_apk/exporter/`: 导出 voicepacks 的脚本与配置
- `gen_apk/android_app/`: Android Studio 工程 (Compose + PyTorch)

## Step 1: 导出 Voicepacks

导出 voicepacks 到一个目录 (推荐不要直接打进 APK, 否则体积会非常大):

```bash
cd /Users/yingfanqaq/mycodelibrary/voice/GPT-SoVITS
/Users/yingfanqaq/miniforge3/bin/python gen_apk/exporter/export_voicepacks.py \
  --out gen_apk/voicepacks_out \
  --device cpu
```

只导出某一个角色:

```bash
/Users/yingfanqaq/miniforge3/bin/python gen_apk/exporter/export_voicepacks.py \
  --only tomori \
  --out gen_apk/voicepacks_out
```

导出后你应该能看到:
- `<out>/index.json`
- `<out>/symbols_v2.json`
- `<out>/<voiceId>/model.pt` (每个角色一份)
- `<out>/<voiceId>/ref_*.pt` (每条参考一份)
- `<out>/<voiceId>/meta.json`

### 把 voicepacks 放到手机里 (推荐)

App 会优先从下面这个目录读取 voicepacks:

`/sdcard/Android/data/com.yingfanqaq.gptsovits.offline/files/voicepacks/`

最简单的方式是把导出目录命名成 `voicepacks` 然后 push:

```bash
# 先导出到一个叫 voicepacks 的目录
/Users/yingfanqaq/miniforge3/bin/python gen_apk/exporter/export_voicepacks.py \
  --out gen_apk/voicepacks

# 再拷贝到手机的 app 专属目录 (需要已安装 APK + 开启 adb)
adb push gen_apk/voicepacks /sdcard/Android/data/com.yingfanqaq.gptsovits.offline/files/
```

### 打进 APK assets (不推荐, 只适合 1-2 个角色)

如果你一定要 bundle 进 APK, 把导出目录拷贝到:

`gen_apk/android_app/app/src/main/assets/voicepacks/`

## Step 2: 构建 APK

用 Android Studio 打开:
- `gen_apk/android_app`

然后 `Run` 到真机或模拟器即可。

命令行构建 (可选):

```bash
cd gen_apk/android_app
./gradlew assembleDebug
```

注意:
- 需要先安装 Android SDK (最省事: 安装 Android Studio，然后在 SDK Manager 里装 Platform/Build-Tools)。
- 如果你看到 `SDK location not found`:
  - 优先确认 SDK 是否存在于默认路径: `~/Library/Android/sdk`
  - 或在 `gen_apk/android_app/local.properties` 里写 `sdk.dir=...` 指向你的 SDK 路径
    - 可参考 `gen_apk/android_app/local.properties.example`
- 如果你平时用 `jenv` 固定在 Java 8，本项目的 `gen_apk/android_app/gradlew` 会在 macOS 下自动切到 JDK 17 来跑 Gradle/AGP。

## App 内可调参数 (Settings)
- 参考风格: 每个角色可切换 5 条参考（由导出配置决定）
- Device: `CPU` / `VULKAN` (GPU, 实验性; 失败会自动回退到 CPU)
- Threads: PyTorch 线程数
- Top-k: GPT 采样的 top-k (越小越稳定，`1` 接近贪心解码)
- Post gain / Normalize / Trim silence: 简单后处理

## 已做的优化
- `model.pt` 是按 **每个角色**导出的单文件基模型。
- 参考音频相关的常量在导出时预计算并写入 `ref_*.pt`:
  - prompt semantic (`prompts`)
  - speaker embedding (`sv_emb`)
  - reference phones (`ref_seq`)
  - reference spectrogram (`refer`)
- APK 端不再需要跑 SSL/HuBERT、BERT、SV 模型。

## 已知限制 (当前版本)
- 即使模型与参考一致，手机端与电脑端输出仍可能有细微差异（浮点实现/设备内核/线程调度差异）。
- 模型体积与推理耗时都比较大，最终 APK 可能很大; 性能取决于手机 CPU/内存。
