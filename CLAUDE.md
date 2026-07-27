# CLAUDE.md — SodaMusic

> 本文件是给 AI agent（Claude Code 等）的项目导航。务必与代码保持一致；改架构时同步更新这里。

## 项目简介

SodaMusic：基于 **Kotlin Multiplatform + Compose Multiplatform** 的开源音乐播放器，复刻字节「汽水音乐」深绿主题 UI，**12 种免费 VIP 音效**。核心 DSP 用 **C99** 实现，Android 经 NDK 编译为原生库并端到端接管解码→处理→播放管线。

- 平台：Android / Desktop(JVM) / iOS(iosMain 仅占位)
- 栈：Kotlin 2.0.21、Compose Multiplatform 1.7.1、AGP 8.5.2、Android NDK 27 + CMake 3.22.1
- minSdk 24 / targetSdk 35 / compileSdk 35

## 源码布局（`SodaMusic/composeApp/src/`）

```
commonMain/                    # 跨平台共享 Kotlin
├── audio/effects/             # DSP 算法（桌面端实际运行；Android 用同名 C 实现的等价物）
│   ├── EffectProcessor.kt     #   桌面 DSP 总链：EQ→压缩→饱和→空间→展宽→FDN→黑胶
│   ├── HrtfBinaural.kt        #   HRTF 双耳渲染（ITD + 头部遮蔽 + 耳廓陷波 + 绕头旋转）
│   ├── FdnReverb.kt           #   8 线 Householder 矩阵 FDN 混响
│   ├── BiquadFilter.kt        #   双二阶 IIR（peaking/shelf/lowpass/notch）
│   ├── Compressor.kt / OnePole.kt / VinylProcessor.kt / FFT.kt / Resampler.kt
│   └── AudioEffect.kt         #   ★ 预设枚举（ordinal 必须与 C 引擎对齐，见下）
├── audio/MusicPlayerController.kt   # 播放控制 + EffectProcessor 状态
├── model/ ui/ utils/

nativeDsp/c/                   # ★ C99 原生 DSP 引擎（Android 用）
├── soda_dsp.c / .h            #   与 commonMain/effects 同算法的 C 实现
├── soda_jni.c                 #   JNI 桥（@JvmStatic，handle 用 jlong 传）
└── CMakeLists.txt             #   纯 C，无 libc++ 依赖 → libsodadsp.so

androidMain/                   # Android 实现
├── audio/MediaCodecDecoder.kt        # MediaExtractor+MediaCodec 全格式解码→PCM
├── audio/effects/NativeDsp.kt        # JNI 封装：System.loadLibrary("sodadsp")
└── NativeAudioPlayer.kt              # MediaCodec→NativeDsp→AudioTrack，逐块实时

desktopMain/                   # Desktop JVM 实现
├── audio/decode/Mp3Decoder.kt        # ★ JLayer 解码，必须用内置 SampleBuffer
└── NativeAudioPlayer.kt              # JLayer→EffectProcessor(Kotlin)→SourceDataLine
iosMain/                       # AVAudioPlayer 占位，无自定义 DSP
```

## 音频管线（按平台）

**Android（原生 C）：** `MediaCodec 解码 → libsodadsp.so(C) 实时处理 → AudioTrack`
- 逐块（1024 帧）处理，支持播放中实时切音效（pendingEffect 在 chunk 边界生效）
- Visualizer 挂 AudioTrack audioSessionId，频谱反映处理后输出
- 原生库加载失败时安全降级为 PCM 直播（不崩）

**桌面（Kotlin 移植）：** `JLayer 解码 → EffectProcessor(Kotlin) → SourceDataLine`
- 实时逐块（2048 帧），源采样率开线（零重采样），阻塞写做背压
- 桌面**不加载** libsodadsp（机器无 Windows C 编译器，见「已知坑」），跑同算法的 Kotlin 移植

两端跑的是**同一套算法、同一套预设参数**，只是 Android=C、桌面=Kotlin。

## 音效预设 + 关键不变量 ⚠️

