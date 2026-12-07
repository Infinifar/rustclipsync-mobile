# 后台运行、Porter / Shizuku 与加密收件箱通知

Android 0.1.4 使用一个默认关闭的“后台运行”开关。它只决定离开应用后是否继续当前
会话；双向 / 仅发送 / 仅接收统一控制前后台方向，不再另设后台写入开关。
启用前确认普通接收可能覆盖剪贴板。旧版后台监听设置不会自动升级为更宽的授权，
升级后需重新开启；同步方向、过滤、语言保留，敏感策略从本版起持久保存。

| 方向 | 后台发送 | 后台接收 |
| --- | --- | --- |
| 双向 | 新内容需 Porter 或 Shizuku；已取得内容可续传 | 普通文本写入；敏感内容按策略处理 |
| 仅发送 | 同上 | 不接收，不产生新收件箱消息 |
| 仅接收 | 不读取、不推送；通过 core 清除旧上传候选 | 普通文本写入；敏感内容按策略处理 |

敏感处理三选一，与方向及运行时段独立：跳过已标记敏感消息、保存到加密收件箱、
直接写入剪贴板（不进收件箱）。普通消息不需要第二个写入开关。只有明确敏感标记有效，
不承诺自动识别未标记的密码、验证码或其他文本。规则过滤仍由 core 处理。

## 后台剪贴板来源

以无线调试或 ADB shell 模式启动 Porter 0.7.0-rc0 或以上版本，或 Shizuku 13 或以上版本，
然后在“设置 → 同步 → 后台剪贴板来源”点击“请求剪贴板来源授权”。Porter 使用原生
协议，无需兼容伴侣。SDK 与 shizuku-compat 固定为 0.9.0；两者都安装时 SDK 优先使用 Porter。
设置页分别显示当前管理器授权和剪贴板服务状态。拒绝后可在对应管理器中改授权；
来源不可用时仍可接收和续传已取得的内容。

仅在后台运行、会话已连接、方向包含发送且应用离开前台时绑定非 daemon UserService。
设备锁定或熄屏不读取；切仅接收、回前台、停止、关闭、超时和进程退出均撤销来源。
UserService 每秒检查一次本机剪贴板变化，只通过 oneway 回调发送无正文的唤醒信号；
该频率不保证捕获每一次快速复制。实际快照由 Rust 工作者请求并送回同一个 core Session。
后台 RPC 文本上限 256 KiB，超过时报告不可用，不截断发送；前台仍沿用 core 上限。

UserService 只有 snapshot/observe/destroy 三个方法，所有入口核对 Binder UID；
不运行任意命令、不持有账号、状态密钥、不联网、不落盘。Porter 和 Shizuku Binder Provider 按官方契约用
INTERACT_ACROSS_USERS_FULL 保护；普通应用不能通过该 Provider 获取接口。
隐藏 IClipboard 的反射仅在 shell UserService 进程内，按方法签名适配 API 31/新版 deviceId 参数，
无固定 transact 编号。当前仅支持 ADB shell UID 2000；root 模式明确提示改用 ADB，不将失败当作空剪贴板。
这是 AOSP 校验 UID 与调用包所有权的限制；不冒用身份或执行 su 命令。厂商兼容性仍需设备验证。

剪贴板 Binder RPC 在独立工作线程等待，1.5 秒后返回不可用，UI 不等待快照或线程退出。
接收写入仍经过可撤销的 MainThreadGate。每次读取前后核对授权及当前绑定，回调不持有
Activity/View；撤销后不向旧 UI 交付正文。平台只适配来源，不实现同步状态机。

## 调度与共享层

应用在有焦点的前台完成连接确认后，按后台运行设置启动 dataSync 前台服务。开机和进程重启
后，恢复连接等待用户打开应用。正在运行的前台服务可在同一 native 会话内恢复临时网络故障。
每个同步 tick 完成后等待 3 秒，剪贴板变化合并唤醒。连接失败的退避独立于同步 tick，发送与
确认事务继续使用 core 的重试规则。
共享 sync_background(PendingOnly/Privileged) 在同一串行执行线程调用 core 的
record_local / record_clear / flush / pull_background；必须先完成前台 check。
只读模式不访问剪贴板；特权读取失败保留已有事务，接收仍按 core 状态允许的条件继续。

会话只记住本地剪贴板的最近一次观察，避免把未变化快照重复作为新复制事件；成功 OS
接收/显式复制同样更新观察，避免晚到监听器形成回传。此内存记录随会话释放，不改变
RCS1，不生成新的协议去重或重试机制。前台显式“发送”仍允许用户重新发送相同文本。
上传 UUID、重试、取消、ack、过滤、apply journal、冲突与加密持久化全部由 core 负责。

## 收件箱通知

条件为：方向包含接收、选择加密收件箱、后台运行服务存活、通知及频道授权、收件箱
已有合格消息。只看到“后台运行”状态通知不等于收到敏感消息。收件箱页显示未满足条件、
实际保存策略、最近同步结果，以及接收过滤是否启用；可跳转同步设置或重新发布已有通知。
首次注册不重放旧消息，未标记或被规则拒绝的消息不进入收件箱。“直接写入”不会产生新
收件箱消息；旧收件箱项目保留但不随新策略自动显示通知。

