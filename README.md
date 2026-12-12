# Notebook Android

项目迁移、架构约束、自动保存/提醒说明、完整使用场景审计和 AI 接手步骤见 [`AI_HANDOFF.md`](AI_HANDOFF.md)。后续开发应先阅读该文档。

这是 Notebook 的独立 Android 项目，界面参考实现与验收说明见 [`docs/UI_REFERENCE_IMPLEMENTATION.md`](docs/UI_REFERENCE_IMPLEMENTATION.md)。应用离线优先，本地使用 Room 保存数据。**坚果云 WebDAV 是唯一推荐的正式同步方式**；SSH/SFTP Markdown v3 和 Notebook Next HTTP API 仅为已有部署的数据迁移兼容，不用于新的长期同步配置。

## 从电脑重新同步

适用于稳定版 WebDAV v4.1。若手机上有不希望上传的内容，请先离线打开应用，再进入“同步设置 → 从电脑重新同步”。已配置的当前库会先暂停同步，等待正在运行的同步结束。另一个安装包和其他设备的同步需要单独暂停。

1. 电脑备份后在“设置 → 同步与连接”完成同步，点“生成手机重同步码”。普通配置码会合并两端数据。请勿分享二维码，它包含连接凭据。
2. 手机扫码，核对目录和数量，恢复网络后点“下载并核对”。超过 30 分钟请重新生成。手机先在独立库下载并核对内容与附件，需要额外存储空间。
3. 成功后新库正常双向同步。旧库留在本应用内，点“查看原手机库”找回未上传内容，再点“返回当前笔记库”。取消或核对失败时原库仍在，已暂停的同步保持暂停。要放弃重同步并允许旧库重新上传，点“恢复原连接并允许上传”。

调试包与正式包的数据独立。不要为解决安装或核对失败而卸载旧应用或清空数据。桌面和手机仍需各自备份。

旧 SSH/SFTP Markdown v3 仓库的交换文件包括：

- `library.json`：文件夹和标签
- `notes/index.json`：笔记版本索引与删除记录
- `notes/<UUID>.json.gz`：GFM Markdown 正文、哈希引用历史和页面元数据
- `objects/<前两位>/<SHA-256>`：图片、音频和附件的内容寻址资源
- `notes/assets_manifest.json`：资源索引和校验信息

读取端仍兼容旧版 UUID JSON 与 `attachments/`，但新写入只使用紧凑的 v3 格式。

## 已实现

- 笔记和 Todo 的新建、编辑、完成、重要标记、搜索、软删除/回收站
- 文件夹、标签和 macOS 数据模型的本地存储
- 一次性、每日、每周、每月本地通知，权限状态提示、重启恢复及点击直达项目
- 防抖自动保存、手动保存反馈、后台/返回强制刷新与崩溃草稿恢复
- 坚果云 WebDAV 正式同步，以及 SSH 旧配置的加密保存与迁移兼容
- macOS Swift `JSONEncoder` 日期（2001 reference date）兼容
- `library.json`、gzip 笔记、内容寻址资源和哈希历史的旧 SFTP 仓库读取/迁移兼容
- 本地脏数据、远端版本检测及冲突标记
- 图片、音频、文件附件的上传、下载、预览和系统打开
- 原生语音录制和 Todo 步骤
- 文件夹/标签管理、冲突解决、回收站恢复与彻底删除
- 手机笔记／笔记库双标签、卡片、多选与彩色库封面；Pad 常驻三栏布局
- 阅读／编辑切换、Markdown 格式工具、撤销重做、标签与目录、可编辑全屏表格
- Markdown、TXT、Word、PDF 与四套图片模板导出；分组设置、深色主题及容器转场
- 远端索引互斥锁、删除墓碑、后台同步与开机提醒恢复
- Notebook Next 游标同步、幂等 outbox、乐观冲突、附件二进制往返，以及网页 TipTap JSON 与 Android Markdown 的转换
- Notebook Next 服务地址、工作区 ID 和 Token 的加密保存

## 构建

环境已配置为 OpenJDK 17、Android SDK 35、Build Tools 35 和 Gradle Wrapper 8.9。用 Android Studio 直接打开本目录，或执行：

