# AndroidFace

面向个人非商用的 Android 前置相机应用。SCRFD-500M-KPS 实时检测人脸并标出五点；打包 EdgeFace-XXS 模型和参数后，可以在本地注册、识别名册中的人，并将不匹配的人标为未知。相机帧、对齐裁片和查询向量不写入文件。识别结果仅供提示，不用于身份认证或活体检测。

## 构建与运行

使用 JDK 21、Android SDK API 37 和 Build Tools 36.0.0；应用最低支持 API 24。以下命令在项目根目录运行。

- **个人自用 Release（ARM64 手机）：** 先按[工件和本机评估](#工件和本机评估)准备本地模型，再运行 `.\gradlew.bat :app:assembleRelease`。默认打包本地 EdgeFace 模型和未标定的评估参数，仅包含 `arm64-v8a`。Gradle 输出 `app/build/outputs/apk/release/app-release-unsigned.apk`，安装前需签名。含评估模型的 APK 不分发。
- **Debug（开发或模拟器）：** 运行 `.\gradlew.bat :app:assembleDebug`，输出 `app/build/outputs/apk/debug/app-debug.apk`，包含 `arm64-v8a`、`armeabi-v7a`、`x86_64` 和 `x86`。本地工件存在时也会打包。
- **仅检测 Release：** 运行 `.\gradlew.bat :app:assembleRelease -PincludeLocalEdgeFace=false`，不打包本地评估工件。

如果已在本机签成 `app/build/outputs/apk/release/app-release.apk`，可运行 `adb install -r app/build/outputs/apk/release/app-release.apk` 安装。覆盖安装须沿用原签名；不同签名的 Debug 和 Release 不能互相覆盖，卸载旧版会清除本地名册和设置。首次启动后授予相机权限。

取消系统权限弹窗后可以再次请求。应用在权限请求前后比较系统的权限说明状态，确认从可再次请求变为不再弹窗时，记住系统设置入口。权限未开启时可直接前往设置。[AndroidX Activity Result 源码](https://github.com/androidx/androidx/blob/androidx-main/activity/activity/src/main/java/androidx/activity/result/contract/ActivityResultContracts.kt) · [Android 权限控制器源码](https://android.googlesource.com/platform/packages/modules/Permission/+/refs/heads/main/PermissionController/src/com/android/permissioncontroller/permission/ui/GrantPermissionsActivity.java)

设置内可选择前摄分析分辨率偏好、模型输入、CPU/XNNPACK、自动或手动 1–4 线程，并调整检测分数和 NMS 阈值。相机尺寸以设备实际协商为准。初始配置使用 960×720 采集偏好、640×640 模型输入、0.50 分数阈值、0.40 NMS 阈值。它们是预置起点，可按设备和场景调整。

## 本地身份名册

识别工件已随包带入时，在「名册」里注册并保存身份，再打开「本次前台会话开启识别」。若显示「未安装符合此构建要求的识别工件或参数」，当前 APK 仍可检测人脸，但不能注册或识别身份；检查本地工件后重新构建并签名，重装同一个 APK 不会补齐工件。

- 在「名册」里由本人阅读用途、明确同意、开始单脸采集。多帧一致后仍需确认保存。注册允许重名，名册用稳定 ID 区分。明确选择已有身份才能更新或重录；疑似跨身份重复会阻止保存，并提示核对和重采，不会自动合并。
- 开关只作用于本次前台会话。未知、质量不足、待确认、服务或名册不可用分开显示。多人交叉或轨迹歧义时清除显示，需要重新确认。关闭、停流、超时和后台切换作废未提交的采集。
- 只保存 Android Keystore AES-GCM 保护的名册快照。名册不参与备份。可逐个删除模板、删除某个身份的全部模板或撤回同意；成功后清除旧标签并丢弃旧回执。不可读名册可重试，或经确认移除。删除保证应用不再匹配该模板，不承诺闪存物理覆写。

### 工件和本机评估

从 Idiap 固定修订 `e710f4647ac4dde011c13f82224539d24800ab92` 获取 `edgeface_xxs.pt`，并取 EdgeFace 推理源码修订 `ba955538e06a03249ce4f6a3217a1031b44b631f`。以下命令用 `uv` 安装固定导出依赖，验证权重及上游模型入口的哈希，导出固定形状 FP32 ONNX，同时在独立目录记录输入、PyTorch 和桌面 CPU ORT 参考输出：

```powershell
uv run --script tools/export_edgeface.py --source <推理源码目录> --weights <权重路径> --assets local-edgeface/debug --evidence <私有证据目录>
Copy-Item tools/edgeface-evaluation.properties local-edgeface/debug/edgeface.properties
.\gradlew.bat :app:assembleRelease
```

`tools/edgeface-evaluation.properties` 仅供本机验证，其中的阈值、名册容量和时序不代表发布参数。可在同环境下分别设置 `schedule=serial/deferred` 对比归还 I420 前后处理，设置 `sourcePixels=direct/cached` 对比同帧直接采样和复用 SCRFD 的 RGB；两档的裁片都在归还原始帧前生成，延后任务只持有定长自有张量。识别使用独立的 CPU 单线程 ORT 会话。诊断页记录最近一次识别的对齐、推理耗时与轨迹首次确认 P50/P95；不会记录身份、模板和裁片。

`local-edgeface/debug/` 是 Debug 和默认个人 Release 共用的本地工件目录，虽名为 `debug`，但也供 Release 打包。目录被 Git 忽略，新检出后需先生成 `edgeface_xxs.onnx`、`edgeface_xxs.sha256` 和 `edgeface.properties` 这三个文件才能使用识别。工件缺失、损坏或不兼容时，应用保留 SCRFD 检测，不启用身份匹配。

若取得适用授权并完成标定，可用 `-PlicensedEdgeFaceAssets=<已审查目录>` 为 Release 替换本地评估工件。该目录应仅有上述三个文件，且 `edgeface.properties` 须设置 `status=calibrated` 并引用 `evaluationReport`。公开的 EdgeFace 权重与代码许可独立，SCRFD 权重许可也须单独核清。

### 事件评估

`uv run --script tools/evaluate_edgeface.py <校准集.json> <留出集.json> <候选参数.json> --max-fpir <目标上限>` 使用按参与人分离的固定事件。每个数据集包括 `consented`、`templateSpace`、`roster`（`person/session/vectors`）、`events`（`id/person/session/samples`），以及可选的 `duplicates`（`person/session/vectors`）。`person` 使用匿名稳定 ID，未注册者不在 `roster`；`samples` 按 `ms` 递增，质量拒绝填 `vector: null`，调度跳过加 `skipped: true`，轨迹歧义加 `reset: true`。登记和查询必须跨会话。候选参数是 JSON 数组，每项包含 `templates`、`matchThreshold`、`matchMargin`、`duplicateThreshold`、`confirmationFrames`、`confirmationWindowMs` 和 `labelAgeMs`。工具在校准集配对比较候选，只验证冻结的方案，不用留出集调参；输出 FPIR、FNIR、错身份、质量拦截、去重错误和确认时间，事件比例附 95% Wilson 区间。输入与临时证据应留在私有目录，不随 APK 发布。

## 相机和推理

- CameraX 的 Preview 和 YUV ImageAnalysis 使用同一个 ViewPort。分析线程最多提交一帧，繁忙时在复制前丢弃。完成复制或丢弃时立即关闭 ImageProxy。[CameraX 非阻塞分析队列实现](https://android.googlesource.com/platform/frameworks/support/+/077561d1a0c08a5fd6b285c818d1d682bc4b5ace/camera/camera-core/src/main/java/androidx/camera/core/ImageAnalysisNonBlockingAnalyzer.java)
- 预览停止送帧时遮住上一帧。画面曾正常播放后发生中断时，可重新绑定前摄。系统相机访问关闭时，需先在系统中开启相机访问。[Android 相机访问开关](https://developer.android.com/training/permissions/explaining-access#toggles)
- 主进程与私有 `:ai` 服务使用 AIDL。API 27 起用一槽共享 I420 缓冲，API 24–26 使用可靠管道。服务端创建管道并以 AIDL 返回值交接写端，保持可靠管道的关闭状态语义。结果按连接代、相机会话和帧 ID 关联。UI 只接受当前连接代的提交与结果。超时时停止显示并等待读取结束，AI 进程重新连接时建立新的缓冲。[AOSP 文件描述符交接](https://android.googlesource.com/platform/frameworks/base/+/android-13.0.0_r1/core/java/android/os/ParcelFileDescriptor.java) · [AOSP 服务绑定回调](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/content/ServiceConnection.java)
- AI 进程复用一个 HandlerThread。服务销毁时将模型和共享缓冲释放排入同一队列，服务重建后的推理排在释放之后。[AOSP Service 生命周期实现](https://android.googlesource.com/platform/frameworks/base/+/5460282/core/java/android/app/ActivityThread.java) · [AOSP HandlerThread 实现](https://android.googlesource.com/platform/frameworks/base/+/android13-release/core/java/android/os/HandlerThread.java)
- SCRFD 按裁切和旋转生成 RGB FP32 张量，等比缩放并在右侧或下方填黑，使用 `(pixel - 127.5) / 128`。跨检测头执行 NMS，保留多人结果。[InsightFace SCRFD 参考实现](https://github.com/deepinsight/insightface/blob/master/detection/scrfd/tools/scrfd.py)
- 框和五点先回到原始分析缓冲坐标，再依次映射到传感器和预览坐标。CameraX 的预览矩阵已处理裁切、旋转和镜像。[CameraX ImageInfo 坐标约定](https://android.googlesource.com/platform/frameworks/support/+/androidx-main/camera/camera-core/src/main/java/androidx/camera/core/ImageInfo.java#80) · [CameraX 预览矩阵实现](https://android.googlesource.com/platform/frameworks/support/+/androidx-main/camera/camera-view/src/main/java/androidx/camera/view/PreviewTransformation.java#376)
- 每个模型会话锁定输入高宽。自动模式按机型、相机、模型尺寸、运行时和配置保存校准结果，在可比帧龄与更新率内优先选择 CPU 开销较低的配置。XNNPACK 首次在当前尺寸和线程配置运行时与 CPU 输出校对。热状态升高时降低分析提交频率，保留所选输入尺寸。[ONNX Runtime 的 XNNPACK 线程配置](https://onnxruntime.ai/docs/execution-providers/Xnnpack-ExecutionProvider.html)
- 校准用上一结果完成至下一帧进入分析器之间的空档判断采样是否中断。单帧推理耗时计入样本。热降频会清空正在收集的批次，恢复后重新采集该档样本。
- API 30 起，AI 重连时按进程名、PID 和记录时间核对系统退出原因。普通进程终止后仍可使用原推理配置。确认原生崩溃或看门狗发现原生调用卡住时暂停对应配置，直到用户重新校准。系统退出记录不可用时，依据未结清的会话记录保守恢复。[AOSP 退出记录实现](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/app/ActivityManager.java#4534) · [AOSP 退出原因](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/app/ApplicationExitInfo.java)

## 诊断与模型

预览耗时包含预处理、SCRFD 推理、解码和 NMS。诊断页另列跨进程交接、帧龄、结果更新率、相机捕获间隔、分析丢帧原因和 AI 服务恢复时间。历史样本采用 12 秒窗口，当前断流间隔在同一相机会话内持续计时。Canvas 时间记录绘制调用。预览叠加沿用最近完成的分析结果，600 ms 后过期。

`scrfd_500m_kps.onnx` 是工作区提供的源权重。打包资产由 `tools/prepare_scrfd.py` 生成，修正动态尺寸声明，并用等价的整数索引实现两处最近邻缩放以避开 XNNPACK 的初始化崩溃。原有模型权重保留。用装有 `onnx` 的 Python 执行该脚本可重新生成资产。[ONNX Runtime 问题记录](https://github.com/microsoft/onnxruntime/issues/32298)

## 分数与 NMS 阈值调优

先筛选检测分数 `≥ t` 的候选，再跨检测头按分数降序做贪心 NMS。只有 `IoU > u` 才抑制；IoU 在未裁切的模型浮点坐标中按连续面积计算，不加 `1 px`。只对保留框解码五点并映射到相机坐标。

在标注图像上，用 `IoU ≥ 0.50` 做检测框与标注框的一对一匹配；这是评估阈值，不是 NMS 阈值。重复检测计入误检。以 `Fβ = (1 + β²)·TP / [(1 + β²)·TP + β²·FN + FP]` 排序：`β = 1` 平衡精确率与召回率，`β > 1` 更重视召回率。固定 NMS 阈值时，降低分数阈值只会把更多低分候选加入排序尾部，可一次 NMS 后用保留结果的前缀累计所有分数档。不应把 SCRFD 原始分数当作已校准概率。

用 [WIDER FACE](https://mmlab.ie.cuhk.edu.hk/projects/WIDERFace/index.html) 验证集中的 299 张图像做桌面 CPU 离线对照，按场景类别分为调参组 170 张、留出组 129 张。固定 640×640 模型输入，分数 `0.30–0.70`、NMS `0.25–0.65`，步长均为 `0.01`。忽略无效标注和模型输入中脸高不足 16 px 的标注；小脸指 16 至不足 32 px。留出组结果如下：

| 分数 / NMS | 精确率 | 召回率 | 小脸召回 | F1 |
| --- | ---: | ---: | ---: | ---: |
| 0.50 / 0.40（默认） | 92.2% | 80.6% | 73.2% | 0.8601 |
| 0.49 / 0.40（调参组 F1 最优） | 90.7% | 81.1% | 73.7% | 0.8564 |
| 0.50 / 0.34（留出组事后最优之一） | 92.4% | 80.6% | 73.2% | 0.8613 |
| 0.45 / 0.40（偏召回的试验档） | 85.3% | 84.1% | 76.8% | 0.8469 |
| 0.44 / 0.40（调参组按 3 倍漏检代价选出） | 84.6% | 84.6% | 77.8% | 0.8456 |

如果能给漏检和误检定相对代价，设 `r` 为一次漏检相当于几次误检，在调参组联合搜索使 `L(t,u) = r·FN(t,u) + FP(t,u)` 最小的组合，再在留出组验证。两档相比，若少漏但多误检，只有 `r × 减少的漏检数 > 增加的误检数`，换档才划算。留出组从默认档换到 `0.45 / 0.40`，少漏 14 张脸（其中 7 张是小脸），多 31 个误检，两档在 `r = 31/14 ≈ 2.21` 时打平；这不是全局最优的分界。若取 `r = 3`，调参组选择 `0.44 / 0.40`；留出组损失为 `3×63 + 63 = 252`，默认档为 `3×79 + 28 = 265`。

留出组按 F1 事后选出的 NMS 区间 `0.25–0.34` 较默认值只少 1 个误检，未多检出人脸。保留默认 `0.50 / 0.40`，不将离线最优当作产品最优。若产品更重视召回，用同一批标注的前摄视频对比默认档与 `0.44 / 0.40`，覆盖无脸、远距离小脸、低光和多人贴近场景，并记录误检、重复框、小脸召回、五点可用率和后处理 P95。
