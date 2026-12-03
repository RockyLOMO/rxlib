# 基础传输模块 (org.rx.net.transport & org.rx.net.transport.core)

提供 Netty TCP/UDP 基础封装与共享传输内核（Transport Core），直接以原始 `ByteBuf` 为一等数据类型，不依赖 RPC、Fury、SOCKS5 或 DNS。

## 共享传输内核 (org.rx.net.transport.core)

- **`TransportConfig`**:
  可靠字节流客户端/服务端统一配置，包含内嵌 `TcpClientConfig`/`TcpServerConfig`、`securityMode`（统一 `SecurityMode.FAST` 默认 = `AES-128-GCM + HMAC-SHA256`，或 `NONE`；禁止 `NONE` 与 `enableEncryption=true` 组合）、`handshakeMode`（`TransportConfig` 字段默认 `CORE`；`HandshakeMode.parse(null)` 或空串得到 `LIGHTWEIGHT`，空配置字符串不能当成 Core 默认）、`maxBusinessInflateBytes`（业务 `zlib` 解压独立上限，默认 `4 MiB`，与 `EgressConfig.maxInflateBytes` 彻底解耦）、`enableAdaptiveUdp`（默认 `true`，复用 RSS `daily` 单端口自适应 UDP 加速；设为 `false` 时纯 TCP 且零 UDP Socket）、`udpBindPort`、`udpMtu`、`authSecret`、`enableEncryption`（握手后每会话独立 AES-128-GCM 认证加密）、`enableCompression`（业务级 `zlib 3` 流压缩，严格位于加密内层：先压缩后加密）、`egressConfig`（统一公共 `EgressCodec` 出口包装：`NONE` / `ZLIB_STORED` / `HTTP` / Server `AUTO`）、`handshakeTimeoutMillis`、`maxFrameBytes`。

- **`TransportServer` / `TransportClient` / `TransportSession`**:
  原始 `ByteBuf` 可靠有序字节流服务端、客户端与会话抽象：
  - 基于 `RXTC` **v2** 二进制握手（首字节 fail-fast 校验 `"RXTC"` 魔数）完成会话 ID、能力位（`FLAG_ADAPTIVE_UDP`、`FLAG_AUTH`、`FLAG_ENCRYPT`、`FLAG_COMPRESS`、`FLAG_RAW_STREAM`、`FLAG_UDP_HOP`、2-bit profile）、`serverUdpAliasPort` 与 MTU 协商，通过 `FRAME_READY` 屏障避免 TCP 粘包与加解密/`AdaptiveTcpHandler` 切入竞争。
  - 当配置非空 `authSecret` 时，握手期强制启用 `FLAG_AUTH` 双向 16 字节 HMAC-SHA256 认证（`Hello` 携带 `clientNonce + clientMac`，服务端通过有界 TTL `NonceReplayCache` 防御 `clientNonce` 重放；`HelloAck` 携带 `serverNonce + serverMac`），在创建会话或进入任何 Fury 反序列化前验证，不通过立即断开。
  - 启用 `enableEncryption`（要求非空 `authSecret`）时，握手成功后立即为每会话/每方向派生独立 AES-128-GCM 密钥并安装 `TransportAeadCodec`（与可选 `zlib` 压缩配合，业务压缩在内、AEAD 加密居中、`EgressCodec` 出口包装位于最外层）。
  - **虚拟载体支持（`LocalAddress` / `LocalChannel`）**：`TransportServer.startLocal(LocalAddress)`、`TransportClient.connectLocal(LocalAddress)` 与 `Remoting`（`RpcServerConfig.localCarrier` / `RpcClientConfig.localCarrier`）支持在零额外物理 Socket 下将 RRP RAW 中继逻辑流直接桥接为完整的端到端加密 Transport / RPC 会话，并支持 `requestDeferredAdaptive(...)` 延迟挂接外部已验证 UDP 路径。
  - `enableAdaptiveUdp = false` 时纯 TCP，不绑定、不创建任何 UDP Socket（`TransportServer.udpPort() == 0`）。
  - `enableAdaptiveUdp = true` 时在单端口上复用 RSS `daily`（`AdaptiveTcpHandler` + `AdaptiveUdpPort`，不启用端口跳跃与包复制），提供单一层的 FEC + TCP 可靠修复；支持动态 PMTU 探测与 `CHUNK` 收缩，以及通过 `attachVerifiedUdpPath(...)` 接入 `PeerUdpPuncher` 验证后的直连/打洞 UDP 路径。
  - 会话提供 `send(ByteBuf)` / `sendAsync(ByteBuf)`、`attr(...)`、`isEncrypted()`、`isAdaptiveUdpActive()`、`isUsingUdp()` 与清晰的所有权/释放语义。

