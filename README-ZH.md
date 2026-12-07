# RustClipSync Mobile

[English](README.md) | 简体中文

独立安卓剪贴板同步 App，采用 Kotlin / Jetpack Compose，并通过 Rust/UniFFI 复用
[rustclipsync-core](https://github.com/Infinifar/rustclipsync-core)。
Swift/SwiftUI iPhone/iPad 客户端仍在开发，本次只发布 Android APK。

[下载 Android 0.2.2](https://github.com/Infinifar/rustclipsync-mobile/releases/tag/v0.2.2)
· [发布说明](releases/0.2.2.md)
· [服务端](https://github.com/Infinifar/rustclipsync-server)
· [桌面客户端](https://github.com/Infinifar/rustclipsync-desktop)
· [Omaclipsync 插件](https://github.com/Infinifar/omaclipsync)

## 功能

- 双向、仅发送、仅接收，访问数据前向服务端上报方向并等待确认。
- **暂停／恢复同步**：停止两个方向、使在途剪贴板操作失效，保留方向、配对及加密收件箱。重开仍暂停；暂停上报失败也会阻断本地同步，恢复等待服务端确认。
- 连接成功后以独立 Android Keystore 密钥加密保存地址、账号和密码，重开恢复填写。
- 可选后台运行，启用后 App 前台也自动接收。后台读取其他 App 的新复制需要 **Porter 0.7.0-rc0+ 或 Shizuku 13+**（无线调试／ADB shell 模式）。两者都安装时优先用 Porter，原生 Porter 接入无需兼容伴侣。接收无需此授权。
- 已标记敏感文本三选一：跳过、加密收件箱、显式自动写入。收件箱通知默认隐藏正文，解锁后可显示／隐藏和复制。
- core 正则过滤、旧上传安全恢复、中英切换及系统／浅色／深色主题。使用 Omaclipsync S 图标和白／黑背景。

## 连接与使用

支持 **Android 12+、ARM64 与 x86_64**。使用 core **0.4.1**，需要 **3.0.0 或更新且支持协议 3 的服务端**。
服务器填写 HTTPS 部署根地址，不追加 `/api` 或 `/v1`，点击“保存并连接”。首次配对不重放旧消息。

在设置中选择方向及敏感策略。开启后台运行后自动接收：普通消息写入系统剪贴板，
敏感消息遵守所选策略。前台用发送按钮获取新的剪贴板内容；已保存的上传可以在应用有焦点时续传，
即使后台运行已关闭。暂停会阻断自动及手动收发，仍可明确复制
已有的敏感收件项。暂停通过 core 清理未发送候选，已经提交的请求无法撤回。

“保存并连接”成功并保存凭据后，进程退出、强行停止、设备重启或服务超时，都可在重新打开应用后恢复连接。
点击“断开连接”会关闭自动重连。重新打开应用时仍遵守暂停设置。旧版已保存凭据的用户需要再点一次
“保存并连接”。划掉最近任务会保留后台设置，系统允许时继续当前服务。

应用有焦点或 Android 同步服务正在运行时，临时连接故障会自动重试。系统报告网络恢复后，客户端会提前尝试。

同一手机只启用一个剪贴板同步客户端。使用独立 App 时，请关闭小企鹅输入法中单独的
RustClipSync 模块，避免两个客户端互相写入。

## 注意事项：同时使用其他剪贴板同步软件

**同一组设备只启用一套剪贴板同步通道。** 请关闭其他工具中重叠的剪贴板共享功能，例如联想超级互联 / Smart Connect、Windows 云剪贴板、手机互联、KDE Connect 或远程桌面剪贴板重定向；这些工具的其他功能可以继续使用。多台设备各运行一个 RustClipSync 客户端是正常用法，同一台设备应避免同时运行多个同步客户端。

其他工具转发文本时可能丢弃或替换 RustClipSync 的剪贴板来源标记。文本回到客户端后，可能被当作一次新的本地复制，生成新的消息 ID 并再次上传，形成跨设备循环，表现为持续接收、推送和通知。消息 ID 与游标去重无法阻止已经重新编号的复制事件；当前不能保证与其他同步工具同时使用时可靠防回环。

如出现循环，请先暂停受影响客户端的同步，关闭重叠的剪贴板共享通道，再逐台恢复，并用一条不含敏感信息的测试文本验证。请使用同步暂停／关闭开关；仅关闭窗口可能仍保留后台同步。

## 隐私与签名

不能可靠识别未标记的敏感信息。核对的 [Bitwarden 浏览器复制实现](https://github.com/bitwarden/clients/blob/main/apps/browser/src/platform/services/browser-clipboard.service.ts)使用普通文本接口，
未附加系统原生敏感标记；不使用密码格式猜测替代来源元数据。系统预览隐藏也不等于进入加密收件箱。

连接凭据与 core RCS1 状态分别加密存入不参与备份的私有文件。HTTPS 保护传输，
当前不提供端到端加密；不要公开凭据、设备令牌、状态密钥或剪贴板正文。

0.2.2 沿用正式签名，可从 0.2.1 直接覆盖升级。早期同包名临时调试 APK 的用户请先阅读
[迁移说明](releases/0.1.5.md)。证书与 CI 发布流程见 [SIGNING.md](SIGNING.md)。

## 开发与验证

[构建](docs/BUILD.md) · [架构](docs/ARCHITECTURE.md) · [绑定](docs/BINDINGS.md)
· [后台行为](docs/BACKGROUND.md) · [验证记录](docs/VALIDATION.md) · [实机验收](docs/ANDROID-REVIEW.md)

GitHub Actions 检查 Rust／FFI、协议 fixture、Android 编译、lint 及正式签名产物。
用户已实测现有后台模型；新增暂停功能由合成回归测试覆盖，实机行为仍需单独验收。
iOS 尚未通过 Xcode 编译或设备验证。

许可证：[MIT](LICENSE)。
