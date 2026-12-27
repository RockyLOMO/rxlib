# 代理与穿透模块 (org.rx.net.socks)

此模块提供全面的 SOCKS5、Shadowsocks 以及基于 Rx 自定义的 RRP 代理与中继服务协议支持。包含代理的服务端和客户端，并实现了高级别特性的 UDP 转发与穿透能力。

## 核心类介绍

- **`SocksProxyServer`**:
  完整的 SOCKS5 代理服务器。它不仅支持标准的 TCP 代理，还完美兼容 Full Clone NAT 下的 UDP 代理机制。通过对接各类处理器（如 `Socks5WarmupHandler`，`SocksUdpRelayHandler`），支持动态上游切换。

- **`Socks5Client`**:
  代理客户端实现。专门优化了 SOCKS5 UDP 的连接建立流程（实现了 `Socks5UdpSession` 池化机制），消除了反复握手建立 UDP 会话的性能开销。

- **`ShadowsocksServer` / `SSUdpProxyHandler` / `SSTcpProxyHandler`**:
  实现了 Shadowsocks 兼容协议的服务端，支持多种加密密码学配置。

- **`RrpServer` / `RrpClient`**:
  “Rx Remoting Proxy” 的实现，专为长连接或混合连接的远程反向代理、内网穿透设计的服务端与客户端套件。

- **`Udp2rawHandler` / `Udp2rawUpstream`**:
  自有 UDP 帧隧道。帧是定长头的 datagram，不是字节流，也不替换 `SocksUdpRelayHandler`。能力协商只有压缩和冗余，没有 FEC。

- **`UdpCompressCodec` / `UdpRedundantEncoder`**:
  代理链路上的 UDP 压缩和多倍发包。`UdpRedundantConfig.multiplier` 默认 1，`adaptive` 默认关闭。

- **`DailyUdpWire` / `UdpDailyFec`**:
  RSS `daily` 配置使用的跳跃端口和自适应 XOR FEC，与上面的 RDNT、`UdpResilience` 管线分开。传输字段见 [RSS 传输配置](../../rss-transport.md)。

---

## SOCKS5 代理模块详细说明

### SocksProxyServer
标准 SOCKS5 协议服务器实现，支持 TCP CONNECT 和 UDP ASSOCIATE。

| 特性 | 说明 |
|------|------|
| **内存通道模式** | 支持 `LocalServerChannel` 内存通信，用于同一 JVM 内组件间零拷贝代理 |
| **灵活路由委托** | `onTcpRoute` / `onUdpRoute` 委托允许运行时动态决定上游（直接连接/转发到另一个代理） |
| **加密路由切换** | `cipherRouter` 谓词可针对特定目标（如 DNS 端口 53、HTTP 80）启用加密 |
| **UDP Relay 管理** | 内置 `udpRelayRegistry` 管理 UDP 中继通道，支持 `resetUdpRelay` / `claimUdpRelay` 状态清理 |
| **流量整形** | 可选 `ProxyManageHandler` 进行连接级流量统计和限速 |

**协议流水线：**
```
[Socks5InitialRequestDecoder] → [Socks5InitialRequestHandler]
    → [Socks5PasswordAuthRequestDecoder] (可选认证)
    → [Socks5CommandRequestDecoder] → [Socks5CommandRequestHandler]
```

### 普通 UDP 出口与首包

