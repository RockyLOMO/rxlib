# RSS Client → RSS Server 传输配置

适用于同版两端的内置 RSS 跳。外部 Shadowsocks 协议沿用原配置；直连目的地和标准第三方 SOCKS5 最终出口不注入 RSS 私有帧。

## 1. 五种固定 Profile 与独立 UDP 载体

在 Client 的 `conf.yml` 中给已有的 SS 用户增加 `transport`。省略时使用 `plain`。热更新影响新建连接和 UDP 会话（非法配置会拒绝热更新并保留上一份有效配置）；用户按外部 SS 用户名匹配，内部 SOCKS 账号可复用。

```yaml
shadowUsers:
  - ssPort: 6898
    transport:
      profile: weak
      udpHop: false       # 默认 false；与 udp2raw 互斥
      udp2raw: false      # 默认 false；启用时须配对 udpclient 上游与显式 udpMtu
```

| `profile` | Wire ID | TCP 业务流（经 UDP-first 可靠层） | 原生业务 UDP | `udpHop` | `udp2raw` |
| --- | :---: | --- | --- | --- | --- |
| `plain` | `0`（原 v2/标准） | 原生可靠 TCP（端口 codec 按 §3，零新增 UDP/KCP/探包） | 原生 UDP 单发（无 LZ4/FEC/复制/分片；必须保护端口保留 AES-128-GCM） | **禁止** | **禁止** |
| `daily` | `1`（v3） | 内置 MIT KCP（`nodelay=0, 20ms`）+ 自适应 XOR FEC | 按收益 LZ4 + 自适应 XOR FEC + 认证分片 | 可选（默认 `false`） | 可选（默认 `false`） |
| `weak` | `2`（v3） | 内置 MIT KCP（`nodelay=1, 10ms` + BDP delivery-rate pacing）+ 内置 UDPspeeder RS（自适应 `10:0`～`20:10` / `8ms`） | 按收益 LZ4 + 内置 UDPspeeder RS（`20:10` / `8ms`）+ 认证分片 | 可选（默认 `false`） | 可选（默认 `false`） |
| `game-fec` | `3`（v3） | 内置 MIT KCP 低延迟（`nodelay=1, 10ms, fastresend=1` + BDP pacing）+ 内置 UDPspeeder RS（`2:4` / `1ms`） | 按收益 LZ4 + 内置 UDPspeeder RS（`2:4` / `1ms`）+ 认证分片 | 可选（默认 `false`） | 可选（默认 `false`） |
| `game-replication` | `4`（v3） | 内置 MIT KCP 低延迟（同 `game-fec`）+ 自适应 1～3 倍副本（不叠 FEC） | 按收益 LZ4 + `AdaptiveUdpReplication` 自适应 1～3 倍（首份立即交付，不叠 FEC） | 可选（默认 `false`） | 可选（默认 `false`） |

收口与迁移规则：

- **旧 `profile: game` 已移除（不作为第六档兼容）**：配置中出现 `profile: game` 时直接校验报错并提示显式迁移至 `game-replication`（原自适应多倍副本）或 `game-fec`（RS `2:4 / 1ms`）。
- **`udpHop` 与 `udp2raw` 独立且严格互斥（默认均为 `false`）**：
  - `plain` 禁止启用 `udpHop` 或 `udp2raw`（仅 1 种合法形态）。
  - 4 个增强档均支持直连单端口 UDP、双端口 30s 轮换 `udpHop: true`、以及外接固定映射 `udp2raw: true`（共 `1 + 4 × 3 = 13` 种合法组合）。
  - 同时启用 `udpHop: true` 与 `udp2raw: true` 直接拒绝启动/热更新；启用 `udp2raw: true` 时必须配置显式 `udpMtu` 且所选启用上游全部为 `type: udpclient`，绝不静默绕过 `udp2raw`。
  - **破坏性默认值变更迁移**：旧版 `daily`/`weak` 省略 `udpHop` 时默认为 `true`，新版所有档位默认 `udpHop: false`；若需保留双端口跳跃，请在配置中显式设置 `udpHop: true`（Server 侧保留 `-udpHop` 能力开关以同时兼容单端口、`udpHop` 与 `udp2raw` 客户端）。