```bash
./gradlew assembleDebug
```

已在本机真实执行并通过 `assembleDebug`，调试 APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。

仓库可独立克隆、构建和测试，不依赖桌面端 Notebook 或 Xcode 工程。

## 同步设置

在 Android「设置 → 同步设置 → 连接配置」中配置坚果云 WebDAV：填写坚果云 WebDAV 地址、用户名、应用密码和远程目录。坚果云应用密码需要在网页版“安全选项”生成。私密文件夹默认只保留在本机；配置“隐私同步密钥”后，私密笔记本、正文、附件、历史与关系会通过 PBKDF2-SHA256 + AES-256-GCM 端到端加密同步到 WebDAV（两端必须使用相同密钥，且将原本公开同步过的笔记移入私密库时会自动撤回远端明文状态）。密钥错误或密文损坏会停止导入对应加密记录并保留同步位置。新设备和日常同步均应使用这一方式。

如果已有 SSH/SFTP Markdown v3 仓库，可在「设置 → 同步设置 → 旧仓库迁移」中打开 SSH 配置，完成旧数据核对、导入和迁移后立即切回坚果云 WebDAV。旧配置不会被自动删除，但不再推荐持续同步。Android 仍会校验 SSH SHA-256 主机指纹；如需核对旧服务器，可在可信电脑上执行：

```bash
ssh-keyscan -p 22 your-server.example | ssh-keygen -lf - -E sha256
```

WebDAV 目录使用 Android 原生 XML 解析器读取；解析失败会明确报错，避免将异常响应误判为空仓库并反复全量上传。同步会显示当前阶段和上传进度。兼容桌面旧数据迁移产生的 `legacy-asset:页面:附件` 与 `:sidecar:序号` 附属文件 ID，并保留路径校验。待上传附件的本地绝对路径失效时，WebDAV 会先检查应用附件目录，再按 SHA-256 从云端恢复已有对象，校验成功才继续提交。若单个附件在本机和云端都无法恢复（或恢复对象校验失败），推送会隔离跳过该异常项并保留在待同步队列中提示用户，同批次其余正常笔记与附件仍会按实体依赖顺序正常上传提交；恢复原附件后可重试，且此类缺失文件错误不会触发后台死循环连续重试。

首次同步会等待关联记录的笔记落库，再恢复阅读位置、附件、待办步骤、标签和链接，支持同一日志或不同设备日志中关联记录先于笔记出现。正文先于页面信息到达时也会保留并恢复。确实缺少对应笔记的记录不会被跳过或推进同步位置；已经确认删除的笔记不会因旧关联记录而被重新创建。

同步正文优先读取并原样保存 schema v3 的 Markdown，包括表格、资源引用和末尾换行；旧 TipTap 文档继续兼容。Android 编辑后也会发布 Markdown，避免再次把新格式正文变成空的旧投影。重复拉取时按实际正文和已接受的页面信息核对内容对象引用，不把相同内容的重放误判为冲突。与其他笔记无关的历史冲突不会阻止首次导入关联记录所需的远端笔记，其来源日志的同步位置仍停留在冲突之前。

Notebook Next HTTP API 同样只保留给已有服务部署的迁移兼容。正式 Android 构建要求 HTTPS，通过 ADB 验证的 debug 构建才允许 `http://127.0.0.1`。

## 界面设计

手机采用系统笔记参考的灰白背景、橙色强调、白色圆角卡片和悬浮胶囊。首页在“笔记／笔记库”之间切换，阅读优先，编辑正文直接显示格式、图片、表格和代码块，底部工具在输入法与格式面板之间切换。原有分类、待办、私密库、标签、历史与同步继续可达。

Pad 宽度达到 840 dp 后使用“常驻侧栏 + 摘要列表 + 编辑器”三栏；手机使用全屏文档容器转场。最新模拟器验收范围和界面证据见 [`docs/UI_REFERENCE_IMPLEMENTATION.md`](docs/UI_REFERENCE_IMPLEMENTATION.md)。