`AudioEffect` 枚举 13 项 = `NONE` + 12 个 VIP 音效：
`NONE, SMART, SURROUND_360, SUPER_BASS, CLEAR_VOCALS, AUDIO_3D, HIFI_LIVE, DYNAMIC_EDM, ROCK, VINTAGE, SPATIAL_AUDIO, CONCERT_HALL, KARAOKE`

**必须同时维护的两份实现（改一个预设要改两处）：**
1. `commonMain/.../EffectProcessor.kt` 的 `configure()` `when(effect)` —— 桌面用
2. `nativeDsp/c/soda_dsp.c` 的 `soda_configure()` `switch(effectId)` —— Android 用

**ordinal 对齐铁律：** C 的 `case N:` 编号必须等于 `AudioEffect` 的 ordinal。effectId 直接透传 JNI（`nativeConfigure(handle, effect.ordinal)`）。增删/重排枚举时**必须同步改 C 的 case 编号**，否则 Android 会用错预设。

空间类预设（SURROUND_360 / AUDIO_3D / SPATIAL_AUDIO）靠 HRTF 让声源绕头旋转；FRONT 类（HIFI_LIVE / CONCERT_HALL）Mid 固定前方 + FDN 外化；KARAOKE 做中置人声消除（M/S）+ 保留低频。

## 构建 / 运行

环境（Windows）：
- `JAVA_HOME = D:\Users\admin\AppData\Local\Programs\Android Studio\jbr`（用 Android Studio 自带 JBR，含 javac）
- NDK 27.0.12077973 + CMake 3.22.1 位于 `D:\playground\androidsdk`
- Gradle 依赖本地缓存：`D:\AI\gradle-dep-dir`（`GRADLE_USER_HOME` 指向它）

```bash
cd SodaMusic
./gradlew.bat --stop                      # 先停 daemon，避免状态问题
./gradlew.bat :composeApp:compileKotlinDesktop --no-daemon   # 桌面编译（快，验证 Kotlin）
./gradlew.bat :composeApp:assembleDebug --no-daemon          # Android APK（含 4 ABI 原生编译）
./gradlew.bat :composeApp:run --no-daemon                    # 跑桌面端（mainClass=com.sodamusic.player.MainKt）
```
全量构建（尤其冷启 + NDK 4 ABI）可能要数分钟到 ~10 分钟。提交前至少跑通 `compileKotlinDesktop` + `assembleDebug`。

Android APK：`composeApp/build/outputs/apk/debug/composeApp-debug.apk`，应包含 `lib/{arm64-v8a,armeabi-v7a,x86,x86_64}/libsodadsp.so`。

## 已知坑

- **桌面无原生 C**：这台机器没有 Windows C 编译器（NDK 的 clang 缺 Windows 头、未装 MSVC/MinGW/LLVM），所以桌面跑 Kotlin 移植而非 libsodadsp。要统一成 C 需先装 clang/MinGW 并加桌面 JNI 构建任务。
- **JLayer 解码必须用内置 `SampleBuffer`**：曾用自搓 Obuffer 导致浮点→短整型换算错、99.4% 采样削波 → 持续杂音。已修，勿回退。
- **文件编码**：`.toml/.properties/.kts/.xml/.md` 一律 UTF-8 **无 BOM**。现有 `AGENTS.md` 是 GBK 乱码（待修），别照抄。
- **PowerShell**：用 `curl.exe`（不是 `curl` 别名）；`;`/`&&` 在 PS 5.x 行为不同；`Set-Content -Encoding UTF8` 带 BOM，需用 `New-Object System.Text.UTF8Encoding($false)`。
- **`.cxx/`**（NDK/CMake 缓存）、`Analyze.java`/`.tmp_analyze/`（本地诊断脚本）已 gitignore，勿入库。

## 提交约定

- 直接提交到 `master`（本项目单人工作流，历史均直提 master）。
- commit message 用中文，描述「做了什么 + 为什么」；音效/解码类改动注明是否两端同步、是否经验证。
- 提交前确认 `.cxx/`、`build/`、临时脚本未被 `git add` 进去。