- **显式不兼容 v3 线协议**：所有增强档使用 `RXTC` v3（4-bit profile ID `1..4`、`FLAG_UDP_HOP`、`FLAG_UDP2RAW`、`FLAG_UDP_FIRST`）或轻量 `0x8c` v3（3-bit profile ID `1..4` + 载体标志）与 RPC `PROFILE_UDP_V2`（`GAME_FEC = 32`）协商，绝不静默降级至旧 v2 TCP 修复路径；`plain` 线协议与握手保持完全不变。
- **独立 UDP-first 会话与互斥路径状态机（R1–R4 加固，零预建业务 TCP 锚点）**：
  - 四个增强档（`daily`/`weak`/`game-fec`/`game-replication`）的 TCP 业务流经 `RssUdpFirstSession` / `RssUdpFirstHub` / `RssUdpFirstChannel` 直接通过 1-RTT 认证 UDP 握手（`PKT_HELLO`/`PKT_HELLO_ACK`）建立会话，**健康路径下零预建原生 TCP socket**（也不进入 TCP warm pool），状态机：`UDP_CONNECTING -> UDP_ACTIVE <-> UDP_SUSPECT -> TCP_PREPARE -> TCP_ACTIVE -> UDP_PREPARE -> UDP_ACTIVE`。
  - 四个增强档的**普通 UDP** 经 `RssUdpFirstDatagramRelay` / `SocksUdpUpstream.UdpFirstDatagramBridge` 接入同一路径状态机与统一 `FecEngineFactory`（`daily` XOR、`weak` 按方向自适应 RS、`game-fec` RS 2:4/1ms、`game-replication` 自适应 1～3× 副本，单算法实现、独立会话状态）；不经 KCP/ARQ，UDP 持续不可达时仅在 RSS 私有跳内封装为带长度与有界 TTL 的认证 UDP-over-TCP 帧，RSS Server 至最终目的地仍是原生 UDP；`plain` 普通 UDP 保持原行为不变。
  - 只要 UDP 存在经认证的非重放有效回包，增强业务数据 **100% 走 UDP**；高丢包、高 RTT、KCP 超时、窗口打满、大流或 FEC 失败均**绝不触发** TCP 回落，而是通过原子预留 `RecoveryMemoryBudget`（32 MiB 全局硬顶）、KCP 接收背压与统一出口 `UdpPacingScheduler` / `SendBudget` 实际线字节速率控制 + 动态 BDP 窗口（`sndWnd`/`rcvWnd` `512 -> 2048` 惰性扩容）稳态承载。
  - 仅在持续有效无回包超过 `udpDeadTimeoutMillis`（系统属性 `-Dapp.rss.udp.deadTimeoutMillis`，范围 `10000..30000` ms，默认 `20000` ms）且双向主动探测失败，或本地确定性 UDP 不可用时，按需异步 dial 原生 TCP 并通过四阶段切换屏障（`PREPARE / READY / COMMIT / COMMIT_ACK`，严格等待 `COMMIT_ACK` 后才开放新路径业务）无损续传；本地 `ShadowsocksServer -> inServer` 跳超时自动覆盖 `udpDeadTimeoutMillis + connectTimeout + 5s`，保障冷 UDP 黑洞可顺利完成 TCP 回退；切回 UDP 须连续 **2 次独立认证挑战-应答探测**成功并关闭旧备用 TCP（瞬态 UDP bind/DNS 失败自动指数退避重建）。
  - 半关闭与生命周期：`onStreamRemoteFin` / `onStreamReset` / `onFatalError` 完整传播至逻辑 Channel，空 `ByteBuf` 写屏障（如 TCP 半关闭与 `closeOnFlushed`）等待对端确认当前流偏移（`DELIVERY_ACK`）后再触发关闭。
- **五维正交配置**：
  - `securityMode`（顶层或 `shadowUsers[].transport.securityMode`，Server `-securityMode=fast|none`）：默认 **`fast`**（固定 `AES-128-GCM + HMAC-SHA256`）；`none` 仅允许显式无额外加密链路，不得与 `tcpCipherPorts` / `enableEncryption=true` 混用。
  - `handshakeMode`（顶层或 `shadowUsers[].transport.handshakeMode`，Server `-handshakeMode=lightweight|core`）：RSS 默认 **`lightweight`**（零新增 RTT：纯 `plain` 非 AEAD 无压缩直走标准 SOCKS5；非 AEAD `plain+zlib` 与 4 个增强档经 `0x8c` v3 捎带于 RFC 1929 认证往返；受保护端口 `RSS_PSK_AES` 或 `core` 走 `RXTC` v3/v2 双向认证 AEAD 握手）。
  - `maxBusinessInflateBytes`（Server `-maxBusinessInflateBytes=4194304`）：业务 `zlib 1..9` 解压输出独立上限（默认 `4 MiB`，范围 `4 KiB..64 MiB`）。
  - `tcpCompressionLevel` 取 `1..9`，默认 `3`，仅实际业务压缩开启时生效；业务实际压缩仅在 `AdaptiveTcpHandler` 之上执行一次，绝不二次压缩或二次业务加密。
  - `RssTransportPolicy`、`TcpWarmPoolKey`、`UdpLeasePoolKey` 与 `SocksUdpUpstream` 分组缓存键均完整隔离 5 档 profile、`udpHop`、`udp2raw`、MTU、`handshakeMode`、`securityMode` 与完整 `EgressConfig`。