- **`TransportCoreCarrier`（RSS↔RSS 私有增强 TCP 载体与 `LIGHTWEIGHT` 轻量握手）**:
  面向原生字节流协议（如 RSS 内部 SOCKS5 代理跳）的统一载体（已取代并删除 `RssHopAes`、`RssTcpCodecSelector`、`SocksAdaptiveHandshake`）：
  - 默认 `HandshakeMode.LIGHTWEIGHT`：纯 `plain` 非 AEAD 无压缩直走标准 SOCKS5 零 `RXTC`/零 `NonceReplayCache`/零 deadline 分配；非 AEAD `plain+zlib` 与 `daily`/`weak`/`game` 经 SOCKS5 私有方法 `0x8c` 将 35 B 客户端扩展与 43 B HMAC-SHA256 应答捎带在现有 RFC 1929 密码认证往返中（**零新增 RTT**，单段写出，重放零字节关闭），且首字节 `0x05` 与 Server `AUTO` 零歧义；受保护端口（`RSS_PSK_AES` / `SecurityMode.FAST`）或显式 `HandshakeMode.CORE` 执行单次认证 `RXTC` v2 AEAD 握手（单层 `TransportAeadCodec` + 惰性 `NonceReplayCache` 防重放，业务 `zlib 1..9` 严格在 AEAD 内层与 `AdaptiveTcpHandler` 之上，解压预算由独立 `maxBusinessInflateBytes` 控制）。
  - 支持全部 4 档 profile（`plain`/`daily`/`weak`/`game`）、`FLAG_UDP_HOP` 双端口跳跃（`serverUdpAliasPort`）、固定 `adaptiveUdpClient`、嵌套 `RssSocksCarrier`、有界 `PendingWriteQueue` 背压，以及面向 `Socks5ClientHandler` 与 `Socks5WarmupHandler` 一致的 route-generation 隔离 UDP 健康反馈。
  - `SocksProxyServer.coreReplayCache` 惰性分配，仅在收到首条 `RXTC` 或 `0x8c` 连接后创建。

- **`DatagramTransport` / `DatagramTransportConfig`**:
  原始 `ByteBuf` 无连接 UDP 传输组件，默认单端口绑定（`reusePortBindCount = 1`），支持直发/直收原始 datagram，也可通过 `installDatagramHandler(RssDatagramHandler)` 在 EventLoop 上同步挂载认证分片与 FEC 保护。

- **Transport Core v4（Native 0-RTT、Scheme B 多路复用、T05 数据报、C1–C5 自动载体与 Z5 调优）**:
  - **`TransportPipeline`**：统一收口有效 `TransportConfig`、认证 AEAD、业务压缩与 `EgressCodec` 的单一 pipeline 组装工厂（T04）。
  - **`NativeProtocol`（`"RXU4"`）与 `OpenClaimTable`**：支持冷 1-RTT、Warm Grant 0-RTT 与活会话热 `OPEN` 的统一多路复用线协议与安全原语；`SessionPacketAuth` / `UdpFirstProtocol.PacketAuth` 使用零分配 scratch buffer 执行 AEAD/HMAC；`OpenClaimTable` 保证 0-RTT/重试 `OPEN` 的目标连接原子去重。
  - **`MultiplexTransportSession` / `MultiplexStreamChannel` / `MultiplexSessionPool` / `MultiplexSessionConfig`**：Scheme B 共享 UDP-first 多路复用会话（独立 KCP 流 + 无 ARQ 原生 UDP 数据报流、同会话 4 阶段 `UDP -> TCP -> UDP` 切换屏障且先发 `PKT_SWITCH_COMMIT_ACK` 再经 TCP 回放、EventLoop 动态 one-shot deadline 调度零空闲唤醒、进展感知半关闭排空与 `awaitingPeerActivity` 下载黑洞探测）。
  - **`SharedSessionCongestionControl` & `UdpPacingScheduler`**：会话级共享 BDP delivery-rate pacing（含每 RTT 退避冷却、共享 EWMA SRTT、`256 KiB/s` 下限、单流 `2 MiB` inflight 预算唤醒、pacing 队列驻留上限 `<=40ms`）与有界 DRR 多流公平调度。
  - **`CoreDatagramCodec` / `CoreDatagramFragmenter` / `CoreDatagramWireAdapter`（T05）**：Core 层按收益 LZ4 压缩、预算受限认证分片/重组与统一 datagram 适配。
  - **`TransportCarrierManager` / `ManagedUdp2rawConfig` / `CarrierLease`（C1–C5）**：受管共享外部 `wangyu-/udp2raw` 载体管理器，硬编码强制 `--cipher-mode none`，经安全 `ShellCommand` argv + stdin-EOF 守护与 4 个载体租约 RPC 协同 512 端口（`20000-20511`）全局 hop 端口池。

