import Foundation
import Network
import SwiftUI

@MainActor
final class SessionController: ObservableObject {
    @Published private(set) var busy = false
    @Published private(set) var connected = false
    @Published private(set) var resumeOnActive = false
    @Published private(set) var reconnectAllowed = false
    @Published private(set) var status: SessionStatus?
    @Published private(set) var message = "仅在前台手动同步"
    private var native: MobileSession?
    private var platform: IOSPlatform?
    private var epoch: UInt64 = 0
    private var retiring: Task<Void, Never>?
    private var scheduled: Task<Void, Never>?
    private var monitor: NWPathMonitor?
    private var active = false
    private var checked = false
    private var pendingBlocked = false
    private var connection: Connection?
    private var failures: UInt32 = 0
    private var reconnectAt: ContinuousClock.Instant?

    private struct Connection {
        let server: String
        let username: String
        let password: String
        var policy: SensitivePolicy
    }

    func configureResume(_ enabled: Bool) {
        resumeOnActive = enabled
        if !enabled {
            connection = nil
            if !checked { retire() }
        }
    }

    func sceneChanged(_ phase: ScenePhase) {
        switch phase {
        case .active:
            active = true
            platform?.setActive(true)
            startNetworkMonitor()
            wake()
        case .inactive:
            // System overlays may briefly deactivate a scene during an explicit paste request.
            active = false
            platform?.setActive(false)
            native?.clipboardChanged()
            cancelSchedule()
        case .background:
            active = false
            stopNetworkMonitor()
            retire()
            message = connection == nil ? "仅在前台手动同步" : "返回前台时重新连接"
        @unknown default:
            active = false
            stopNetworkMonitor()
            retire()
        }
    }

    func connect(server: String, username: String, password: String, policy: SensitivePolicy) {
        guard active, !busy, !connected else { return }
        connection = nil
        retire()
        openOrCheck(Connection(server: server, username: username, password: password, policy: policy), explicit: true)
    }

    private func openOrCheck(_ requested: Connection?, explicit: Bool) {
        guard active, !busy, explicit || reconnectAllowed else { return }
        let version = epoch
        busy = true
        Task {
            defer {
                if version == epoch { busy = false; schedule() }
            }
            do {
                let session: MobileSession
                if let existing = native {
                    session = existing
                } else {
                    guard let requested else { return }
                    await retiring?.value
                    guard version == epoch, active else { return }
                    let (store, key) = try await Task.detached { let state = try SecureState(); return (state, try state.key()) }.value
                    guard version == epoch, active else { return }
                    let adapter = IOSPlatform(state: store)
                    session = try MobileSession(config: MobileConfig(server: requested.server, username: requested.username,
                        password: requested.password, stateKey: key, sensitivePolicy: requested.policy), platform: adapter)
                    platform = adapter; native = session
                    adapter.setActive(true); adapter.observe(session)
                }
                try await session.check()
                let value = try await session.status()
                guard version == epoch else { return }
                if explicit && resumeOnActive { connection = requested }
                checked = true; reconnectAllowed = true
                pendingBlocked = false; failures = 0; reconnectAt = nil
                status = value; connected = true; message = "已连接"
            } catch {
                if version == epoch {
                    if !active, reconnectAllowed, error as? MobileError == .Clipboard {
                        message = safeError(error)
                    } else {
                        handle(error, connecting: true)
                    }
                }
            }
        }
    }

    func send() {
        pendingBlocked = false
        command { String(describing: try await $0.sendClipboard()) }
    }
    func receive() {
        pendingBlocked = false
        command { String(describing: try await $0.receive()) }
    }
    func retry() { command(pending: true) { String(describing: try await $0.retryPending()) } }
    func policy(_ policy: SensitivePolicy) {
        command {
            try await $0.updatePolicy(policy: policy)
            if self.native === $0 { self.connection?.policy = policy }
            return "敏感策略已更新"
        }
    }
    func copyInbox() { guard let id = status?.inbox?.id else { return }; command { try await $0.copyInbox(id: id); return "已显式复制敏感内容" } }
    func clearInbox() { guard let id = status?.inbox?.id else { return }; command { try await $0.clearInbox(id: id); return "收件箱已清空" } }
    private func command(pending: Bool = false, _ operation: @escaping (MobileSession) async throws -> String) {
        guard active, let session = native, connected, !busy else { return }
        cancelSchedule()
        let version = epoch; busy = true
        Task {
            defer {
                if version == epoch { busy = false; schedule(after: pending ? 3_000 : 0) }
            }
            do {
                let result = try await operation(session)
                let value = try await session.status()
                if version == epoch { message = result; status = value }
            } catch {
                if version == epoch {
                    let value = try? await session.status()
                    guard version == epoch else { return }
                    status = value
                    handle(error, pending: pending)
                }
            }
        }
    }