## 2. 三类完整上游

RSS 上游作为完整逻辑对象同时具备 TCP 与 UDP 能力，配置在 `socksServers` 中通过 `type` 声明（默认为 `rss`）：

| `type` | 典型配置字段 | 适用 Profile | 说明 |
| --- | --- | --- | --- |
| `rss` | `endpoint`（可选 `rpcEndpoint`、`egress`） | 全部 5 档（`udp2raw: false`） | 直连 RSS Server 的原生 TCP/SOCKS 入口、RPC 控制面与 UDP 数据面（直连单端口或 `udpHop: true`）。 |
| `socks5`（标准出口） | `endpoint`（不填 `rssEndpoint`） | 仅 `plain` | 标准第三方 SOCKS5 最终代理，不注入任何 RSS 私有 codec/出口包装；命中 `tcpCipherPorts` / `udpCipherPorts` 必须保护端口时显式拒绝，绝不静默降级为明文。 |
| `socks5`（嵌套承载） | `endpoint`（外层代理）+ `rssEndpoint`（目标 RSS Server）+ 可选 `rpcEndpoint`、`egress` | 全部 5 档（`udp2raw: false`） | 通过 `RssSocksCarrier` 经外层 SOCKS5 `CONNECT` 与 `UDP ASSOCIATE` 完整承载 RSS TCP、RPC、自适应 UDP 与普通增强 UDP（如外接 Hysteria2 本地 SOCKS5）。 |
| `udpclient` | `tcpClient` + `udpClient` + `adaptiveUdpClient`（+ `endpoint`/`rpcEndpoint`/`egress`） | 4 个增强档（须 `udpHop: false`） | 固定外部 UDP 映射（如独立部署的 `udp2raw`），须显式配对可靠 TCP 与双路 UDP 入口并配置显式 `udpMtu`；启用 `udp2raw: true` 时强制仅允许此类上游；服务端开启 `-fixedUdpPort=<port>` 由 `RssFixedUdpEntry` 按会话令牌解复用，独立原生 TCP 入口负责持久不可达兜底。 |

不再保留 `kcptun` 或服务端 `-udp2rawPort`（改用 `-fixedUdpPort`）；旧的 `udp2rawClient` 等字段解析时直接拒绝。

### 2.1 按域名选择 RSS Server

在 Client 的 `conf.yml` 里用 `proxy:<id>` 或逗号分隔子集 `proxy:<id1>,<id2>` 引用 `socksServers[].id`。下面的示例使用文档保留地址，请替换为实际端点和认证信息。

```yaml
socksServers:
  - id: server1
    weight: 1
    endpoint: "user:password@192.0.2.11:9900"
    rpcEndpoint: "192.0.2.11:9901"
  - id: server2
    weight: 1
    endpoint: "user:password@192.0.2.12:9900"
    rpcEndpoint: "192.0.2.12:9901"
defaultRoute:
  rules:
    - "keyword:gemini proxy:server1"
    - "domain:google.com proxy:server1"
    - "domain:github.com proxy:server2"
    - "geosite:cn direct"
    - "geoip:cn direct"
    - "default proxy"
```

- 按顺序取首条命中。域名规则匹配根域及其子域（`keyword:` 执行忽略大小写子串匹配），更具体的规则放在前面。收到 IP 字面量时按 IP 匹配，不根据 DNS 结果反推域名。所有现有目标规则都可使用新动作。
- 启用且非空的 `shadowUsers[].route.rules` 整组覆盖 `defaultRoute.rules`。指定的 ID 区分大小写，不含空白或重复/空段，必须启用且在用户的 `socksServers` 许可范围内。未知、停用或越权的目标会使配置校验失败，热重载保留旧配置。
- 单 ID `proxy:<id>` 的新 TCP 连接、UDP 会话仅使用该上游；多 ID `proxy:<id1>,<id2>` 仅在指定子集内按权重与亲和选路，绝不越界回退到子集外上游。允许同一上游内部的传输切换，子集内全部目标不健康或不兼容时严格 fail-closed 拒绝请求（不受 fail-open 影响）。普通 `proxy` 保留原加权、亲和与故障处理。存量连接和已有 UDP 流按原生命周期结束。
- 代理 DNS 依据问题域名选路，沿用本地 hosts 和内置特殊域名策略。内置 DNS 使用全局规则，认证用户的 53 端口拦截使用用户规则。指定上游（或子集）不可用时返回 `SERVFAIL`。缓存、在途合并和后台刷新按代际与目标隔离。