## 基础 I/O 组件 (org.rx.net.transport)

- **`AbstractTcpReconnectClient` / `ClientDisconnectedException`**:
  通用断线重连基类与断连异常（`TransportClient` 继承自 `AbstractTcpReconnectClient`，通过 V5 精简的 `Tasks.dispatchCriticalFinalization` 保障重连与终结内部清理不阻塞时间轮；`TransportClient` 在重连成功握手后正确触发 `onReconnected`）。

- **`TcpClientConfig` / `TcpServerConfig`**:
  共享 TCP 客户端/服务端基础配置（供 `TransportConfig`、`TransportClient`、`TransportServer`、`Sockets`、RPC、RSS、RRP、Rendezvous 复用；V4 已移除仅服务于旧实现的 `codec` 字段，保留 `waitConnectMillis`、`heartbeatTimeout`、`capacity` 等有效配置）。

- **`CipherEncoder` / `CipherDecoder` / `CipherCodec` / `HandshakeMode`**:
  供 `Sockets`、SOCKS、Shadowsocks 与 Transport Core 使用的基础加解密与握手模式枚举。

- **`PingPacket` / `ErrorPacket`**:
  保留于 `FuryRemotingCodecFactory` 注册（类型 ID `3001`/`3002`），避免影响既有 Fury 类型编号。

- **`SftpClient`**:
  基于 SFTP 协议的文件传输客户端。

- **已退役删除（破坏性变更）**：
  - 2026-11-28：删除旧版对象/消息 `org.rx.net.transport.UdpClient`、`UdpClientConfig`、`UdpServerHandler`、`FuryUdpClientCodec`、`Hybrid*` 及 `org.rx.net.udp.UdpHolePunch*`。
  - 2026-11-29（V4 收口）：删除旧版私有消息 TCP/KCP 实现 `org.rx.net.transport.TcpClient`、`DefaultTcpClient`、`TcpServer`、`TcpServerEventArgs`、`TcpChannelCodec`、`KcpClient`、`KcpClientConfig` 及 `TcpClientConfig`/`TcpServerConfig` 的 `codec` 字段。私有可靠消息流统一使用 `org.rx.net.transport.core`（纯 TCP 零 UDP Socket 请使用 `TransportConfig.pureTcpClient(ep)` / `TransportConfig.pureTcpServer(port)` 并由业务显式管理 `ByteBuf` codec；标准原始 TCP/SOCKS/Shadowsocks/HTTP/SFTP 仍保留 Netty 原始通道能力，不套用私有 `RXTC` 握手）。注意：Transport Core 并非旧 TCP 对象协议的直接 wire-compatible 替换，若存在仓外外部消费方需先协同迁移对端。

## 适用场景
- 原始二进制协议/自定义字节流服务（直接使用 `TransportServer` / `TransportClient`，无需构造 RPC facade）。
- 独立 UDP 数据报通信（直接使用 `DatagramTransport`）。
- 作为 RPC、Nameserver 副本同步与 RSS 共用的可靠传输内核。