- Shadowsocks 增强 UDP 经 `SSUdpProxyHandler`、`upstream/SocksUdpUpstream.initUdpFirstDatagramAsync` 建立独立的 `RssUdpFirstSession`，服务端由 `RssUdpFirstDatagramRelay` 接收。此入口使用 `HELLO / HELLO_ACK`，首包等待沿用既有路由队列。
- [Transport Core](transport.md) 的 `MultiplexSessionPool.openDatagramFlow` 在冷会话中发送 `SESSION_OPEN`，复用会话时发送 `DATAGRAM_OPEN`。服务端由 `RssNativeHub.onOpenDatagramFlow` 独立绑定每个 flow，控制帧重试复用原 openId，普通业务包不进行 ARQ。
- 两个出口共用 [SocksProxyServer.bindDatagramRelay](../../../rxlib/src/main/java/org/rx/net/socks/SocksProxyServer.java)，传入所属 EventLoop 和响应 handler，返回异步 bind future。经 `Sockets.configureUdpRecvBatching` 使用 65536 字节接收空间，避免外层 MTU 截断已重组的应用数据。调用方负责绑定失败及关闭时的资源回收。
- Native v4 复用 [UdpManager.socks5Decode / socks5Encode](../../../rxlib/src/main/java/org/rx/net/socks/UdpManager.java) 处理 RFC 1928。域名保持 unresolved 经过端口策略和 `onUdpRoute`，由 [UdpFinalEgressGuardHandler](../../../rxlib/src/main/java/org/rx/net/udp/UdpFinalEgressGuardHandler.java) 在实际出口按服务端 DNS 模式异步解析、检查背压并释放迟到数据包。出口不继承外层载体 MTU。
- [RssUdpColdStartTest](../../../rxlib/src/test/java/org/rx/net/socks/RssUdpColdStartTest.java) 分别验证无预发 Shadowsocks、直连 echo 和 Native v4 的冷/热开流、首个控制报文丢失、绑定失败与取消。[Z3CarrierAndDatagramTest](../../../rxlib/src/test/java/org/rx/net/transport/core/Z3CarrierAndDatagramTest.java) 复用同一夹具验证 UDP 与 TCP 切换后的大数据报。

### Socks5Client
SOCKS5 客户端实现，支持 CONNECT 和 UDP_ASSOCIATE。

| 特性 | 说明 |
|------|------|
| **双模式 UDP** | `udpAssociateAsync()` 自动创建 UDP 通道；支持外部传入已绑定通道复用；`udpAssociateLeaseAsync(timeoutMillis)` 支持显式握手超时与取消即刻中止 |
| **会话生命周期管理** | `Socks5UdpSession` 自动关联 TCP 控制通道与 UDP 中继通道，任一关闭则整体关闭；握手挂起取消、超时或迟到应答时直接 `ch.close()`（绕过 `ProxyHandler` 握手期对 `writeAndFlush(EMPTY_BUFFER)` 的写缓冲阻塞）消除 TCP 控制连接泄漏（R5-01） |
| **SOCKS5 UDP 编解码** | `UdpManager.socks5Encode/socks5Decode` 自动处理 SOCKS5 UDP 头部封装 |
| **Wildcard 地址解析** | 代理返回 `0.0.0.0` 时自动替换为代理服务器实际 IP |

### Socks5UpstreamPoolManager（V4/V5 收口、硬上限与资源压力感知）
- **`UdpLeasePool`**：基于 `org.rx.net.NetObjectPool<Socks5UdpLease>`（原子 `ObjectPool.Config`，`deferInitialPrewarm = true`、`closeObjectOnLeak = false`、`leakDetectionThreshold = 0`、`releaseObserver`），直接暴露 `ObjectPool.Lease<Socks5UdpLease> borrowLease()`；V5 修复 R6-02（仅在 `isCompletedExceptionally()` / abort 时关闭连接，杜绝迟到 connect listener 误关已成功会话）、R6-06（`Socks5UdpLease.touch()` + 校验远端 `effectiveIdleMillis`，移除 `ObjectPool` 10s 下限使短远端超时在借用期即生效）、R6-03/04/07（`maxUdpPools` 默认 `64` 严格硬上限覆盖已发布 + 在途占位 `udpInFlightCreates`，工厂构造与淘汰关闭全部移出 `udpRegistryLock` 锁外，全活跃超限时返回 `null` 安全回退非池化路径，区分可复用代次 `closeAll()` 与永久失效 `dispose()`）并接入分组共享 `NetObjectPool.ResourceBudget`（`udpLeaseBudget()`，默认 `256` 总租约 / `16` 并发在途创建）。
- **`TcpWarmPool`**：经 Phase 4 最小原型 A/B 实测保留专用一次性预热队列与跨 key 共享预算（`64 pool / 64 ready / 8 in-flight`），复用 `NetObjectPool.awaitAsync(...)` + R6-02 `isCompletedExceptionally()` 保护；V5 接入 `ResourceWatchman.pressure()` 在 `HIGH`/`CRITICAL` 内存或 CPU 压力下抑制主动拨号并在 `CRITICAL` 内存压力下主动回收未用预热通道，保持零每 key 定时器与零 `Lease` 分配。

### SocksContext
代理会话上下文，贯穿连接生命周期。