实现入口为 `rxlib/src/main/java/org/rx/util/rss/` 的 `UserRuleMatcher.decide`（`Decision.upstreamIds`）、`RssRouter.routeSocks`、`RssUpstreamManager.selectCompatibleUpstreamForIds` / `selectDnsCandidatesForIds` / `pinnedPeers` 和 `RssDnsInterceptor.dnsDecision`。新增匹配条件只需扩展已有规则编译器。回归见同包 `RssPinnedRouteTest`、`RssUpstreamManagerTest` 及 `RssStandardSocks5DnsTest.pinnedProxyDnsIsolatedAcrossPeersFailuresAndReload`。

## 3. 全模式 DNS AOP、端口 Codec 策略与 PSK AES-128-GCM

决策顺序：**认证与访问控制 → DNS AOP（TCP/UDP 53）→ `RssPortPolicy` → Profile 策略 → 选定上游承载**。

### 3.1 DNS AOP（`RssDnsInterceptor`）

- 全入口（Shadowsocks TCP/UDP 53、本地 SOCKS5 TCP/UDP 53）与全 5 档 profile 统一由 `RssDnsInterceptor` 在普通路由和 profile codec 之前截获。
- 严格遵守用户/全局 `BLOCK` / `DIRECT` / `PROXY` 规则：
  - `BLOCK` 优先于缓存与本地 hosts，直接返回 `REFUSED`。
  - `DIRECT` 使用本地 hosts / 直连解析器。
  - `PROXY` 在用户授权范围内选择健康上游，`proxy:<id>` 仅使用指定上游。RSS 对端通过 `queryDnsRecord(domain, type, tcp, token)`（`DnsRecordExchange`）透传各类 RR 并校验响应及问题段。标准 SOCKS5 通过其 DNS UDP/TCP 能力转发。无可用上游时返回 `SERVFAIL`，不会回退本地系统 DNS 或旧版 `resolveHost`。
- 非法/非 DNS 载荷在端口 53 上直接拒绝/关闭连接；UDP 响应超过 512 B 自动置 `TC` 提示客户端切 TCP 重试。
- `RssServer` 默认通过 `enforceServerDnsPolicy` 拒绝意外直达服务端的原始 TCP/UDP 53 流量（除非显式通过 `-tcpCipherPorts` / `-udpCipherPorts` 放行并强制 AES），同时保持认证 DNS RPC 正常可用。

### 3.2 默认端口表与加密边界

| Client 顶层字段 | 默认目标端口 | 行为 |
| --- | --- | --- |
| `tcpCipherPorts` | `21, 23, 25, 80, 110, 143, 389, 587, 1883, 8080` | 必须认证加密：业务实际 `zlib`（仅显式 `tcp: 3` 且位于加密内层）→ `TransportCoreCarrier` 单层 AES-128-GCM（`RXTC` v3/v2 `FLAG_AUTH + FLAG_AEAD`）。 |
| `tcpCodecBypassPorts`（迁移别名 `tcpAlreadyEncryptedPorts`） | `22, 443, 465, 636, 853, 990, 993, 995, 8883` | 跳过业务实际压缩与业务加密；增强模式仍保留 UDP-first KCP+FEC 可靠传输。 |
| `udpCipherPorts` | 空列表 `[]` | 可显式配置必须保护 UDP 端口：增强模式先按需 LZ4 → 分片 → XOR/RS FEC 或多倍副本 → `RssDatagramCipher`（AES-128-GCM）；`plain` 走 AES-only 保护（无 LZ4/FEC/复制/分片/跳跃）。 |
| `udpCodecBypassPorts`（迁移别名 `udpAlreadyEncryptedPorts`） | `443, 853` | QUIC / DoQ 跳过业务 LZ4 与额外加密；增强模式仍保留 XOR/RS FEC 或游戏副本。 |

- 端口 `53` 保留给 `RssDnsInterceptor`，不允许配置进上述任意保护或旁路列表；同一协议的保护表与旁路表不允许重叠。
- 服务端用户认证严格 fail-closed（错密/禁用/撤销/身份不一致均拒绝，绝不回落 `ANONYMOUS`），共享 PSK 不可替代用户授权。缺失或非法密钥时配置拒绝启动，不静默退回明文。

## 4. 统一公共 TCP 出口包装（`EgressCodec`）

真实 TCP 连续流出口包装收敛为公共组件 `org.rx.net.EgressCodec` / `EgressConfig`（统一服务 RSS、`Transport Core`、`RrpServer`/`RrpClient` 与 `RendezvousService`），与业务实际压缩（`zlib 1..9`）完全解耦，**默认关闭（`none`），按需显式开启**。客户端 `egress` 严格支持 **`global → user → upstream` 局部继承**：