默认星号与正文长度无关，按屏幕与字体估算约占卡片宽度 2/3；下方两个相邻的系统文本
操作为“显示/隐藏”和“复制”。显示/隐藏不请求关闭通知栏；复制走系统认证收起路径。
MyUI 最终交互由用户验收。显示仅读取当前项最多 2,000 字符；复制使用完整正文并保留
敏感标记。明文不进入 Intent、日志或状态事件，锁屏公开版本始终隐藏。

显式、不可变、私有服务 PendingIntent 携带当前 ID 和随机票据。新消息换票；熄屏、前台、
授权变化及关闭撤销预览；实际写入前复核票据、解锁和生命周期。重连可恢复磁盘中已有
收件项通知，划掉的卡片不每次轮询重发。拒绝通知不影响加密保存。

## 系统边界

Android 15+ dataSync 累计运行时限仍适用（每 24 小时 6 小时；回前台重置）。Doze、断网、厂商限制可能延迟服务，不承诺实时或无限常驻。
停止或超时立即撤销来源与 native 入口，再异步等待 core。划掉任务会保留系统允许的当前服务。
服务返回 START_NOT_STICKY。超时、进程退出、强行停止和设备重启后，已启用的连接在下次打开
应用并获得焦点后恢复。断开连接、清除凭据和不可重试的连接错误会关闭自动重连。暂停设置
在重开应用后仍生效。连接凭据独立加密保存。

iOS 前台发送新内容和接收均需手动操作，已持久化事务可在前台继续。系统弹窗等短暂失活时
暂停剪贴板访问，进入后台时释放会话。用户可在连接前选择返回前台时重连，凭据仅存在应用进程内。
本功能没有 Xcode 编译或 iOS 真机结论。

官方依据（实施时核对）：

- [Porter SDK 授权、UserService 和 Shizuku 兼容接入](https://porter.darken.eu/developers)。
- [Android 16 IClipboard 参数契约](https://android.googlesource.com/platform/frameworks/base/+/android-16.0.0_r1/core/java/android/content/IClipboard.aidl)。
- [ClipboardManager：读取需要输入焦点，setPrimaryClip 写入](https://developer.android.com/reference/android/content/ClipboardManager)。
- [Android 16 ClipboardService：OP_WRITE_CLIPBOARD 分支明确允许无焦点写入](https://android.googlesource.com/platform/frameworks/base/+/android-16.0.0_r1/services/core/java/com/android/server/clipboard/ClipboardService.java)。
- [复制与敏感标记](https://developer.android.com/develop/ui/views/touch-and-input/copy-paste)。
- [前台服务类型与 dataSync 权限](https://developer.android.com/develop/background-work/services/fgs/service-types)。
- [Android 15+ 前台服务超时及测试](https://developer.android.com/develop/background-work/services/fgs/timeout)。
- [Android 应用默认网络回调](https://developer.android.com/reference/android/net/ConnectivityManager#registerDefaultNetworkCallback(android.net.ConnectivityManager.NetworkCallback,%20android.os.Handler))。
- [POST_NOTIFICATIONS：拒绝授权不禁止启动 FGS，但不在通知栏展示](https://developer.android.com/develop/ui/compose/notifications/notification-permission)。
- [通知操作与直接 Activity PendingIntent](https://developer.android.com/develop/ui/compose/notifications/create-notification)。
- [原生操作在展开通知中显示](https://developer.android.com/reference/android/app/Notification.Builder#addAction(android.app.Notification.Action))。
- [显式分组与系统自动分组](https://developer.android.com/develop/ui/views/notifications/group)。
- [Apple 后台策略与有限运行时间](https://developer.apple.com/documentation/backgroundtasks/choosing-background-strategies-for-your-app)。
- [SwiftUI 场景生命周期](https://developer.apple.com/documentation/swiftui/scenephase) 与 [网络路径变更监视](https://developer.apple.com/documentation/network/nwpathmonitor)。

core 来源固定为 `1a8ec6b97cc925fcbbbf51f9b8c8e31f97f1ea4e`，在 core 仓库
`codex/mobile-background-inbox` 分支开发；未推送 core 的公共上游。mobile 包含该提交的完整
校验快照，干净克隆通过 Cargo source replacement 构建，不需要相邻仓库或取得该 Git 提交。
重新导出尚未公开的提交需使用包含该对象的 core 克隆；此步骤属于维护，不是构建前提。

Android 对没有本应用写入 origin 的本地文本使用系统 ClipDescription.timestamp 观察标记，
前台与后台来源一致；同一快照不会重记，用户再次复制相同文本仍可成为新事件。
此标记只用于平台事件观察，不改变 core 的消息 UUID 或协议。

### 前台恢复与待处理事务

Android 成功“保存并连接”一次后保留前台重连意愿。旧安装只保存过凭据时，需要重新确认一次。
只有临时网络错误触发 1 至 30 秒退避。默认网络恢复或窗口重新获得焦点可提前尝试。
方向修改先保存本地选择，等待服务端确认期间暂停自动收发。后台开关启用时，应用有焦点就能
自动接收。所有方向均可在有焦点时处理已保存的事务，新的前台发送仍使用发送按钮。

遇到旧上传冲突或超过重试期限时，后台同步与重试入口调用 core 的持久化安全跳过：
取消旧上传及当时排队项、保留系统剪贴板、跳过当时远端消息，继续处理后续新消息。
恢复后的复制来源先建立观察基线，避免把保留的旧剪贴板再次作为新上传。
普通网络失败仍保留事务；存储、身份和 epoch 错误不会被伪装成恢复成功。
“有待处理的事务”包含等待确认。前台独立调度待处理事务和接收，续传不会重新读取剪贴板。