    private func schedule(after milliseconds: UInt64 = 0) {
        guard active, !busy, scheduled == nil else { return }
        let recovering = !connected && reconnectAllowed
        let pending = connected && status?.hasPending == true && !pendingBlocked
        guard recovering || pending else { return }
        let version = epoch
        let deadline = recovering ? reconnectAt : nil
        scheduled = Task { [weak self] in
            if let deadline { try? await Task.sleep(until: deadline, clock: .continuous) }
            else if milliseconds > 0 { try? await Task.sleep(nanoseconds: milliseconds * 1_000_000) }
            guard let self, !Task.isCancelled, version == self.epoch else { return }
            self.scheduled = nil
            if recovering { self.openOrCheck(self.connection, explicit: false) }
            else { self.retry() }
        }
    }

    private func cancelSchedule() { scheduled?.cancel(); scheduled = nil }

    private func wake() {
        reconnectAt = nil
        cancelSchedule()
        schedule()
    }

    private func startNetworkMonitor() {
        guard monitor == nil else { return }
        let monitor = NWPathMonitor()
        self.monitor = monitor
        monitor.pathUpdateHandler = { [weak self, weak monitor] path in
            guard path.status == .satisfied else { return }
            Task { @MainActor in
                guard let self, let monitor, self.monitor === monitor else { return }
                self.wake()
            }
        }
        monitor.start(queue: DispatchQueue(label: "io.github.infinifar.rustclipsync.network"))
    }

    private func stopNetworkMonitor() { monitor?.cancel(); monitor = nil }

    private func handle(_ error: Error, connecting: Bool = false, pending: Bool = false) {
        let mobile = error as? MobileError
        let terminal: [MobileError] = [.Storage, .Closed, .Internal, .Pairing, .Protocol, .ProtocolUnsupported]
        if mobile == .Network && reconnectAllowed {
            connected = false
            failures = min(failures + 1, 6)
            reconnectAt = ContinuousClock.now + .milliseconds(Int64(reconnectDelayMs(failures: failures)))
        } else if connecting || mobile.map(terminal.contains) == true {
            connection = nil
            retire()
        } else if pending {
            pendingBlocked = true
        }
        message = safeError(error)
    }

    func close() {
        connection = nil
        retire()
        message = "已断开连接"
    }

    private func retire() {
        epoch &+= 1
        cancelSchedule()
        platform?.revoke(); platform = nil
        let session = native; native = nil
        connected = false; busy = false; status = nil
        checked = false; reconnectAllowed = connection != nil
        pendingBlocked = false; failures = 0; reconnectAt = nil
        if let session {
            session.requestClose()
            let previous = retiring
            retiring = Task { await previous?.value; try? await session.shutdown() }
        }
    }
    private func safeError(_ error: Error) -> String {
        guard let error = error as? MobileError else { return "平台或安全存储不可用；请检查配置后重试" }
        switch error {
        case .Closed: return "会话已关闭"
        case .Busy: return "会话忙，请重试"
        case .InvalidInput: return "请检查 HTTPS 地址和配置"
        case .Storage: return "安全存储不可用，请重新连接"
        case .Clipboard: return "剪贴板不可用，请在前台允许粘贴后重试"
        case .Pairing: return "请检查账户、设备注册或服务器状态"
        case .Conflict: return "存在同步冲突；未覆盖远端内容"
        case .Expired: return "待发送内容已过期"
        case .Network: return "网络不可用"
        case .Protocol: return "服务器响应无效"
        case .ProtocolUnsupported: return "服务端协议不兼容，请使用支持协议 3 的服务端"
        case .Internal: return "会话异常，请重新连接"
        }
    }
}