```yaml
egress:
  tcpCodec: none              # 可选：none（显式关闭） | zlib-stored | http；省略(null)时继承上级
  udpCodec: none              # 当前仅允许 none；省略(null)时继承上级
  httpRandomHeaders: true     # 默认 true（内置随机 Host/Path/Query + 80% GET / 20% POST）；设为 false 走固定 Host/Path
  httpHost: ""                # 仅 httpRandomHeaders=false 时使用的固定 Host
  httpPath: ""                # 仅 httpRandomHeaders=false 时使用的固定 Path
  httpBodyEncoding: none      # 可选：none（默认） | zlib-stored
  maxHeaderBytes: 4096        # HTTP 首部预算上限
  maxBodyBytes: 16777216      # 单个 HTTP 帧体长度上限
  maxInflateBytes: 4194304    # 出口层 ZLIB_STORED/HTTP body 解压上限（独立于 maxBusinessInflateBytes）
  detectTimeoutMillis: 5000   # 仅服务端 AUTO 首包探测超时
```

- 增强模式的健康 UDP 数据面**不经过** `EgressCodec`；仅物理 TCP 握手、RSS 控制面 RPC 与 UDP 持续不可达时的原生 TCP fallback 流经外层 `EgressCodec`。
- **`TransportFlags.GFW`（`1 << 14` / `0x4000`）已彻底移除**：该位保留为退役禁止位，配置/解析出现 `"GFW"` 或 `0x4000` 时显式抛 `IllegalArgumentException`，统一以 `EgressConfig` 作为 TCP 外层出口编码的唯一入口。
- **RSS 控制面 RPC 强制可靠 Native v4 (`RXU4`, `rpc/1`) + `FAST` Fail-Closed（2026-12-26）**：
  - `RssServer.configureRssRpcServerConfig` / `RssSupport.buildRssRpcServerTransport` 与 `RssUpstreamManager` / `RssSupport.buildRssRpcClientTransport` 统一走 `TransportConfig.reliableServer/reliableClient`（同号绑定 UDP+TCP、`serviceId="rpc/1"`、MTU `1200` B、`DAILY_ID`、`UdpCarrierMode.DIRECT`、固定目标、`SecurityMode.FAST` AES-128-GCM + HMAC-SHA256、关闭压缩/0-RTT/legacy adaptive）。健康路径 UDP 优先且零预建 RPC TCP 连接；UDP 不可用或黑洞时经 `ControlTimingPolicy.RPC_DEFAULT`（冷窗口 `min(600, B/3)` ms、活跃探测 `250` ms、判死 `750` ms / `2` 次探测）自动走同协议 `RXU4` TCP + `EgressConfig`，恢复后自动回 UDP。
  - **无旧线协议兼容回退**：服务端仅接受 `RXU4`，直接拒绝旧 `RXTC`、明文、错误密钥、重放与非法服务标识；双端须配套升级，不设运行期切回旧协议的开关。
  - **载体对齐与端点校验**：嵌套 `SOCKS5 -> RSS` 经 `RssSocksMultiplexCarrierAdapter` 复用 `RssSocksCarrier.open`（UDP `ASSOCIATE`）与 `installTcp`（`CONNECT`），代理拒绝或途中失效均经同一代理走 TCP，零绕过直发，MTU 仅扣减一次外层头。`UDPCLIENT` 新增可选 `rpcUdpEndpoint`（须有效且不同于 `udpClient`/`adaptiveUdpClient`）；未配置时显式禁用 UDP 载体并直接走 `RXU4` TCP。
  - **容量、身份与端口冲突守卫**：`rpcMinSize`/`rpcMaxSize` 严格校验 `0 <= min <= max <= 64` 且 `max >= 1`（超限直接拒绝，不再静默 clamp）；客户端 `peerId`（`username:UUID`）严格校验 1..64 UTF-8 字节（用户名 > 27 UTF-8 字节直接拒绝，绝不截断）；`RssServer.validateRpcPort` 校验 `1..65535` 并拒绝与 `listenPort`/`fixedUdpPort`/`udpHopPorts`/`managedUdp2raw.listenPort`/HTTP 端口冲突，启动异常自动回滚关闭 `rpcServer` 与 `outSvr`。
  - **隔离与密钥**：`RssUpstreamManager` 每配置代际持有独立 `MultiplexSessionPool`（`closeQuietly` 先关 facade 再关父池），并以值相等 `RpcFacadeKey` 完整隔离端点、类型、`rpcUdpEndpoint`、外层代理、账号、`EgressConfig`、`rpcAuthSecret`、WoW 开关与 `configGeneration`。密钥取显式 `rpcAuthSecret` > `RSS_RPC_AUTH_SECRET` > 域分离 `HMAC-SHA256` 派生，即使 `rpcMinSize=0` 也在创建前 fail-closed 校验；密钥不入 JSON/日志。
  - **新增低基数控制面指标**（`DiagnosticMetrics.isEnabled()` 门控）：`rx.core.parent.{create,reuse,reject,close}.count`、`rx.core.path.switch.count`、`rx.core.stream.{open.ms,active}`、`rx.core.server.{stream.active,reject.count}`、`rx.core.frame_budget.{used_bytes,reject.count}`、`rx.rpc.{borrow.ms,call.ms,call.count,call.late_response.count,event.subscribe.count}`、`rx.dns.rpc.query.count`。
