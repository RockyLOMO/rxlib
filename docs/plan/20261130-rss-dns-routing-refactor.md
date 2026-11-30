# RSS 职责收口、多上游管理与 DNS 53 修复计划

- 日期：2026-11-30
- Review 基线：[`4ef9028b`](https://github.com/RockyLOMO/rxlib/commit/4ef9028bb7642649a1f3ece2393d81a45ef4a468)（master）
- 工作分支：`ai/rss-dns-routing-refactor`
- 状态：方案待实施；本提交仅包含计划，不代表代码或 CI 已验证。

## 1. 背景、目标与硬性约束

RSS Client 已支持不同类型的上游，SS 入口统一转发至本地 RSS SOCKS 层；当前标准 SOCKS5 上游的 TCP/UDP 53 DNS 查询无法通过现有 RPC-only DNS AOP，内置 DNS 还存在绕过代理使用本地 resolver 的路径。与此同时，RSS 的启动、运行状态、路由、上游、传输策略和 DDNS 分散在多处。

目标：
1. 修复标准 SOCKS5 DNS，同时保留 RSS 私有 RPC DNS 的现有语义。
2. 收口重复路由、状态、健康管理、端口策略，删除实际无用的中间层，不以减少 Java 文件数作为唯一目标。
3. 保持单核、768 MiB 环境友好：优先减少流量、CPU、对象分配和重复计算，GAME 优先低延迟。
4. 完整保留多上游功能，不得以简化架构为由减少上游数量或类型。

硬性要求：
- 多个 RSS Server、多个标准 SOCKS5、多个 UDPClient，以及 SOCKS5 + RSS Endpoint 嵌套模式均保留；允许不同类型混合配置（仍遵守 profile/协议兼容性）。
- 保留全局上游池、用户指定多个上游 ID、权重（0 禁用）、故障切换、源地址亲和 TTL、用户 ACL、独立 TCP/UDP/RPC 能力健康、配置热更新、旧连接排空、连接池复用。
- SS 层可以保留 DIRECT 快路径，但真正的多上游选择必须在 RSS SOCKS 层；不将实际外部上游移动到 SS 层。
- 保留 DNS AOP 和 BLOCK/DIRECT/PROXY 语义；PROXY 失败不得降级本地 DNS，也不得跨用户允许的上游集合。
- RSS 私有安全、认证、端口加密/旁路及 wire 格式不因重构而降低；不新增明文私有控制面，不修改工作流来掩盖失败。
- DDNS 按已讨论方向只执行本地命令，不调用 Dynadot；GAME 默认不跳端口。两者作为独立变更提交，明确配置兼容性影响。
- 除明确废弃的配置外，保留现有 YAML 结构、启动参数及公开 API；不得无关重构。

## 2. 当前实现 Review 与证据

以下源码路径以 `rxlib/src/main/java/org/rx/` 为前缀，行号对应基线。

| 问题 | 证据 | 影响 |
|---|---|---|
| SS 上游实际是本地 RSS SOCKS | [RssRuntime L637–645](https://github.com/RockyLOMO/rxlib/blob/4ef9028b/rxlib/src/main/java/org/rx/util/rss/RssRuntime.java#L637-L645)、L819–892 | SS 非直连流量进入 RSS SOCKS，外部多上游选择不在 SS |
| SS 层单元素负载均衡 | RssRuntime L929–951：viaLocal 创建一个 UpstreamSupport 和 RandomList，仍执行亲和选择 | 多余对象、亲和缓存与选择逻辑 |
| 四套路由回调重复 | RssRuntime L819–892、RssClient L1553–1652 | TCP/UDP 规则判断、日志、拒绝、直连及代理创建重复；跨入口规则语义可能漂移 |
| 53 提前截获 | RssRuntime L616–622、RssClient L1584–1585/L1628–1629 | 普通上游选择前进入 RssDnsInterceptor |
| 标准 SOCKS5 无 RPC facade | RssClient L876–920、L940–950 | 标准 SOCKS5 无法注册为现有 DNS interceptor |
| DNS 只选 RPC | [RssDnsInterceptor L74–82](https://github.com/RockyLOMO/rxlib/blob/4ef9028b/rxlib/src/main/java/org/rx/util/rss/RssDnsInterceptor.java#L74-L82)、RssClient L1974–1998 | 仅 SOCKS5 且域名 PROXY 时返回 SERVFAIL；混合配置 DNS 偏向 RPC peers |
| 内置 DNS 本地路径 | RssClient L1028–1040、net/dns/DnsResolverSupport L184–199、net/dns/DnsResolveCore L70–116 | 无 RPC interceptor 时内置 DNS 使用 directServers；非 A/AAAA 查询亦有直接路径 |
| 双重运行状态 | RssClient L103–115、RssRuntime L69–76/L249–253/L305–350/L1095–1109 | 静态状态与 generation、runtime 字段需同步发布/回滚 |
| 上游健康状态多索引同步 | RssClient L1350–1455、RssRuntime L1112–1168 | DNS 权重与全局、用户、兼容性候选列表重复同步；无 facade 的主动探测目前直接返回 true，不等于 RPC 健康 |
| 传输端口校验重复 | RssTransport L124–156、RssPortPolicy L14–35、RssClient.OutboundProfiles L2080–2223 | 端口范围、53 保留、保护/旁路重叠判断重复 |
| GAME hop 默认不符预期 | RssTransport L22–24 仅排除 PLAIN | GAME 未显式关闭时仍可能启用跳跃 |
| DDNS 职责分散 | RssClient L2302–2353/L2371–2465、DdnsJob L35–105、LocalDdnsCommand、RssSupport.DdnsHttp | 本地命令与 Dynadot provider 并存，定时任务及 HTTP helper 分散 |

DNS 结论属于静态源码证据，不代表已复现用户部署：
- 显式 TCP/UDP 53、域名匹配 PROXY、仅标准 SOCKS5：SERVFAIL，不是该分支自动本地 fallback。
- 域名匹配 DIRECT：允许本地解析；BLOCK：拒绝（现有目的地址级 BLOCK 可提前拒绝）。
- RSS Client 内置 DNS：只有标准 SOCKS5 时 RPC interceptor 为空，可能直接解析；混合上游下普通 A/AAAA 只使用 RPC peers，而非地址记录存在直连路径。
- 此处“本地”指运行 RSS Client 的主机。实际应用是否在收到 SERVFAIL 后自行改用本地 DNS 需抓包验证。
- RSS Server 的 enforceServerDnsPolicy（RssServer L160–176）拒绝未受要求保护的 raw 53；私有上游继续走 RPC，不能以 raw DNS 绕过。

## 3. 目标架构与涉及文件

```mermaid
flowchart TD
  L[RssLauncher] --> C[RssClient]
  L --> S[RssServer]
  C --> R[RssRuntime]
  SS[ShadowsocksServer] --> RT[RssRouter]
  SK[RSS SocksProxyServer] --> RT
  RT -->|DNS 53| D[RssDnsInterceptor]
  RT -->|PROXY| U[RssUpstreamManager]
  D -->|PROXY| U
  U --> P[RssTransportPolicy]
  U --> A[RSS Server]
  U --> B[标准 SOCKS5]
  U --> E[SOCKS5 + RSS Endpoint]
  U --> F[UDPClient]
  R --> RT
  R --> U
  R --> J[DdnsJob]
```

### 3.1 类职责与合并清单

| 类/文件 | 目标职责/动作 |
|---|---|
| RssLauncher | 保留 main 与 client/server 模式分派 |
| RssClient | 缩减为配置加载、启动、进程信号入口；迁出生命周期、上游、路由和传输编译 |
| RssRuntime | 唯一运行资源所有者；启动、配置发布、热更事务、回滚、排空、关闭 |
| RssClientConf | YAML DTO、配置标准化/校验入口；校验可委托具体策略，不承载运行态 |
| RssRouter（新，包内） | 共用规则决策、日志、内部可信转发识别与 TCP/UDP 路由编排 |
| RssUpstreamManager（新，包内） | 每 generation 上游集合、选择、能力/健康、权重、亲和、连接池/Facade 生命周期；将 UpstreamSnapshot 迁至其内部或直接作为 generation-owned 实例 |
| RssTransportPolicy（新，包内） | 合并 RssPortPolicy 与 RssClient.OutboundProfiles；编译端口策略和缓存实际 SocksConfig |
| RssTransport / net/rss/profile/RssProfile | 保留配置 DTO 与协议层不可变 profile，集中默认值与有效性校验 |
| RssDnsInterceptor | 每个 DNS 请求解析、ACL、缓存作用域、DNS 策略分派；上游候选选择委托 Manager |
| DdnsJob / LocalDdnsCommand | 仅本地命令模式；Job 拥有调度、IP 观察、防重入；命令执行可为 Job 内部类 |
| RssRuntime.RssRoutePlan | 删除；单个内部 UpstreamSupport 收入 ShadowServerRef |
| RouteAction | 若确认包外无调用可作为 UserRuleMatcher 内部枚举，否则保留原类型 |
| RssSupport | 保留共享网络常量及确有多方使用的 HTTP helper；bootstrap 可移至 Launcher；删除 Dynadot 专属 DdnsHttp |
| RssServer / RssRpcApp | 服务端角色、RPC 实现独立保留；核对现有认证与拒绝 raw 53 策略 |
| RssAuthenticator / ShadowUser / RssUserTrafficStore / RssClientHttpHandler | 保留认证、用户配置、统计持久化、管理界面边界；管理界面改为读取运行快照 |
| WowEndpointPublisher / WowEndpointRegistry | 保留发布与注册的不同生命周期 |

不强行合并 UserRule 与 UserRuleMatcher（序列化 DTO 与编译后的规则），不合并 AdaptiveTcpHandler/AdaptiveTcpStream、AdaptiveUdpFec/AdaptiveUdpReplication、RssDatagramCipher/Mac、Fragmenter/Compression。传输算法、wire framing、引用计数、认证和压缩不在此次重构范围。

主要路径：
- `util/rss/{RssClient,RssRuntime,RssServer,RssClientConf,RssDnsInterceptor,RssTransport,RssPortPolicy,RssAuthenticator,ShadowUser,RssClientHttpHandler,RssSupport,DdnsJob,LocalDdnsCommand,UserRuleMatcher,RouteAction}.java`
- `net/support/UpstreamSupport.java`、`net/socks/{Socks5Client,SocksContext,SocksProxyServer,SocksRpcContract}.java`、`net/socks/upstream/{SocksTcpUpstream,SocksUdpUpstream}.java`（仅必要的适配）
- `net/dns/{DnsRecordExchange,DnsQueryUpstream,DnsResolveCore,DnsResolverSupport,DnsServer}.java`（优先 RSS 局部接入，公共 DNS 改动须有独立回归）
- `src/test/java/org/rx/util/rss/`、`src/test/java/org/rx/net/dns/`、`src/test/java/org/rx/net/socks/`。

## 4. 详细设计

### 4.1 统一多上游管理，不降低功能

按 generation 建立 Manager，构建时一次性解析配置、权重、用户允许的 ID 集合、profile 兼容矩阵、上游实例与连接池标识。不同候选索引可保留预编译的 RandomList，但共享同一个 UpstreamSupport 实例与健康状态，不复制独立健康状态。权重配置和动态健康权重区分；所有索引通过同一更新入口同步，避免遗漏。

候选选择输入：用户、目的地址、协议/能力、已编译 transport policy、是否允许源地址亲和、当前 generation。选择顺序：用户许可集合 → weight>0 → 协议/profile 兼容性 → 能力健康 → 亲和或加权选择；不存在候选时执行明确失败策略。不得跨用户白名单、选择禁用上游或降级安全能力。保留现有普通数据面 fail-open（若配置允许）语义，DNS PROXY 仍仅允许同一许可集合中的远程上游重试。

能力至少区分 TCP、UDP、ADAPTIVE_UDP、RPC、DNS（内部可区分 DNS_TCP、DNS_UDP 或以 DNS 查询协议参数派生）。RPC 健康不能代替 SOCKS5 DNS 健康，普通 TCP/UDP 流量失败不能无条件使全部能力失效。保留主动 RPC 探测；标准 SOCKS5 用已有连接成功/失败被动反馈，是否增加低频探测需根据成本测试决定。保持上游权重和用户绑定、源地址 TTL、无状态端口例外（含 53）行为。

| 上游 | 普通数据面 | DNS |
|---|---|---|
| RSS Server | 现有私有 carrier 与 profile | RPC |
| SOCKS5（无 rssEndpoint） | 标准 CONNECT / ASSOCIATE；仅兼容的普通流量 | 同一 SOCKS5 上游转发 DNS |
| SOCKS5 + RSS Endpoint | 现有嵌套 RSS carrier | 经外层 SOCKS5 到 RSS RPC |
| UDPClient | 现有固定 TCP/UDP 映射及限制 | RSS RPC |

DNS 能力与普通数据 profile 不完全等价：例如 TCP DNS 可经 SOCKS5 而无需增强载体，但用户上游配置的现有兼容性校验仍保留，不得借 DNS 路由绕过许可。所有上游都可同时配置，但不保证某一用户/profile 的每个上游都可用。

### 4.2 DNS 53 修复

保留 RssRuntime.firstRoute 的拦截入口，先执行现有目的地址级 BLOCK，再在 DNS 请求内容中读取 question name/type/class 执行域名规则。使用当前 generation 的认证用户、原始可信来源和用户级候选集合，确保热更新用户删除时拒绝请求。DIRECT 使用现有直连 resolver；BLOCK 返回 REFUSED；PROXY 从 Manager 选具备 DNS 能力的上游。

- RSS/嵌套/UDPClient：保留现有 resolveHost 与完整记录 RPC 查询语义（以及服务端 ACL、fake endpoint 恢复行为）。
- 标准 SOCKS5：必须使用现有标准 SOCKS 客户端或上游传输，通过原始目标 DNS endpoint 发起 TCP CONNECT 或 UDP ASSOCIATE，完整转发 DNS question/response，不用 SOCKS CONNECT 域名成功来伪造 DNS 答案。现有 DNS 解析框架可重建请求，但应尽可能保留 ID、QTYPE/QCLASS、EDNS/DO/CD 等有意义的语义；不支持的请求明确拒绝，不伪造 DNSSEC 状态。
- UDP 不支持、超时或响应 TC 时，可在总 deadline 内经同一 SOCKS5 上游 TCP 53 重试；TCP 两字节长度前缀必须正确处理。远端 DNS 地址与配置 resolver 的选择要明确：显式 53 代理优先原始请求目的地址；内置 DNS 使用配置的远程 resolver 地址，禁止把 directServers 当隐式回退。上游 resolver 必须可远程访问；避免将 RSS 内置 DNS 自身地址再次送入代理造成递归。
- 响应检查 ID、question、来源/关联、长度、RCODE，保持 NXDOMAIN 与 NODATA 区别；按现有 EDNS 限制响应、设置 TC 并允许 TCP 重试。验证 A/AAAA/CNAME/TXT/MX/SRV/HTTPS/SVCB 等；非 A/AAAA 不得跳过远程路径。
- 全部许可的远程上游不可用返回 SERVFAIL；不自动使用系统 DNS、本机 UDP 53 或 directServers。只允许有限次重试，不能对每个 DNS 请求探测所有上游或并发广播。
- 内置 DnsServer 也使用同一 Manager 的 DNS 分派能力；当前公共 DnsResolveCore 的 A/AAAA interceptor 接口不足以覆盖所有记录，应补充 RSS 专用 full-record exchange hook 或等价适配。不得让空列表禁用拦截后意外直连。内置 DNS 没有 SS 身份时使用明确的默认 ACL/默认上游作用域，不冒充用户。
- 区分用户 DNS 与启动/控制面 bootstrap DNS：解析上游主机名及本机基础设施可保留明确的独立 bootstrap resolver，避免启动环路；不作为 PROXY DNS 失败回退。内置 DNS 的 hosts/本地特例继续作为明确策略，并先执行授权判断。
- 缓存按 generation、用户/策略、来源（规则依赖时）、routeId、resolver、qname/qtype 以及影响结果的 flags 分区。现有每 generation 4096 条有界缓存原则保留；正确处理正负 TTL、避免跨 peer/用户污染；不能缓存 SERVFAIL 为 NXDOMAIN。RPC 地址结果缓存可继续复用双栈列表；标准 SOCKS5 wire response 缓存须避免混用类型、ID 和 flags。避免叠加无界缓存。
- 优先复用现有连接池、UDP association 与 TCP DNS 会话，按上游身份、目标 resolver、generation 隔离。限并发、超时、资源清理和 ByteBuf 所有权必须明确；不在 EventLoop 上阻塞。DNS 任务沿现有网络 scheduler/有界 in-flight 路径执行，不引入每请求线程或独立 DNS 进程。

### 4.3 路由职责统一与 SS 单元素池删除

```text
外部 SS -> 解密/身份识别/限速 -> RssRouter
    DIRECT(非53) -> SS 直连快路径
    BLOCK -> 拒绝
    PROXY / DNS53 -> 唯一的本地 RSS SOCKS 连接
独立 SOCKS 入口 ------------------------> RssRouter
    DNS53 -> RssDnsInterceptor -> Manager
    普通代理 -> RssUpstreamManager -> 多个外部上游
```

先将四个回调的公共判断、日志及分派收口；保留 TCP/UDP 不同连接实现，不强行做通用 handler。将 RssRoutePlan 单元素 RandomList 替换为 ShadowServerRef 中的唯一 UpstreamSupport 和必要的 endpoint/signature；移除 SS 层亲和选择及无意义的 TTL 状态，但保留 RSS SOCKS 层全量加权/亲和。

进一步消除跨层重复匹配仅在可信内部传递可行时实施：已验证决策须绑定认证用户、原始 src IP/port、目的地址/port、协议和 generation，不接受外部可伪造标记；配置变更、标记缺失、用户撤销或目标变化须重新校验。核对 LocalAddress 与 loopback 两种入口及 UDP 上下文传播。若无法安全携带上述信息，保留二次校验，优先安全。DNS 必须根据 question 再匹配，不把目的 DNS 地址的规则决策直接当成域名规则。

### 4.4 生命周期与热更新收口

RssClient 保留配置源、启动和进程信号转发；将静态 rssConf、nameserver、RRP、HTTP、定时任务等运行状态逐步迁到 RssRuntime（对外兼容入口仅转发）。RssRuntime 以不可变 RuntimeGeneration 为路由读路径的单一发布点；服务资源和事务暂存分开，不能把全部 mutable resource 塞入不可变 DTO。

每次 reload：validate/prepare 新配置与新 Manager → 准备 DNS/SS/RRP/NodeRegistry 等受影响资源 → 发布 generation → 完成必要提交 → 旧 generation 排空并回收。端口独占资源必须保留现有 detach/restore 行为；失败恢复旧配置、认证、DNS、监听、任务和 generation，防止部分发布。旧连接、DNS in-flight、连接池 lease 仍由旧 generation 持有，直到完成或有限 deadline；close 与 retain/release 竞态需专项测试。避免热路径全局锁。管理页面读取一致快照，不直接访问过期静态字段。NodeRegistry、Nameserver、Rendezvous、RRP 的既有生命周期顺序不改变。

### 4.5 传输策略收口

RssProfile 保留 plain/daily/weak/game 枚举及现有 negotiated ID/wire 兼容；RssTransport 保留用户配置、继承与默认值。将 RssPortPolicy 与 OutboundProfiles 合为 RssTransportPolicy（可用私有 PortPolicy 子类型），统一端口合法性、53 保留、保护/旁路互斥判断，按协议分开编译。SocksConfig 的通用端口合法性工具继续复用，服务端仍保留自己的强制保护检查。

每 generation 预构建用户/默认 profile 及 PROTECTED/BYPASS/DEFAULT 配置、共享等价 SocksConfig 缓存；cache key 覆盖所有影响 transport 的字段（MTU、hop、security、handshake、egress 等）。不得在每次查询/数据包深拷贝或排序端口列表。保留标准 SOCKS5 与私有增强模式的兼容过滤，不降低安全标志。

GAME 端口跳跃：修正默认禁止跳跃，建议显式 udpHop=true 也作为配置错误而不是悄悄开启；这是相对于旧默认行为的有意变更，需迁移说明与 profile 组合测试。不得顺带改 FEC、压缩和加密 wire 格式。现有 FAST 安全默认、显式启用/缺少密钥拒绝启动的要求继续作为验收约束；RPC 保护实际开关需独立审计，本计划不声称已解决此前安全问题。

### 4.6 DDNS 与小类精简

按既定方向删除 Dynadot provider 调用链：RssClient.setDDns/getDDns/dynadotSign、DdnsJob.Provider/DomainUpdater、RssSupport.DdnsHttp 及仅 provider 使用的配置/校验。保留本地 IP 观测（优先有效 peer observation，明确 HTTPS observer fallback）、命令执行、防重入、超时、进程树清理、无敏感日志。DdnsJob 接管定时任务的启停与重载，LocalDdnsCommand 可作为内部类；删除旧 provider 环境变量前核对脚本兼容，迁移说明明确保留或弃用的变量。旧 provider-only 配置建议显式启动校验失败并提示迁移到本地命令，而不是静默停止更新。保留 WowEndpointPublisher/Registry 各自角色。

RouteAction 内部化、RssSupport bootstrap 移至 Launcher、合并重复 socket 基础配置仅在确认调用与兼容后进行。不同入口的超时、DNS mode、加密要求不得被错误统一。不要新增只有一两个转发方法的 manager，也不要把 RssClient/RssRuntime 合成近四千行巨型类。

## 5. 实施顺序与独立提交

计划 commit 与代码 commit 分开；每步先审查调用与测试，尽可能验证后提交，失败再追加 fix commit。

1. `refactor: simplify rss local ingress upstream`：删除 SS 单元素池，保留外部多上游；补 SS TCP/UDP、热更、源亲和测试。
2. `refactor: consolidate rss upstream management`：提取 Manager、统一能力选择和健康索引，保持现有行为及 generation 所有权。
3. `fix: route rss dns through standard socks5 upstreams`：实现显式 53 和内置 DNS 的多类型支持及 fail-closed；该 P1 故障优先于无关外观重构。
4. `refactor: unify rss routing decisions`：四个回调公共逻辑；可信上下文复用作为独立、可测的后续小提交，无法证明安全时保留二次判断。
5. `refactor: consolidate rss transport policy`：合并端口校验与编译，保留 profile/配置缓存；GAME hop 修复另作 fix commit。
6. `refactor: centralize rss runtime ownership`：逐项迁出静态运行资源，保持热更事务、排空、关闭。
7. `refactor: simplify rss ddns to local command`：删除 provider、收口 Job 生命周期及迁移说明。
8. `refactor: simplify rss internal helpers`：可选，确认无外部依赖再内部化小类。

不自动合并 master、不 squash、不改 Actions workflow。可按故障修复独立 PR 交付步骤 1–3，再做后续清理。

## 6. 兼容性影响

- 外部 SS 客户端与标准 SOCKS5 协议、认证、现有用户上游列表、weight、TTL、route 规则、RSS 私有 wire 均保持兼容。
- 明确行为变化：标准 SOCKS5 DNS PROXY 从 SERVFAIL 改为远程解析；内置 DNS 无许可远程上游不再隐式直连。用户需配置可用远程 DNS resolver；DIRECT 与明确 bootstrap 不受限制。
- 混合配置仍按 profile 兼容性过滤；不承诺 enhanced 流量能跑在裸 SOCKS5 上。
- GAME 默认/显式 hop 行为变更及 Dynadot 配置废弃单独说明，避免混入 DNS 修复；旧部署升级前检查 YAML 和本地脚本。
- Java 8/17 等实际仓库 CI JDK 矩阵保持，新增代码不引入不受支持的 API；若本地命令进程树清理依赖平台能力，保留现有安全限制。

## 7. 性能目标与测量

- 无额外数据面网络 RTT、无额外 SS 到本地 SOCKS hop；DNS 远程查询的 RTT 是必要代价，优先 UDP、缓存、已有连接池复用。
- 不新增全局 synchronized、EventLoop 阻塞、无界队列/缓存、无 deadline 等待或每请求线程；对象预编译，路由热路径不重复创建配置。
- 比较 baseline/新分支：TCP/UDP 吞吐和 PPS、连接建立 p50/p95/p99、DNS 冷/热缓存延迟与失败率、CPU、RSS memory、分配率/GC、FD 和 ByteBuf 泄漏；记录实际 wire bytes。单核 768 MiB 容器，plain/daily/weak/game 分别测；弱网及 GAME 冷/热启动均覆盖。
- 不凭静态代码推断具体性能提升百分比；建议非 DNS 数据面在同环境重复测试中无明显回归，若吞吐或 p99 回归超过 5% 作为调查阈值而非已有实测结果。DNS 缓存命中不应新建连接；连续 reload/故障后池和 in-flight 应回到有界稳态。

## 8. 风险与防护

| 风险 | 防护 |
|---|---|
| DNS 泄漏或递归死循环 | PROXY fail-closed；明确 bootstrap；本地/远程路径抓包；测试远程故障 |
| 混合上游绕过用户 ACL 或安全 profile | 同一许可集合、能力过滤、generation 绑定，不跨用户 fallback |
| 可信路由标志伪造、原始来源丢失 | 仅内部可信连接传递并绑定所有上下文；缺失重新判断 |
| DNS 缓存污染、错误响应 | 分区键、响应校验、记录/flags/TTL 处理，有界缓存 |
| 连接池混用或旧配置资源提前关闭 | generation 隔离、lease/in-flight 排空、有限 deadline、故障注入 |
| SOCKS5 UDP 不支持、TCP DNS 半包 | 同 peer 有界 TCP fallback、长度解码、正确 timeout/close |
| EventLoop 阻塞、线程饥饿、ByteBuf 泄漏 | 复用网络调度器、限制并发、资源所有权及压力测试 |
| 端口独占 reload 失败 | 保留原事务和 restore 路径；逐项故障注入 |
| 删除 Dynadot / GAME hop 影响部署 | 独立 commit、明确配置迁移与验证，不无声改变语义 |
| 公共 API 兼容 | 调用点搜索、保留必要 facade；传输层不无关重构 |

## 9. 测试验证与验收

现有测试优先复用：RssReviewFixesTest（mixed RSS/standard SOCKS5 compatibility、passive health、DNS live reload/in-flight drain）、RssClientUserRouteTest、RssClientWeightedRoutingTest、RssRound3ConfigAndAuthTest、RssRuntimeNodeServiceIntegrationTest、DdnsJobTest、SsUserBandwidthIntegrationTest、Socks5ClientIntegrationTest、SocksUdpRelayHandlerTest、DnsServerIntegrationTest、DnsOptimizationTest、DnsRecordExchangeTest、DnsTcpPortMuxHandlerTest、SocketsInjectDnsLocalTest。测试名或入口以实施分支实际代码为准。

新增/扩展矩阵（使用本地可控 fake DNS、SOCKS5 TCP/UDP server 和 RPC peer，不依赖公网 DNS）：

| 场景 | 验收 |
|---|---|
| 仅标准 SOCKS5，一个及多个 peer；显式 UDP/TCP 53 | DNS 经过 SOCKS5 到测试远端；正确 ID、类型与响应；本地 resolver 零调用 |
| 标准 SOCKS5 不支持 UDP | 同 peer TCP 53 受控回退，所有通道关闭/归池 |
| RSS、嵌套 SOCKS5+RSS、UDPClient | RPC 行为不回归；私有 raw 53 拒绝保持 |
| 混合上游、不同权重、weight=0、用户指定多个 ID | 全部兼容候选可参与，禁用/不兼容/不许可 peer 永不选中；权重统计与 TTL 语义保持 |
| DNS 只具备部分能力、peer 宕机/恢复 | 能力隔离、有限远端 failover；全失败 SERVFAIL，零直接 DNS |
| BLOCK/DIRECT/PROXY；内置 DNS A/AAAA 及非地址记录 | BLOCK 拒绝、DIRECT 明确本地、PROXY 远端；hosts/bootstrap 特例单独验证 |
| NXDOMAIN/NODATA、TC、EDNS、错误 ID、畸形响应、DNS TCP 分包 | 响应语义正确、错误有限失败，不缓存污染 |
| 用户/上游/规则热更、用户移除、DNS 进行中 reload、端口冲突 | 新请求用新代，旧资源按期排空，失败恢复，缓存不串代 |
| SS 直连与内部 SOCKS、外部 SOCKS；TCP/UDP 及来源规则 | 结果一致，保留 SS DIRECT 快路；外部伪造标志不得跳过 ACL |
| plain/daily/weak/game + 端口保护/旁路 + 各上游 | 原有合法组合不回归；非法配置拒绝；GAME 无 hop |
| 本地 DDNS 命令、IP 变化、失败、超时、reload/close | 不调用 Dynadot；防重入、无遗留进程；迁移提示明确 |
| 单核压力、持续 reload、断连、超时 | FD/线程/池/缓存有界，Netty leak detection 无新增泄漏 |

先读取实际 pom、CI 配置及测试运行要求，在独立分支运行仓库已有 Maven 命令；例如 `mvn -pl rxlib -am test` 仅为待核实的候选命令，不能当成已执行结果。按实际 workflow 运行相关 JDK 和完整回归；push 后查询精确 commit 的 Actions run/job/step；失败分析关键日志并追加修复 commit。文档提交不代表实现测试通过，无 PR 或未触发时明确报告。不绕过测试。

## 10. 回滚方案与交付边界

- 仅在 AI 分支小步提交，不直接写 master；保留完整 commit 历史，不自动合并。
- 若某阶段失败，按逆序 revert 对应代码 commit，避免影响前面已验证的独立修复；涉及依赖的阶段一起回滚。
- DNS 修复不建议通过全局关闭 AOP、放开私有 raw 53 或 PROXY 本地 fallback 来回滚；紧急恢复旧版本须明确原有标准 SOCKS5 DNS 故障，改用已验证兼容的 RSS RPC upstream 或明确的 DIRECT 策略（仅用户认可的域名）。
- GAME/DDNS 行为变更分别提交，可按部署需要单独 revert，并恢复匹配版本配置。
- 热更失败按旧 generation 原子恢复，保证已建立连接和正在处理的查询安全排空。

本次决策中，新类名称、Manager 内部候选索引组织、DNS UDP/TCP 适配细节、GAME 显式 hop 拒绝策略、DDNS 旧配置失败提示均为计划建议；实现前通过调用链与兼容性测试验证。当前无真实部署抓包、无代码变更、无性能数据或实现 CI 结论。最终交付需给出分支、计划路径、文件、commit、Actions 结果、遗留风险及 PR/合并建议。
