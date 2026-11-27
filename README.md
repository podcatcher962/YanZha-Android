# 言札 · 安卓版

把手机里的语音变成文字。**全程离线**，不联网、不上传、不要账号。

这是 [言札 YanZha](https://github.com/podcatcher962/YanZha) 的安卓版：桌面版处理长录音和五种语言，手机版专心做手机上的事——随手录一段、把手机里已有的音频文件转成文字。

---

## 它解决什么问题

手机里其实躺着一堆有用的声音：会议录音、通话录音、采访、播客、自己哼的旋律、拍的视频。想变成文字，通常只有三条路：买会员、等云端排队、或者手动打。这个软件把识别模型直接装进手机，**飞行模式下也能转**。

| 场景 | 用法 |
|---|---|
| 开会/听讲，来不及记 | 点一下录，说完再点一下，文字直接出来 |
| 手机里已有录音 | 打开文件转，mp3 / m4a / wav / amr / flac / ogg 都行 |
| 视频里的话 | 转写视频时自动抽音轨，不用先转成音频 |
| 别的 App 里的音频 | 文件管理、微信、QQ 里长按 → 分享 / 打开方式 → 言札，直接开始转 |

---

## 怎么用

1. 打开应用，等一两秒（引擎在加载，按钮会显示「准备中」）
2. 第一次会问麦克风权限，选**仅在使用中允许**
3. **当面说话**：点中间的大圆按钮开始，说完再点一下，结果立刻出来
4. **转文件**：点「打开音频文件转写」，选手机里的音频或视频
5. 转完可以「复制文字」，也可以「存成文件」自己选位置
6. 想留住自己说的话，打开「保存录音」开关，原声一起存成 wav
7. 点右上角「已存」能看已经存下来的文字和录音，可以单条删，也可以一次清空

转写超过 100 字会**自动存一份**到 `手机存储/Download/言札/`，装新版本、程序被杀、手机没电都不会丢。录音存在 `Download/言札/录音/`，**默认不存**，要自己把开关打开（存录音会占空间，一分钟约 1.9 MB）。

大文件转写时大圆按钮会变成「取消」，随时可以停，已经转出来的部分保留。转写期间屏幕常亮，不会因为熄屏被系统冻住。

---

## 实测数据

测试机：Redmi K60E（天玑 8200，Android 14），同一个包直接安装，未做任何特殊优化。

| 项目 | 结果 |
|---|---|
| 十几秒短句（40 字） | 全对，0.3 秒出结果 |
| 中英混说（meeting / API） | 全对，标点也全对 |
| 3 分 24 秒播客（203 秒，44.1kHz 立体声） | 10.4 秒，13 段，约 820 字，标点正常 |
| 3 分 10 秒（189.6 秒，16kHz） | 3.0 秒，12 段，907 字 |
| 31.6 秒口述 | 0.5 秒，155 字 |
| 引擎加载 | 1.5 秒（首次打开稍慢） |
| 安装包 | 182.4 MB |

判断有没有丢段，用**字数除以秒数**：中文播客正常语速是 4~6 字/秒。明显低于 4 就是掉段，高于 6 就是在重复编造。上面 203 秒那条算出 4.0 字/秒、189.6 秒那条 4.8 字/秒，都在正常区间。

**为什么长音频慢？** 识别本身只占 60 秒，剩下的时间耗在安卓系统的音频解码器上：一小时 44.1kHz 的文件有 13 万帧，每一帧都要跟系统解码器握一次手。这个开销跟帧数成正比，改代码绕不过去。短音频只有一段，所以显得特别快。

---

## 已知限制

- **微信语音转不了。** 微信语音是 silk 编码，存在它的私有目录里，别的 App 拿不到。这不是不想做，是没有权限，任何第三方 App 都一样。
- **只有安卓。** 没有 iOS 版：iOS 不允许把这种体积的模型随包分发，也不允许后台长时间跑推理。
- **普通话为主。** 模型支持普通话、河南话、天津话、四川话等，口音很重或方言较偏时错字会明显增多。
- **标点对短句会偏保守。** 一句话说得太连贯，中间该有的逗号可能被合并成一个句号，不影响阅读。
- **一小时以上的超长音频建议交给桌面版。** 手机版能转，但要等 8 分多钟；桌面版几分钟内跑完，还能分人、导出 Word。
- **没有联网权限。** 安装包在 Manifest 里根本没有声明 `INTERNET`，系统层面就上不了网。

---

## 自己打包

仓库里**不含模型和预编译库**（合计 160 MB 以上，超过源码仓库该有的体积），要自己下。

### 需要的东西

| 项 | 说明 |
|---|---|
| JDK 17 | 编译 Java 用 |
| Android SDK | 需要 `platforms/android-34` 和 `build-tools/34.0.0` |
| sherpa-onnx 安卓预编译包 | 语音识别运行时 |
| 两个模型 | 识别 + 标点 |

```bash
# 1) sherpa-onnx 运行时（43 MB，解出 aar/ 和 jni/）
curl -LO https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.1/sherpa-onnx-v2.0.1-android.tar.bz2
tar xf sherpa-onnx-v2.0.1-android.tar.bz2

# 2) Kotlin 运行时（sherpa 的 Java API 依赖 Kotlin）
curl -LO https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.0.21/kotlin-stdlib-2.0.21.jar

# 3) 识别模型（79 MB，中英混说）
curl -LO https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2
tar xf sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2

# 4) 标点模型（76 MB）
curl -LO https://github.com/k2-fsa/sherpa-onnx/releases/download/punctuation-models/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12-int8.tar.bz2
tar xf sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12-int8.tar.bz2
```

### 摆成这个结构

```
<YOUR_BUILD>/
  dl/jdk-17.0.13+11/          JDK
  sdk/build-tools/34.0.0/     Android SDK
  sdk/platforms/android-34/
  lanlan.keystore             你自己的签名密钥（可选）

<YOUR_SHERPA>/
  aar/classes.jar             从 sherpa-onnx-2.0.1.aar 里取出的 classes.jar
  aar/jni/arm64-v8a/*.so      预编译包里的 jni 目录
  kotlin-stdlib.jar

<YOUR_MODELS>/
  model.int8.onnx             识别模型
  tokens.txt                  识别模型词表
  punct.int8.onnx             标点模型
```

### 打包

```bash
export YANZHA_BUILD_HOME=/path/to/build
export YANZHA_SHERPA=/path/to/sherpa
export YANZHA_MODEL_DIR=/path/to/models
export YANZHA_KS=/path/to/your.keystore     # 不设就只出未签名包
export YANZHA_KS_PASS=your_password

python build.py                # 打 arm64-v8a，产物在 dist/YanZha.apk
python build.py --abi x86_64   # 给模拟器用
```

构建不依赖 Gradle，五步手工链路都在 `build.py` 里，出问题时每一步的错误都会原样打印。

---

## 版本记录

### 0.6.3

- **修掉长音频掉字**（重要）：识别模型单段只能吃约 24 秒，超出的部分直接被丢掉。0.6.2 及之前按 22~34 秒切段，等于每一段都在浪费。实测一段 189.6 秒的音频，旧版只转出 65 字（应为 900 字，丢 93%），现在 907 字，十二段一字不缺；文件路径与录音路径统一成 12~18 秒切段，按能量最低处下刀，尽量不切断字
- **「已存」面板**：右上角点开能看到已经存下的文字和录音，单条删除、也可以一次清空
- **保存录音**：录音转写时可以把原声一起存成 wav（`Download/言札/录音/`），默认关闭，开关在首页
- **录音也分段识别**：以前一次录 30 秒以上会整段空白，现在按 12~18 秒切开逐段识别再拼接
- 列表会过滤掉系统登记出来的 0 字节假文件，不会出现点了删不掉、打不开的空条目

### 0.6.1

- 修正「关于」页的模型许可标注：Paraformer 使用 FunASR Model License v1.1（要求注明出处、作者并保留模型名），原标注有误，已改正并附上完整模型名与来源
- 两份许可全文随安装包提供（`assets/licenses/`）

### 0.6.0

- **转写中可以取消**：大圆按钮在转写时变成「取消」，已转出的部分保留
- **结果自动存盘**：超过 100 字自动存到 `Download/言札/`
- **转写中再送文件进来会明确提示**，不再毫无反应
- 新增「关于」页：软件说明、用法、隐私、免责声明、开源组件署名、版本号
- 「清空」超过 200 字要二次确认

### 0.5.2

- 长音频提速：一小时播客 747 秒 → 522 秒
- 解码与识别拆成两条线程，解码改成阻塞等待，环形缓冲全程零分配
- 修掉时长少报的问题（逐段取整，一集少报 66 秒）

### 0.4.0

- 加入文件导入：mp3 / m4a / wav / amr / flac / ogg，视频自动抽音轨
- 超过 36 秒自动分段，按能量最低处切，避免切断字
- 支持从文件管理、微信「分享 / 打开方式」直接送进来

### 0.3.0

- 加入标点模型（CT-Transformer int8）
- 识别线程 2 → 4

### 0.1.0

- 首个版本：录音转文字、中英混说

---

## 第三方组件与署名

语音识别不是从零写的，站在这些项目上：sherpa-onnx（Apache-2.0）、Paraformer 识别模型与 CT-Transformer 标点模型（阿里巴巴通义实验室 FunASR，分别使用 FunASR Model License v1.1 与 Apache-2.0）、Kotlin 标准库、Android 系统组件。

逐条来源、模型名称、许可条款与本项目的遵守方式，见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)；许可全文在 [`licenses/`](licenses/)。

本项目代码以 MIT 发布，见 [LICENSE](LICENSE)。

**© 2026 永远的兰兰 · Lanlan Eternal**
免费软件，请勿转售。识别结果由机器生成，可能有错，重要内容请自行核对。