- `none` 路径零额外 handler、零额外包装开销；标准第三方 `socks5` 路由禁止配置非 `none` 的 `egress.tcpCodec`。

## 5. 统一 UDP MTU 预算、认证分片与跳跃端口

- `RssUdpMtuBudget` 统一负责加密决策前置、实际 AES 后置的 MTU 预算计算：`udpMtu` / `dailyUdpMtu` 表示净 RSS UDP payload 上限（不含外层 IP/UDP 头；`0` 表示该层不设显式限制，嵌套 SOCKS5 承载仅扣减一次外层 SOCKS5 UDP 头长）。
- 原生增强 UDP（`RssDatagramHandler`）：按收益 LZ4（≥96 B、净省 ≥24 B 且 ≥12%）→ 按预算判断是否需要认证分片（`RssDatagramFragmenter`，`FRAG_MAGIC = 0x0001`，单会话上限 16 组 / 256 KiB、全局上限 24 MiB、超时 750 ms）→ `AdaptiveUdpFec`（`daily` XOR）/ `ReedSolomonFecEngine`（`weak` RS `20:10 / 8ms`、`game-fec` RS `2:4 / 1ms`）/ `AdaptiveUdpReplication`（`game-replication` 自适应 1～3 倍）→ 外层 `RssDatagramCipher`（AES-128-GCM）或 `RssDatagramMac` → 最终出口长度守卫。原生 UDP 永不经 KCP/ARQ。
- 增强 TCP 流的 UDP 数据面（`AdaptiveTcpHandler` + `AdaptiveTcpStream` + `TransportPathManager` + `AdaptiveUdpPort`）：在握手阶段统一协商 5 档 profile ID、`udpHop` / `udp2raw` 与有效 `udpMtu`，自动扣除 `AdaptiveUdpPort`（32 B）+ `PacketAuth`（38 B）+ FEC 头长设定 `KcpCore` MSS，避免 IP 分片。
- 默认专用 UDP 端口段已扩展至 `20000-20511`（512 端口 / 256 对，Server `-udpHopPorts=起始-结束`）。首对由全部增强 TCP 流共用，其余每对服务一个原生增强 UDP 组；Windows 绑定双 socket，Linux 使用 `nft` 将第二端口重定向至主端口（需要 `CAP_NET_ADMIN`）。
- 第三方内置源码与许可证清单见根目录 [THIRD-PARTY-LICENSES.md](../THIRD-PARTY-LICENSES.md)（零新增 Maven 运行时依赖、无 JNI、无外部常驻子进程）。

## 5.5 Native v4 0-RTT、Scheme B 多路复用、T05 数据报、C1–C5 自动共享载体与统一 DNS Core（2026-12-03，Z1–Z6）

- **Native v4（`"RXU4"`）与 0-RTT / Scheme B 多路复用（Z1–Z2）**：
  - `shadowUsers[].transport` 新增 `protocol`（`auto` 默认 / `native` / `socks5`，`plain` 禁止 `native`）与 `zeroRtt`（增强 Native 默认 `true`，`plain` 禁止）。
  - 四个增强档在两端协商支持 Native v4 时，经 `MultiplexSessionPool` / `MultiplexTransportSession` / `MultiplexStreamChannel` 与服务端 `RssNativeHub` 在同一共享 UDP-first 会话上多路复用独立 KCP 流与无 ARQ 原生 UDP 数据报流（活会话热 `OPEN` 零额外 RPC / 握手；支持冷 1-RTT、Warm Grant 0-RTT 与活会话热 `OPEN`，服务端 `OpenClaimTable` 保证非幂等目标连接原子去重）；同多流会话黑洞时先发 `PKT_SWITCH_COMMIT_ACK` 再经 TCP 回放未确认数据，实现 `UDP -> TCP -> UDP` 无损续传。