## 验证

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
./gradlew connectedDebugAndroidTest
```

当前测试覆盖协议日期、索引墓碑合并、OpenSSH 指纹、块文档与富文本往返、Room 持久化/级联删除/并发同步确认、Notebook Next HTTP 契约，以及设备环境下的新建、编辑、保存和 WebDAV XML 安全解析。仅 JVM 测试不能覆盖 Android 平台 XML、生命周期和进程行为；这些变化必须补跑对应的 connected tests。

Notebook Next 真机往返测试要求本机 8787 端口运行隔离服务并执行 `adb reverse tcp:8787 tcp:8787`，随后运行：

```bash
./gradlew connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.github.notebook.android.ApiSyncDeviceTest
```

真实 SFTP 往返测试可使用隔离服务器运行：

```bash
python3 -m pip install -r scripts/requirements-test.txt
python3 scripts/test_sftp_server.py --root /tmp/notebook-sftp-root --port 2222
# 把服务器启动时输出的 SHA256:... 传给设备测试
./gradlew connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.sftpFingerprint=SHA256:...
```

该测试会从模拟器完成密码认证、主机指纹校验、笔记和音频附件上传、索引/manifest 原子提交、删除本地数据及服务器回拉恢复。

## GitHub Release 与应用升级

应用默认从公开仓库 `thunder951413/notebook_android` 的 `android-v*` GitHub Release 检查更新，GitHub Actions 发布时会自动把当前仓库地址编入 APK。启动时发现比当前 `versionName` 更新的正式版本，会提示下载；APK 下载完成后校验 Release 中的 SHA-256 文件，再交给 Android 系统安装程序升级。Android 首次侧载升级时需要用户允许本应用“安装未知应用”，系统始终会要求最终安装确认。

更新仓库必须公开，因为 Android 应用不会内置具有私有仓库访问权的 GitHub Token。如果源码仓库保持私有，请把 Release 发布到单独的公开仓库，并通过 `-PgithubRepository=owner/public-release-repository` 指定更新源。

发布工作流位于 `.github/workflows/release-android.yml`。仓库需要配置以下 GitHub Actions Secrets：

- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

`ANDROID_KEYSTORE_BASE64` 可用以下命令生成：

```bash
base64 < release.jks | tr -d '\n'
```

推送版本标签即可构建并发布签名 APK 和校验文件：

```bash
git tag android-v0.3.0
git push origin android-v0.3.0
```

正式签名证书必须永久保管；丢失或更换证书后，已安装用户无法直接覆盖升级。更新源可在构建时通过 `-PgithubRepository=owner/repository` 覆盖。

## 后续增强

- GFM Markdown 表格支持阅读渲染与全屏交互式表格编辑器（行列增删与单元格编辑），并在桌面与 Android 同步往返中无损保留。
- 页面/块/连续块组双链、动态内容嵌入、反向链接、本地引用索引与 v3 历史预览/恢复已经具备 Android 界面，并与 Electron 共用规范 Markdown 语法。私密文件夹、离线导入导出和 AI 配置仍需继续完善 Android 界面。
- 私密文件夹在本地通过设备锁进行访问控制：本地 Room 数据库和附件存储在 Android 应用私有沙盒目录中，依赖 Android 系统级存储加密与设备锁保护（本地数据库文件本身未做独立 SQLCipher 二次加密）。未配置 WebDAV“隐私同步密钥”时，私密笔记及其附件仅保留在本机，卸载应用、清除数据或设备丢失后无法从云端恢复；配置相同的“隐私同步密钥”后，私密内容会以 AES-256-GCM 密文同步至坚果云 WebDAV，支持跨端加密恢复。
- 发布前应在隔离的坚果云 WebDAV 目录完成桌面 → Android → 桌面的附件、冲突、取消/重试以及私密笔记（未配密钥本地保留／已配密钥加密同步与明文撤回）演练，并配置正式签名。若仍需兼容旧 SSH 仓库，另行执行一次迁移回归，但不把它作为正式同步验收。

建议先用一个测试用远程目录联调，确认 macOS 往返不会改变原始笔记后，再连接正式数据目录。

## 问题诊断

日志默认只保存在手机本地，自动轮转，合计最多约 2 MiB。可在「设置 → 关于 Notebook」中导出并分享；Debug 包可通过 adb 提取。具体字段、容量与命令见 [DIAGNOSTICS.md](DIAGNOSTICS.md)。
