# isolated —— 1.0.4 起不再打进 APK 的源码与资源

这个目录里放的是「本地视觉 / 旧游戏自动化 / 旧插件 UI」整条链路的原始文件。
**不参与 Gradle 构建**（不在 `app/src/main` 下），只是留档 + 需要时能搬回去。

## 为什么不打包

1.0.4 起「看屏幕」全部交给云端多模态（`deepseek-flash`），本地 MNN 视觉模型、
`:vision` 子进程、旧的情绪陪玩感知循环、模型下载中心都不再需要。
删掉后 APK 少了：

- `assets/models`、`assets/sensevoice`、`assets/vision`、`assets/knowledge`（~1GB 权重 + 分词器）
- `assets/stellar.apk`（4.8MB，注⼊已停）
- `jniLibs/arm64-v8a/libMNN*.so`、`libllm.so`、`libMNNOpenCV.so`（~7MB）
- 旧 Kotlin 源码（dex 里少一大块）

包里只剩语音用的 `libonnxruntime.so` + `libsherpa-onnx-*.so`、唤醒词 `assets/kws`。

## 隔离了什么

| 路径 | 内容 |
| --- | --- |
| `assets/models/`、`assets/sensevoice/`、`assets/vision/`、`assets/knowledge/`、`assets/nexus_kws.onnx`、`assets/stellar.apk` | 模型权重、识图分词器、知识库、旧唤醒词、Stellar 安装包（已加进 `.gitignore`，不进 git） |
| `jniLibs/arm64-v8a/libMNN*.so`、`libllm.so`、`libMNNOpenCV.so` | 本地视觉/本地小模型的原生库 |
| `cpp/` | `mnn_recognizer.cpp` 与 MNN/llm 头文件（CMake 工程） |
| `src/main/java/.../game/`（27 个文件） | `ModelManager`、`VisionHub`、`VisionWorker*`、`LocalScreenRecognizer`、`LocalRecognizerNative`、`VisionSelfCheck`、`VisionStage`、`VisionSteps`、`ScreenAnalysis`、`DailyCollector`、`Dataset*`、`Touch*`、`GameAutoPilot`、`GamePlanner`、`GamePerceptionLoop`、`GameRuleRunner`、`GameProfile*`、`GameKnowledge*`、`CollectScene`、`RuleEngine`、`RegionExtractor` |
| `src/main/java/.../agent/LocalActionPlanner.kt` | Executor 的本地子目标决策（依赖 `VisionHub`） |
| `src/main/java/.../agent/tools/StartGameAutoTool.kt`、`StopGameAutoTool.kt` | 旧的「游戏托管」工具（注入已停） |
| `src/main/java/.../ui/PluginTab.kt`、`DatasetAnnotatorScreen.kt` | 隐藏的插件 Tab、数据标注页（依赖 `game` 采集类） |
| `src/main/java/.../ui/StellarSetupGuide.kt`、`system/StellarInstaller.kt` | Stellar 安装引导（`stellar.apk` 已移走） |
| `src/test/java/.../game/VisionGuardTest.kt`、`VisionSelfCheckTest.kt` | 上面这些类的单测 |

## 搬回去的步骤

1. **资源**：把 `isolated/assets/*` 拷回 `app/src/main/assets/`，`isolated/jniLibs/arm64-v8a/*.so` 拷回
   `app/src/main/jniLibs/arm64-v8a/`，`isolated/cpp` 拷回 `app/src/main/cpp`。
   并把 `.gitignore` 里 `isolated/assets/models/`、`isolated/assets/sensevoice/` 两行删掉。
2. **Gradle**（`app/build.gradle.kts`）加回：
   ```kotlin
   defaultConfig {
       externalNativeBuild {
           cmake {
               cppFlags += listOf("-std=c++17", "-fexceptions", "-frtti")
               arguments += listOf("-DANDROID_STL=c++_shared")
           }
       }
   }
   externalNativeBuild {
       cmake {
           path = file("src/main/cpp/CMakeLists.txt")
           version = "3.30.5"
       }
   }
   androidResources { noCompress += listOf("json", "mnn", "onnx", "bin", "tok", "mtok", "jsonl") }
   ```
   （具体参数以 `git show v1.0.3:app/build.gradle.kts` 为准。）
3. **源码**：把 `isolated/src/main/java/com/nexus/agent/...` 下的文件拷回 `app/src/main/java/com/nexus/agent/...`；
   单测拷回 `app/src/test/...`。
4. **Manifest**：在 `app/src/main/AndroidManifest.xml` 加回
   `<service android:name=".game.VisionWorkerService" android:exported="false" android:process=":vision" />`。
5. **调用点**：`VisionRouter` / `VisionRoute` / `CopilotVision` / `PersonaEngine` / `CopilotEngine` /
   `Executor` / `NexusApplication` / `LogExporter` / `SettingsTab` / `MainActivity` / `ToolRegistry` 里
   被删掉的本地分支、UI、工具注册需要逐一恢复 —— 最省事的做法是从 `v1.0.3` tag 对照
   `git diff v1.0.3 -- <file>` 看被改了什么，再按需合回。

> 提示：`VisionRouter` / `VisionRoute` 在 1.0.4 已按「纯云端」重写并保留同名 API，
> 直接拷旧源码会编译不过；要恢复本地腿必须连带这两个类一起回到 `v1.0.3` 版本。