- **T05 Core 数据报编解码与预算分片（Z3）**：
  - `CoreDatagramCodec`（按收益 LZ4 压缩）、`CoreDatagramFragmenter`（64 分片上限 + 256 KiB 单会话/全局 `RecoveryMemoryBudget` 约束）与 `CoreDatagramWireAdapter` 直接接入 Native v4 / UDP-first 数据报路径，支持 `>MTU`（如 8 KiB）大数据报在无 ARQ 下可靠穿越高损链路。
- **C1–C5 自动共享外部 `udp2raw` 载体管理（Z3）**：
  - `TransportCarrierManager` 与 `ManagedUdp2rawConfig` 支持管理员显式开启自动托管预装 `wangyu-/udp2raw`（Server CLI：`-managedUdp2raw=1`、`-udp2rawBin`、`-udp2rawListenHost`、`-udp2rawListenPort`、`-udp2rawRawMode=faketcp|udp|icmp`、`-udp2rawAuthMode=hmac_sha1|...`、`-udp2rawSecret`），**强制 `--cipher-mode none`**（绝不双层加密，拒绝其他 cipher 配置），经安全 `ShellCommand` argv + stdin-EOF 守护子进程与 4 个载体租约 RPC（`acquire`/`renew`/`release`/`status`）实现 Server 单实例共享、Client 同兼容上游共享与异常退出自动清理。
- **统一 DNS Core 缓存与单 1000ms 周期热 L1 后台刷新（Z4）**：
  - 移除 `RssDnsInterceptor` 独立重复 `Answers` 缓存，与 `DnsServer`/`DnsResolveCore` 统一复用每实例 `DnsCacheConfig`、`DnsResponseCacheEntry` 与 L1-only `forEachInMemory` 扫描。
  - 通用 `DnsServer` 默认保持关闭；RSS 内置默认 `prefetch=true`、`serveExpired=true`、`serveExpiredReplyTtlSeconds=60`、`serveExpiredTtlSeconds=86400`、`serveExpiredClientTimeoutMillis=1800`、`storage=MEMORY`、**`negativeTtlCapSeconds=5`**（负缓存绝不进入 24h stale 保留）；跳过 `ttl=0` EDNS0 OPT 记录同时保留 RFC 7871 ECS 拒绝；单 1000ms 周期后台任务（最多 1 个在途刷新、不扫 L2、失败 30s 冷却）只刷新近期热 L1 正记录。
- **Z5 `weak` 性能调优（T07–T09）**：
  - `RssUdpFirstSession` 与 `MultiplexTransportSession` 全面采用 EventLoop 动态 one-shot deadline 调度（零空闲定时唤醒）；`SharedSessionCongestionControl` 提供会话级共享 BDP pacing、每 RTT 退避冷却、`256 KiB/s` 下限、单流 `2 MiB` inflight 预算唤醒与有界 DRR 公平调度；pacing 队列驻留硬限 `<=40ms`、批量 ACK flush 及零分配 scratch-buffer AEAD/HMAC。

## 5.6 Fake endpoint 注册、缓存与失败后继续连接（2026-12-05）

- 作用：RSS Client 对未解析域名或需隐藏目标的 TCP 连接，用 `xxxx.<suffix>:443|3306` 形式的 fakeHost 作为 SOCKS 目的地，并通过 RPC `fakeEndpoint(fakeHost, realEndpoint, token)` 让 Server 保存 fakeHost→真实 endpoint 映射。
- **注册失败不中断，继续连接**：RPC 报错、借连接超时（`borrow timeout`）或等待注册超过 `fakeEndpointRegisterWaitMillis`，都只记 WARN，仍用 fakeHost 继续建连（远端可能已有映射，或 Server 通过 `FakeEndpointRecovery` 事件向 Client 回问真实地址后自行恢复）。5 秒的失败确认缓存也不再导致请求直接失败。唯一例外：fakeHost 在 Server 已映射到**不同**目标且碰撞重试用尽时仍返回 `FAILURE`，避免连到错误主机。
- Server 缓存：映射存放在 `H2StoreCache.DEFAULT`（磁盘 H2 文件 `rx.mv.db`，重启后保留），绝对过期，每次成功注册重新计时。
- Client 缓存：`MemoryCache`，仅内存；确认缓存 = `fakeEndpointClientExpireSeconds - 30` 秒，本地映射/路由缓存 = `fakeEndpointClientExpireSeconds × 2` 秒。必须保证 Server TTL 大于 Client TTL。
- 配置项（JVM `-D`，已写入 `deploy/rss/start.sh`、`deploy/rss-svr/start.sh`，可用同名环境变量覆盖）：

