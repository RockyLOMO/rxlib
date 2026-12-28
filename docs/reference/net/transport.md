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
  - **通用可靠 Native v4 流入口（2026-12-26）**：`TransportConfig.reliableClient(ep)` / `TransportConfig.reliableServer(port)` 提供面向任意二进制消息的 UDP-first / TCP-fallback 多路可靠流（`RXU4`，服务端同号绑定 UDP+TCP，拒绝旧 `RXTC`、任意目标、datagram 与 0-RTT early data）。
    - **`NativeSessionAcceptor`**：从 `RssNativeHub` 提取的可复用服务端 `RXU4` 接入层，统一承载认证、nonce 防重放、3× 反放大、`OpenClaimTable`、父会话/逻辑流原子配额、`TCP_BIND` 粘包 `leftover` 保留与未确认会话 5s TTL 回收。
    - **`MultiplexSocketSnapshot` & `MultiplexCarrierAdapter`**：将 `MultiplexTransportSession` / `MultiplexSessionPool` 与 `SocksConfig` 解耦，提供通用的外层 UDP/TCP 载体回调（`prepareUdp` / `installTcp` / `carrierIdentityKey` / `outerUdpHeaderBytes` 单次扣减），保障冷建与热切一致走同一代理且取消/超时即回收迟到 lease。
    - **`ControlTimingPolicy.RPC_DEFAULT`**：独立于数据面 `10..30s` 判死阈值的控制流策略（冷 UDP 窗口 `min(600, B/3)` ms、活跃探测 250 ms、判死 750 ms 且至少 2 次未响应、单向 ACK 丢失重换握手代际、恢复探测 5s..30s、未确认会话 TTL 5s）。
    - **`FrameMemoryBudget` & `CoreFrameDecoder`**：每方向进程级无锁原子帧预算（默认 `16 MiB + 5 B`，含 4B 长度 + 1B 类型），防整数溢出校验 `1 <= bodyLen <= (long) maxFrameBytes + 1L`，发送前/收长度头后预占并在完成、失败或关闭时单次归还。
    - **`TransportClientFactory`**：统一 `TransportConfig.copy()` 快照（保留瞬态父池、载体适配器与预算句柄）、单截止建连取消与迟到销毁。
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