| 特性 | 说明 |
|------|------|
| **FastThreadLocal 优化** | `USE_FAST_THREAD_LOCAL` 控制是否复用上下文对象（默认关闭保证线程安全） |
| **双向 Channel 标记** | `markCtx()` 同时标记入站/出站 Channel，支持双向查找 |
| **Omega 快速部署** | `omega()` / `omegax()` 静态方法支持通过配置字符串快速启动 RRP Client / SSH Server |

---

## Shadowsocks 模块

### ShadowsocksServer
Shadowsocks 协议服务器（TCP/UDP）。

| 特性 | 说明 |
|------|------|
| **独立加密线程池** | `useDedicatedCryptoGroup` 模式下使用独立 `EventExecutorGroup` 进行加解密，避免阻塞 I/O 线程 |
| **多算法支持** | 通过 `ICrypto` 接口支持 AES-GCM、ChaCha20-Poly1305 等算法 |
| **UDP 优化** | UDP 通道独立初始化 `ICrypto`，设置 `forUdp=true` 优化包处理 |

**流水线：**
```
[CipherCodec] → [SSProtocolCodec] → [SSTcpProxyHandler / SSUdpProxyHandler]
```

---

## RRP (Reverse Relay Protocol) 模块

### RrpServer / RrpClient
反向中继协议，用于内网穿透：客户端主动连接服务器，服务器将远程端口流量转发到客户端。

| 特性 | 说明 |
|------|------|
| **反向连接模型** | 客户端主动出站连接，突破 NAT/防火墙限制，服务器端绑定公网端口 |
| **多代理注册** | 单连接支持注册多个 `Proxy` 配置（多个远程端口映射） |
| **内存通道优化** | 客户端使用 `LocalChannel` 内存通信对接本地 SOCKS5 服务器，零内核拷贝 |
| **背压控制** | `RemoteRelayBuffer` 限制每个远程通道 1MB 待发送缓冲，超限自动关闭 |
| **流控同步** | `syncRemoteReadState()` 根据客户端可写状态动态启用/禁用远程读 |

**协议动作：**
- `ACTION_REGISTER (1)` - 客户端注册代理配置
- `ACTION_FORWARD (2)` - 双向数据转发
- `ACTION_SYNC_CLOSE (3)` - 同步关闭通知
- `ACTION_HEARTBEAT (4)` - 心跳。`enableReconnect` 默认 true，`waitConnectMillis` 默认 4000，`heartbeatSeconds` 默认 25。待转发上限 `MAX_PENDING_FORWARD_BYTES` 为 1MiB。

### RRP 工作流程

```plantuml
@startuml
actor "user (直连端)" as user
participant "公网 cloud.xx.cn\nRrpServer" as remoteSvr #LightBlue
participant "k8s pod\nRrpClient + Socks5" as localSvr #LightGreen
participant "内网服务\nnatSvr (10.1.1.x:3306)" as natSvr #LightYellow

== 注册远程端口 ==

remoteSvr -> remoteSvr : 开启通信端口 4001

localSvr -> remoteSvr : 连接 cloud.xx.cn:4001
note right
  数据包加密并伪装成 HTTP 数据包
  针对只允许 HTTP 请求的防火墙
end note

localSvr -> remoteSvr : 注册远程直连端口 6015
note right
  数据包加密并伪装成 HTTP 数据包
end note

localSvr -> localSvr : 开启本地回路 SOCKS5 服务

== 转发数据包 ==

user -> natSvr : MySQL Client 直连请求
note right
  全局抓包：将请求 natSvr 的数据包
  包装成 SOCKS5 Client 数据包
  发送至 remoteSvr:6015
end note

remoteSvr -> localSvr : 加密并伪装成 HTTP 发送数据包
note left
  RrpClient ↔ RrpServer 之间
  只会有一个 TCP 连接
  所有内外部多连接不同协议
  数据包请求都包装在内
end note

localSvr -> localSvr : 解析数据包发送给本地回路 SOCKS5
localSvr -> natSvr : SOCKS5 转发至内网服务

note over user, natSvr
  实现效果：user 直连访问 natSvr
end note

@enduml
```
**角色说明：**
- `localSvr` = k8s pod 内网微服务 (RrpClient)
- `remoteSvr` = 公网 cloud.xx.cn Java 服务 (RrpServer)
- `user` = 直连端
- `natSvr` = 内网服务 (10.1.1.x:3306)

---

## 配置类说明

### SocksConfig
SOCKS5 服务器配置，继承 `SocketConfig`。

库默认值：