| 位置 | JVM 属性 | 环境变量 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| Client | `app.net.socks.fakeEndpointRegisterWaitMillis` | `FAKE_ENDPOINT_REGISTER_WAIT_MILLIS` | 4000 | 等待注册的最长毫秒，超时后继续连接 |
| Client | `app.net.socks.fakeEndpointClientExpireSeconds` | `FAKE_ENDPOINT_CLIENT_EXPIRE_SECONDS` | 300 | Client 缓存基准 TTL（秒） |
| Server | `app.net.socks.fakeEndpointServerExpireSeconds` | `FAKE_ENDPOINT_SERVER_EXPIRE_SECONDS` | 3600 | Server 映射 TTL（秒），原为 300 |
| Server | `app.net.socks.fakeEndpointRecoverWaitMillis` | `FAKE_ENDPOINT_RECOVER_WAIT_MILLIS` | 1200 | 未知 fakeHost 时等待 Client 恢复回应的毫秒 |
## 6. 核心监控指标与堆外内存基线

`RssLauncher.bootstrapRuntime` 通过 `DiagnosticMonitor.startDefaultIfEnabled` 跳过已禁用或 OFF 的监控器构造。需要取得监控器对象的调用方仍使用 `startDefault`。共享 `Sys` 启动日志保留环境摘要，不再为日志枚举网卡或序列化全部配置。`RssServer.registerHttpRoutes` 仅在首次处理 `/hf` 时通过 `Lazy<HttpClient>` 创建出站 HTTP 客户端。后续请求复用该客户端，首次初始化由 `requestAsync` 业务线程承担。测试见 `DiagnosticMonitorTest` 和 `RssServerStartupTest`。

启用诊断后，建议持续采集以下核心指标（按 Linux 1 vCPU / JDK 21 / 896 MiB 整机内存服务端预算基线对照进程 RSS 与 Netty 堆外内存）：

| 指标 | 含义 |
| --- | --- |
| `rss.transport.path.transition`、`udpBusinessBytes`、`tcpBusinessBytes`、`fallbacks`、`recoveries`、`overlapViolations`、`staleEpochDrops`、`authFailures` | UDP-first 路径状态切换、各路径业务字节、回落/恢复次数、重叠发送违规计数（必须为 `0`）、旧 epoch 丢弃与认证失败计数（按 `profile`/`carrier`/`role` 有界标签）。 |
| `rss.transport.kcp.retransmits`、`fastRetransmits` | KCP 重传与快速重传段数；配合 `KcpEngine` / `BdpPacingCongestionControl` / `SendBudget` / `UdpPacingScheduler` 观测动态 `sndWnd`/`rmtWnd`/`cwnd`/`inflight`、SRTT/RTO、pacing 队列驻留与背压。 |
| `rss.transport.fec.parityBytes`、`recovered` | 统一 `FecEngineFactory`（RS / XOR / 复制）层的原始/校验/恢复字节与包数（`RecoveryMemoryBudget.GLOBAL` 分配前原子预留硬顶 32 MiB，拒绝计数独立观测）。 |
| `rss.tcp.adaptive.tx.frames`、`tx.frameBytes`、`rx.frames`、`rx.frameBytes`、`finalMtuDrop`、`udpUnavailable` | `AdaptiveTcpHandler` 底层 TCP/UDP 帧与字节汇总、MTU 守卫丢弃及本地 UDP 不可用计数。 |
| `rss.tcp.egress.rx.bytes`、`rss.tcp.egress.tx.bytes` | 真实 RSS TCP 物理出口包装（`zlib-stored` / `http`）的实际收发字节统计。 |
| `rss.udp.daily.mtuDrop`、`finalMtuDrop`、`frag.tx.*`、`frag.rx.*`、`rss.udp.fec.*`、`rss.udp.game.*` | 原生 UDP MTU 超限/分片/XOR/RS/复制指标。 |
| `rss.upstream.health`、`rss.upstream.health.failures` | 各逻辑上游健康状态与连续失败次数。 |
| `ss.aead.rejected`、`ss.salt.*` | 外部 Shadowsocks AEAD 认证/截断拒绝与 `SaltHistory` 重放/淘汰指标。 |
| **JVM / Netty 堆外内存指标（必选）** | `PooledByteBufAllocator.DEFAULT.metric().usedDirectMemory()` / `usedHeapMemory()`、`RecoveryMemoryBudget.GLOBAL.usedBytes()` / `peakBytes()`、JVM `BufferPoolMXBean("direct")`、EventLoop pending tasks、GC 停顿与进程 RSS（`-Dio.netty.leakDetection.level=SIMPLE` 线上常驻，压测/回归使用 `PARANOID` 确保 `LEAK: 0`）。 |

[Hysteria 2 的 Linux 端口重定向](https://v2.hysteria.network/docs/advanced/Port-Hopping/) · [IANA 端口登记](https://www.iana.org/assignments/service-names-port-numbers/service-names-port-numbers.xhtml)