- **Transport Core v4（Native 0-RTT、Scheme B 多路复用、T05 数据报、C1–C5 自动载体与 R1–R5/长稳加固）**:
  - **握手后装配与收帧**。`TransportClient`、`TransportServer` 复用 `TransportPipeline.installSessionCodecs` 安装认证、压缩与帧解码器。`DefaultTransportSession.forwardLeftover` 从协商后的首个处理器转交余帧，`InboundHandler` 统一心跳、空包和 DATA 释放，回调要异步持有数据须另行 retain。服务端保留 READY 门槛，客户端保留重连代次。`TransportCoreCarrier.finishHandshake` 处理私有载体握手和锚点顺序。见 `TransportCoreTest`、`TransportCoreCarrierTest`、`NativeTransportSessionTest`。
  - **握手与逐包认证**。`wire/NativeProtocol` 的 RXU4 和 `OpenClaimTable` 支持首次握手、Grant 0-RTT、热 OPEN、重试去重和幂等应答。`path/UdpFirstProtocol.PacketAuth` 与 `wire/NativeProtocol.SessionPacketAuth` 分别保留 v3/v4 工厂和密钥派生，继承 `internal/SessionPacketEnvelope` 的封包、解包、临时缓冲与序号状态。`org.rx.codec.NativeCrypto` 统一为 `SessionPacketEnvelope`、`TransportAeadCodec`、`NativeProtocol`、`RssDatagramCipher`、`AesGcmByteBufCrypto` 与 `AESUtil` 提供 `AES/GCM/NoPadding` 与 `HmacSHA256` 工厂：在 Linux x86_64 上默认启用 `AmazonCorrettoCryptoProvider`（AWS-LC / BoringSSL 原生 AES-NI + PCLMULQDQ，按同引用 `SecretKeySpec` 复用本地 `EVP_CIPHER_CTX` 密钥扩展，不全局注册 `Security` provider），由 `RssLauncher.bootstrapRuntime()` 在绑定端口前预热完成自检，在不支持平台、加载/自检失败或显式设置 `-Dapp.net.nativeCrypto=false` 时透明回退至 JDK 默认 JCE。`SessionPacketEnvelope` 在堆内直接拼装/解析 22 B 头部 AAD 并在 AEAD 封包时合并头部与密文单次写出 Direct 缓冲，对 `hasArray()` 输入直通 `byte[]` 路径；v4 提供 `sealTagged` 与配合 4 B 预留空间的 `sealTaggedWithHeadroom`（由 `MultiplexTransportSession` 通过 `FecEngine.setWireHeadroom(4)` 启用，仅在具备 4 B 可写前缀的堆缓冲上就地写入 tag，其余回退 `txPlainScratch`）。每实例只在所属事件循环使用，TCP/UDP 各自维护代次与接收窗口，验证通过才记录序号。扩展协议时分别核对版本、窗口和容量语义。见 `NativeCryptoTest`、`Z1HardeningAndNativeWireTest`、`R4CongestionCopyAndZlibTest` 和 `TransportPathManagerTest`。
  - **`MultiplexTransportSession` / `MultiplexStreamChannel` / `MultiplexSessionPool` / `MultiplexSessionConfig`**：Scheme B 共享 UDP-first 多路复用会话（独立 KCP 流 + 无 ARQ 原生 UDP 数据报流、同会话 4 阶段 `UDP -> TCP -> UDP` 切换屏障且先发 `PKT_SWITCH_COMMIT_ACK` 再经 TCP 回放、EventLoop 批处理 `drain`/`flush` 与 O(1) 动态 one-shot deadline 调度零空闲唤醒、进展感知双向半关闭排空、`PKT_SESSION_CLOSE` + `RssNativeHub` 单定时惰性空闲会话/数据报流回收、`isDeadCarrier()` 与热 `OPEN` 超时僵尸驱逐、完整维度 `poolKey()` 隔离与按会话 SRTT/probe 预置新流初始 RTO）。
  - **多流公平与确认计量**。在 `org.rx.net.transport.core` 下，`internal/vendor/kcp/KcpCore.SendGate.onBacklogChanged` 只在 `waitSnd()` 跨零、门控交接或释放时通知。`multiplex/MultiplexTransportSession` 在所属 EventLoop 上维护活跃流数，供 DRR 和 `stream/SharedSessionCongestionControl` 共用。仅待发 ACK 的流不占份额，计算分母至少为 1。`KcpCore.input` 只向拥塞控制报告本次移出的段，累计 ACK 补洞时不重复计算已选择确认的段。见 `KcpCoreAndEngineTest` 和 `Z5WeakPerfAndDynamicDeadlineTest`。
  - **交付速率冷启动与峰值**。`multiplex/MultiplexTransportSession` 的 `SharedSessionCongestionControl` 和 `path/TransportPathManager` 的 `BdpPacingCongestionControl` 共用 `stream/DeliveryRateWindow` 与 `stream/PathCongestionSignals`。各自的 EventLoop 在一轮结束时调用 `recordRound`，按最近 8 个采纳样本的峰值估算字节速率；冷启动时单轮交付不足 4 MSS 的反向小流量不能初始化模型；已有峰值后，受应用限制的样本达到或超过峰值时仍可入窗，非受限样本正常滚动；仅在真实重传溢出拥塞（`isLossCongested`）且当前发送预算不低于 `1 MiB/s` 时才通过 `capPeakOnCongestion` 收敛虚高历史峰值；高于 `2 MiB/s` 的巡航阶段不再因单轮 `+25%` 突增重新切回 `2.0x` Startup（且 Startup 综合增益受 `2.4x` 上限约束），避免在瓶颈路由上反复制造锯齿丢包。`PathCongestionSignals` 统一维护 2 槽近窗最小 RTT（10 s 正常刷新，排队膨胀期单窗向上平滑步进不超过 `+25%` 防 BDP 虚胖，重传拥塞期间最长保持 30 s）及双桶 KCP 重传率统计，结合 SRTT 队列抬升与连续双轮高重传识别浅队列/CPU 溢出与 Karn 掩蔽超时风暴而不误伤随机丢包链路。边界和排队回归见 `R4CongestionCopyAndZlibTest` 与 `R4PacingAndBdpWindowTest`。
  - **重传与降速**。`internal/vendor/kcp/KcpCore.input` 只用新确认的显式 ACK 推断缺口，UNA 仍计入交付量。发送门放行后，快重传和超时重传都清空该段的旧缺口计数。全扫描已到首个未发送段时，`KcpCore.flush` 保留已发前缀的重算结果。`stream/KcpEngine.inputWire` 只在确认有进展时驱动数据刷新，重复 ACK 不推迟受阻重传的定时器。控制确认可独立发出。`stream/SendBudget.wireOverheadMultiplier` 将 `bulk/delivered` 相对结构性 `wire/bulk` 倍率限制在 `1.30x` 以内，避免接收端溢出重传反向放大发送预算；`SharedSessionCongestionControl` 采用平衡 `PROBE_GAINS`（`{1.35, 0.92, 1.08, 1.05, 1.02, 1.00}`）并在 `>= 2 MiB/s` 的 `PROBE_BW` 巡航阶段将综合倍率封顶在 `2.15x` 以避免极端过冲；拥塞退避统一使用 `SendBudget.structuralWireOverheadMultiplier()` 和 `backoffRateBytesPerSec`，正常 ACK 仍可升速。验证见 `KcpCoreAndEngineTest`、`R4CongestionCopyAndZlibTest` 与 `R4PacingAndBdpWindowTest`。
  - **发送预留和背压**。`path/UdpPacingScheduler.tryReserveReliable` 和 `submit` 将可靠数据字节限制在 `computeDwellCapBytes()` 内并为校验包保留独立缓冲带（`parityHeadroomBytes()` = 4..16 KiB），既防止刚编码入队的校验包立即被下一条可靠包驱逐，又向流通道 `FecEngine.setParityAcceptGate` 暴露 `canAcceptParity` 预检，在调度器满载前直接降档或跳过 RS 矩阵乘法与 AEAD 封包以节省 1-vCPU 开销；按缺口回收与未用预留归还语义不变。`MultiplexTransportSession.createSessionSendBudget` 的 WEAK 初始值为 4 MiB/s、15 ms、上限 64 KiB（保障 1-vCPU 调度与 `sendmmsg` 批量写出）。`org.rx.net.udp.UdpFinalEgressGuardHandler` 在 `handlerAdded` 缓存通道属性槽位并对已解析目标的 `voidPromise` 写出在 `write()`..`flush()` 间合并计数回收，免去逐包 `DefaultChannelPromise` 与监听器分配。`AdaptiveZlibEncoder` 对连续不可压缩复探采用指数退避（`512 KiB -> 2 MiB -> 8 MiB -> 32 MiB`，遇可压缩流立即复位 `512 KiB`）。保留共享 BDP pacing、自适应 RS 与纯重传绕过 FEC。测试见 `R1AdmissionAndColdStartTest`、`R2EventLoopBatchingTest`、`R3FecKcpOptimizationTest`、`R4CongestionCopyAndZlibTest` 与 `NetworkFlowControlTest`。
  - **游戏小包和限速**。`path/UdpPacingScheduler` 由 `TransportPathManager`、`MultiplexTransportSession` 共用。`drainLane` 按控制、交互、批量顺序出队。首份交互包通过 `stream/SendBudget.millisUntilBytesAvailable` 可预支至多一个路径 MTU，受现有突发上限约束，扣在普通额度。受阻的交互副本和校验包可丢弃并计数，避免挡住后续首份。快速发送、排队和定时唤醒共用 `interactiveDelay`。见 `R4PacingAndBdpWindowTest`、`R1AdmissionAndColdStartTest`。
  - **Reed–Solomon 分片编码与恢复**。`fec/FecGroupEncoder.flushParity` 和 `fec/FecGroupDecoder` 复用 `internal/vendor/rs/ReedSolomon`。`Galois` 用原有生成器初始化查表数据。`InputOutputByteTableCodingLoop` 对 2/3 校验行采用输入对在外、多输出在内（`code2Rows`/`code3Rows`）以减半/减三 L1 输入加载，并对单行 `0`/`1` 系数短路走自动向量化异或，首对直接覆写省去 `Arrays.fill`。`ReedSolomonFecEngine.adaptWeakRedundancy` 在具备 KCP ARQ 兜底的可靠流通道针对低丢包区间（`<2%` 为 `20:1`/`20:2`，`<4.5%` 为 `20:2`/`20:3`）约束偶发突发至多上浮一档，避免低丢包链路被孤立突发推至 `20:4..20:10`，同时保持 `>=4.5%` 高丢包链路原恢复力、无损旁路、`5%/19%/32%` 既有档位及正常 UDP 数据报通道不变；流通道编码前还会经 `FecEngine.setParityAcceptGate` 预检调度器余量。接收组按分片引用判断是否到达，长度取自数据头或校验片长度，恢复时才需要局部标记。分片池归还须遵守预算及代次边界。见 `R3FecKcpOptimizationTest`、`ReedSolomonAndFecEngineTest` 与 `BdpPacingAndProfileTuningTest`。
  - **外置载体租约**。`carrier/TransportCarrierManager.launchSpec` 共用客户端建连、重启和服务端启动参数装配，租约上限与所有者检查仍按原有调用点执行。测试见 `R5StabilitySecurityAndCarrierTest`。
  - **KCP 控制帧和数据帧**。在 `internal/vendor/kcp/KcpCore.flushPacket` 的回调内，通过 `isLastOutputControlOnly`、`isLastOutputRetransmitOnly` 区分纯控制、纯重传与含新数据的包。按每个 MTU 分包记录，嵌套输出返回时恢复上层分类。`path/TransportPathManager` 与 `multiplex/MultiplexTransportSession` 直接读回调分类，无需重读包头。控制帧跳过纠错分组。
  - **KCP 发送预留与零拷贝收发**。两条流路径通过 `fec/FecEngine.setWireHeadroom`（v4 为 4 B）与 `stream/KcpEngine.setWireHeadroom` 预留 `fec/FecEngine.kcpHeadroomBytes()`。仅 `encodeKcp` 授权使用前缀。`KcpCore.allocPacketBuf` 与 `FecGroupEncoder.allocWire` 共用单事件循环可复用堆缓冲 `internal/ReusableHeapScratch`（同步消费完立即零分配归还，外泄 retain 时自动分配新缓冲不别名），既消除逐包 `PoolArena`/`LongAdder` 分配开销，又因 `hasArray()==true` 激活 `SessionPacketEnvelope.sealTaggedWithHeadroom` 的 4 B 前缀就地写 tag 零拷贝 AEAD 路径；`KcpSegment` 缓存原始 `int dataLen` 避免扫表时多态虚调用。`ReedSolomonFecEngine` 的原包和旁路包在可写连续缓冲前置 10 B 头，向下游转移独立引用，调用方仍需释放原包且不能再改写共享内容。空间不足或只读时回退复制。普通 `encode` 保留借用语义，其他引擎默认零预留。`KcpEngine` 发送路径通过 `KcpCore.sendFramed` 直接写入 3 B/11 B 帧头并对不可变 `StreamResumeBuffer` 块中的整 MSS 分片使用 `retainedSlice`（省去临时拼装帧分配与拷贝）；接收路径由 `KcpCore.inputOwned` 对紧凑单段包直接 `retainedSlice`，`StreamResumeBuffer.acceptInbound` 直接返回 `retainedSlice`，`StreamFrameCodec.Decoder` 在残留累积缓冲 `refCnt > 1` 时写时复制避免破坏下游持有切片。覆盖见 `R3FecKcpOptimizationTest` 与 `KcpCoreAndEngineTest`。
  - **RTT 采样**。严格模式下，`KcpCore.input` 先应用 Karn 过滤，`updateAck` 将同一实例中接收时刻和回显时间戳均相同的连续有效观测合并为一次采样，跨 ACK 数据报也生效。任一时刻变化即重新采样。非严格模式仍逐 ACK 采样，逐段确认、UNA 和快速重传证据保持原语义。分包、时钟回绕、真实尾丢与延迟反馈回归见 `KcpCoreAndEngineTest`。
  - **弱网 ACK 冗余**。`multiplex/MultiplexTransportSession.onStreamKcpWireOutput` 在 WEAK 流出现丢包或重复迹象、KCP 控制包不超过 512 B 且原件被接受后，才尝试另用独立序号封装副本。`path/UdpPacingScheduler.canSendControlCopy` 与 `submit` 共用准入检查。UDP 必须活跃可写，控制队列须为空，`stream/SendBudget.hasControlTokens` 须覆盖含封装头和认证标签的全部字节。`CONTROL_COPY` 只能立即发送，条件变化时释放，不能挤出已排队的原件。原件仍可在余额为正时借用额度或按原规则排队。验证见 `Z5WeakPerfAndDynamicDeadlineTest.weakAckCopiesUseOnlyImmediatelyAvailableControlCapacity`。
  - **诊断**。`path/TransportPathManager` 和 `MultiplexTransportSession` 在关闭时共用 `stream/KcpEngine.recordDiagnostics`（本代 UDP 的初传、快速重传、超时重传及唯一确认载荷字节）和 `UdpPacingScheduler.recordDiagnostics`（已接受的封装包字节、队列、驻留）。多路复用流还在重建 KCP 前导出旧代计数，释放时导出 `rx.core.fec.*`。创建调度器时启用 `DiagnosticMetrics` 才累计 `rx.core.udp.burst.ms`，桶 0 至 4 对应非空调度毫秒的字节上界 8、16、32、64 KiB 和更高。该值不含外置载体和 IP 头，不能直接当作链路线流量。
  - **`CoreDatagramCodec` / `CoreDatagramFragmenter` / `CoreDatagramWireAdapter`（T05）**：Core 层按收益 LZ4 压缩、预算受限认证分片/重组与统一 datagram 适配。
  - **Native MTU 协商**。首个 OPEN 在 SESSION_ACK 前构建编解码器。若服务端调低 MTU，`MultiplexTransportSession.completeClientSessionAck` 在触发首写前复用与热 OPEN 相同的 `configureFecPayloadLimit`，同步 KCP、FEC 和数据报分片上限。只调整最终出口守卫会把超长首段及其重传全部丢弃。`Z5WeakPerfAndDynamicDeadlineTest.u00a_nativeV4FullRangeUdpHopPerformsMultipleLiveSwitchesWithoutDrops` 覆盖 1300 → 1200 B 及跨端口回显。
  - **`TransportCarrierManager` / `ManagedUdp2rawConfig` / `CarrierLease`（C1–C5）**：受管共享外部 `wangyu-/udp2raw` 载体管理器，硬编码强制 `--cipher-mode none`、密钥通过 `0600` 临时文件传递（绝不入 argv/日志）、按实例代际与密钥指纹隔离复用、租约拥有者校验与单调半 TTL 续租（`ClientCarrierHandle.adoptLeaseId()`）、经安全 `ShellCommand` argv + POSIX stdin-EOF 守护与 shutdown hook 清理，并按需启停 512 端口（`20000-20511`）全局 hop 端口池（合并 `ip_local_reserved_ports` 与属主/代际隔离 `nftables` 表）。
  - **Linux 内存压力与半关闭 Epoll 稳定性**：`ResourceWatchman` 在 Linux 读取 `/proc/meminfo` `MemAvailable:`（避免健康页缓存误报 `CRITICAL` 导致连接池缩容饿死）；`Sockets.enableAutoRead`/`disableAutoRead` 校验通道活跃与半关闭输入状态以规避 Netty 4.2 Epoll `epoll_ctl ENOENT`。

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
