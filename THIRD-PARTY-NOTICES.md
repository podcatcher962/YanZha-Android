# 第三方组件与许可 · Third-Party Notices

言札安卓版本身以 **MIT License** 发布（见 [LICENSE](LICENSE)）。
安装包内还包含下列第三方组件与模型，它们各自遵循自己的许可，本文件用于说明来源与声明。

---

## 运行时组件（随安装包分发）

### sherpa-onnx
- 文件：`lib/arm64-v8a/libsherpa-onnx-*.so`、`classes.dex` 内的 `com.k2fsa.sherpa.onnx.*`
- 来源：https://github.com/k2-fsa/sherpa-onnx
- 分发格式：官方预编译包 `sherpa-onnx-v2.0.1-android.tar.bz2`
  https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.1
- 许可：**Apache-2.0**
- 使用方式：作为安卓端离线语音识别、标点推理的运行时，未修改其源代码。

### Kotlin 标准库
- 文件：`kotlin-stdlib.jar` 编译进 `classes.dex`
- 来源：https://github.com/JetBrains/kotlin （取自 Maven Central，2.0.21）
- 许可：**Apache-2.0**
- 使用方式：sherpa-onnx 的 Java API 由 Kotlin 编写，运行时依赖它。

### Android 系统组件
- 来源：Android Open Source Project
- 许可：**Apache-2.0**
- 使用方式：WebView（界面容器）、AudioRecord（录音）、MediaCodec（音频解码）、
  MediaExtractor（音轨提取）、MediaStore（保存 txt）。这些是系统自带的 API，
  本应用不打包其实现，也不修改。

> 本应用**不包含 FFmpeg**。桌面版用 FFmpeg 处理各种容器，安卓版直接用系统解码器，
> 因此安装包里没有 GPL 组件。

---

## 模型文件（随安装包分发）

模型许可归各自的上游作者所有。若你将模型用于商业用途，请先阅读上游许可条款。

### Paraformer 语音识别模型（中英混说）
- 文件：`assets/models/model.int8.onnx`、`assets/models/tokens.txt`
- 模型名称（**必须保留**）：**sherpa-onnx-paraformer-zh-small-2024-03-09**
- 上游作者：**阿里巴巴集团通义实验室 · FunASR**
  - https://github.com/modelscope/FunASR
  - 上游转换来源：https://www.modelscope.cn/models/crazyant/speech_paraformer_asr_nat-zh-cn-16k-common-vocab8358-onnx
  - 原始模型族：Paraformer（`speech_paraformer_asr_nat-zh-cn-16k-common-vocab8358`）
- 本包内分发格式：sherpa-onnx 转换版
  https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models
- **许可：FunASR Model Open Source License Agreement v1.1**
  （版权所有 © 2023-2028 Alibaba Group，全文见
  [`licenses/FunASR-MODEL-LICENSE.txt`](licenses/FunASR-MODEL-LICENSE.txt) 与
  https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE ）

**该许可对本项目的约束与我们如何遵守：**

| 许可条款 | 内容 | 本项目做法 |
|---|---|---|
| 2.1 许可 | 可自由使用、复制、修改、分享 | 随包分发模型，仅本地推理，不提供在线服务 |
| **2.2 限制** | **必须注明出处与作者信息，并保留模型名称** | 完整模型名 `sherpa-onnx-paraformer-zh-small-2024-03-09` 保留在 README、程序「关于」页、本文件；出处与作者如上所列；许可全文随包提供（`assets/licenses/`）与源码仓库（`licenses/`） |
| 3 责任 | 模型仅作参考学习之用，阿里不承担任何责任 | 已在「关于」页的免责声明中写明转写结果可能有错，需人工核对 |
| 4.2 社区 | 不得无理贬损 | 本文件仅客观陈述许可与来源，无任何贬损表述 |
| 5 终止 | 违反条款即自动终止许可 | 如上条款均已遵守 |

> 说明：这是**模型权重**的许可，不是 OSI 标准许可，但与 MIT 兼容（MIT 允许聚合与分发第三方组件）。
> 言札自身的代码仍为 MIT；模型部分按其上游许可分发。

### CT-Transformer 中文标点模型
- 文件：`assets/models/punct.int8.onnx`
- 模型名称（**保留**）：**sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12-int8**
- 上游作者：**阿里巴巴集团通义实验室 · iic**（ModelScope）
  - https://www.modelscope.cn/models/iic/punc_ct-transformer_zh-cn-common-vocab272727-pytorch
- 本包内分发格式：sherpa-onnx 转换版
  https://github.com/k2-fsa/sherpa-onnx/releases/tag/punctuation-models
- 许可：**Apache-2.0**（ModelScope 模型页标注）
- 使用方式：为识别结果补加标点，仅本地推理。

---

## 说明

- 本项目不包含任何音视频内容、字幕库、训练数据集。
- 所有模型均在手机本地 CPU 推理。
- 安装包的 `AndroidManifest.xml` **未声明 `INTERNET` 权限**，系统层面无法联网。
- 若你是权利人并认为上述分发方式不妥，请通过
  [Issues](https://github.com/podcatcher962/YanZha-Android/issues) 联系，我们会调整或移除。

---

**© 永远的兰兰 · Lanlan Eternal** — https://github.com/podcatcher962/YanZha-Android