```text
readTimeoutSeconds = 240
writeTimeoutSeconds = 0
tcpIdleTimeoutSeconds = 0          // 0 表示关闭双向空闲超时
udpReadTimeoutSeconds = 1200
handshakeMode = LIGHTWEIGHT        // RSS 默认零新增 RTT 轻量握手（可选 CORE）
securityMode = FAST                // 默认固定 AES-128-GCM + HMAC-SHA256（可选 NONE）
maxBusinessInflateBytes = 4194304  // 业务 zlib 解压独立上限（4 MiB）
tcpWarmPoolEnabled = false         // 打开后共享单一惰性维护调度器，闲置超 maxIdleMillis 收缩至 0；全局上限 64 pool / 64 ready / 8 in-flight
udpLeasePoolEnabled = false        // 打开后 minSize 2，maxSize 32
socksUdpRedundantMode = REQUEST_ONLY
udpRedundant.multiplier = 1
udpRedundant.adaptive = false
udpRedundant.intervalMicros = 0
udpRelayControlMode = AUTO
```

`RX_SOCKS5_BATCH` 与 `SOCKS5_COMPAT` 不走 RPC relay group；`AUTO` 对已认证私有 RSS 对端（`!isStandardSocks5 && facade != null`）在 `plain` UDP 下同样优先使用 `SocksRpcCapabilitiesCache`（零线程单飞缓存）+ `openUdpRelayGroup`（含 `clientRequestId` 幂等与 `UdpRelayGroupManager` 原子容量预留），零专用 SOCKS5 TCP 控制连接且同 association/policy/generation 跨目标复用零额外控制 RTT；RPC 不可达时 `plain AUTO` 立即回退 `SOCKS5_COMPAT`，标准第三方 SOCKS5 始终走 `UDP ASSOCIATE`。2 倍、自适应和双向 RDNT 只出现在 udp2raw 的配置路径，不是 SOCKS 默认。

RSS Client 会把入站读写超时设为 0，并用 `tcpTimeoutSeconds`（默认 120）作为 all-idle，同时默认 `rpcMinSize = 1`（支持显式 `0` 完全按需收缩）。RSS Server 出站同样把读写超时设为 0，all-idle 为 240 秒，且认证链路严格 fail-closed（错密返回 `null` 拒绝、开启认证时拒绝 `ANONYMOUS` 与仅 `NO_AUTH` 协商、校验 Core-vs-SOCKS 身份一致）。`RssClientConf.udpLeasePoolEnabled` 默认 true，这是 RSS 覆盖，不是 `SocksConfig` 默认（私有 RSS 对端下 `AUTO` 优先 RPC Relay Group，避免创建每 lease 独立 TCP 控制连接）。

### RrpConfig
RRP 协议配置。

```java
// 服务端
token = "secret"                    // 认证令牌
bindPort = 7000                     // 控制通道端口

// 客户端
serverEndpoint = "host:7000"        // 服务端地址
enableReconnect = true              // 自动重连
waitConnectMillis = 4000            // 连接超时

// 代理映射
proxies = [
  { name: "web", remotePort: 8080, auth: "user:pass" }
]
```

## 性能优化要点

- `org/rx/net/socks/RssNativeHub.java` 的 `consolidateRelayFlushes` 在目标 TCP 连接建立后为目标通道和虚拟流分别安装 Netty `FlushConsolidationHandler`。转发写入来自对端的读循环，允许合并当前事件循环内连续的刷新，保留不可写、半关闭及关闭时的尾包处理。仅用于 Native TCP 转发。见 `RssNativeUploadTest` 双向用例。

1. **零拷贝**：`LocalChannel` 内存通道避免内核态切换
2. **对象池**：`PooledByteBufAllocator` 复用 ByteBuf
3. **线程隔离**：加密操作 offload 到独立线程池
4. **无锁查询**：域名匹配全程无锁、零分配
5. **背压控制**：写缓冲上限 + 流控反馈防止 OOM

## 集成测试类

- `SocksProxyServerIntegrationTest` - SOCKS5 全流程测试
- `ShadowsocksServerIntegrationTest` - Shadowsocks 加解密测试
- `Socks5ClientIntegrationTest` - 客户端 CONNECT/UDP_ASSOCIATE 测试
- `RrpIntegrationTest` - 反向中继穿透测试
- `DnsServerIntegrationTest` - DNS 解析与缓存测试
