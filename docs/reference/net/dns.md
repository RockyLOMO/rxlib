# DNS 模块 (org.rx.net.dns)

提供基于 Netty 的非阻塞 DNS 解析能力，包含 DNS 客户端及本地 DNS 代理服务器功能。这在高性能网络中用于替换 Java 默认的阻塞式 `InetAddress.getByName` 调用。

## 核心类介绍

- **`DnsClient`**:
  高性能非阻塞 DNS 客户端，基于 Netty 提供的 `DnsNameResolver` 构建。支持自定义上游 DNS 服务器配置，并共用 hosts 与 interceptor 逻辑。

- **`DnsServer`**:
  基于 Netty `DatagramChannel` 构建的 DNS 服务器端。可以接收本地发出的 UDP DNS 查询请求并进行代理转发、本地缓存或劫持拦截。

- **`DnsHandler`**:
  `DnsServer` 中的 Netty 管道处理器，负责处理 DNS 解析的上下游路由逻辑，将 DNS 报文解码并分发到真正的解析流程中。

- **`DnsMessageUtil`**:
  辅助构建和解析 DNS 报文（`DnsQuery`, `DnsResponse`）的工具类。

## RSS 查询延迟与请求合并

`rxlib/src/main/java/org/rx/net/dns/DnsServer.resolveCachedWire` 对接 `util/rss/RssDnsInterceptor`。诊断开启时，`rx.dns.cache.lookup.ms` 区分新鲜命中和未命中，`rx.dns.flight.ms` 以 `role=leader` 记录前台取数及缓存写入，以 `role=waiter` 记录跟随者等待。每次完成产生一条样本，标签不含域名。单个冷 key 的 16/32 并发批次由 `RssDnsRpcTransportTest` 同步发起，记录最后一份回包耗时、实际 RPC 次数，并验证热命中、ID、TTL、RCODE 与地址。

`RssDnsInterceptor.fetchProxyFresh` 先建立同一截止时间，`rx.dns.proxy.select.ms` 计候选选择，`fetchViaRpc` 的 `rx.dns.rpc.query.ms` 包含[客户端 RPC 阶段](rpc.md#限时借用与分段排查)和应答校验。服务端 `RssRpcApp.queryDnsRecord` 的 `rx.dns.rpc.resolve.ms` 只计本机 DNS 交换及其缓存。两端按同一负载分组看分布，不用两机时间戳算延迟。

## 核心特点

| 特性 | 说明 |
|------|------|
| **双协议支持** | 同时监听 TCP/UDP，使用 Netty 内置编解码器 `TcpDnsQueryDecoder` / `DatagramDnsQueryDecoder` |
| **hosts 权重负载** | 支持 `enableHostsWeight` 模式，相同域名多 IP 时按权重分配，返回 1-2 个 IP |
| **解析拦截器** | `DnsResolveInterceptor` 接口支持自定义解析逻辑，可对接外部服务（如服务发现） |
| **防缓存击穿** | `resolvingPromises` 按域名与记录类型合并并发解析，防止缓存穿透（thundering-herd） |
| **上游响应缓存** | `DnsServer` 对 raw upstream DNS query 增加 response cache，支持 fresh 命中、serve-expired 与 prefetch |
| **缓存后端** | 默认 `hybrid`。`persistent` / `hybrid` 用 `EntityDatabaseImpl` + `H2StoreCache`；`memory` 只留在内存 |

## 本地解析与缓存配置

`DnsClient` 与 `DnsServer` 共用 hosts、interceptor、熔断和 interceptor cache 逻辑。解析顺序为：

1. hosts 本地命中直接返回。
2. interceptor cache 命中直接返回。
3. interceptor 未命中时异步解析，并按域名/记录类型合并并发请求。
4. interceptor 返回 `null` 时继续走上游 DNS。

`DnsServer -> queryUpstream -> upstream.query(question)` 与 `RssDnsInterceptor` 共用统一 DNS Core response cache（`DnsResponseCacheEntry` + `DnsResolveCore` + 每实例 `DnsCacheConfig`）：

1. cache key 使用标准化域名、记录类型和 record class（RSS 路由侧额外包含 generation、策略与 route scope 隔离）。
2. fresh 命中时用缓存快照按单调时钟衰减剩余 TTL 重新构造 `DnsResponse`，不会复用 Netty `ByteBuf`，并记录前台真实访问（用于热 L1 判定）。
3. `serveExpired=true` 且存在有效正记录 stale entry 时，上游失败或超过 `serveExpiredClientTimeoutMillis` 会返回 stale response（回复 TTL 取 `min(serveExpiredReplyTtlSeconds, 剩余保留时间)`，默认 `60s`）；返回 stale 或刷新失败绝不延长 `freshUntil`/`retainUntil`。
4. `prefetch=true` 或 `serveExpired=true` 时，启动**单一 `Tasks.schedulePeriod` 后台刷新任务**（默认 `1000ms` 周期、**最多 1 个在途刷新**、不补刷）：仅经 `MemoryCache`/`H2StoreCache.forEachInMemory` 扫描有界 L1 内存中的近期热正记录（窗口 `hotWindowSeconds=1800`、最小前台命中 `hotMinHits=2`），绝不遍历 L2 磁盘；后台刷新失败进入冷却（`backgroundFailureCooldownMillis=30000`），且后台写入不刷新 `lastAccessAt`；同时保留前台 fresh 命中后段触发的单 key 合并刷新。
5. 只缓存可深拷贝的 `DnsRawRecord`：自动跳过 `ttl=0` 的 EDNS0 OPT 元记录以正常缓存常规上游响应，同时**保留对 RFC 7871 EDNS Client Subnet (ECS) 的保守拒绝**（含 ECS 选项的响应绝不跨客户端共享缓存）。
6. 负缓存（`NXDOMAIN` / `NODATA`）：受 `negativeTtlCapSeconds` 约束（通用默认 `0` 不额外截断，RSS 默认 `5` 秒）且**永不进入 24h `serveExpired` 保留**；`SERVFAIL`/超时永不缓存、不覆盖既有成功记录。同 key 并发 single-flight 在上游返回不可缓存响应（如 `SERVFAIL` 或含 ECS 响应）时仍完整扇出交付所有等待者且绝不写回缓存；当 `serveExpiredClientTimeoutMillis == 0` 且冷未命中时不再人为截断等待至 1500ms。
7. `RssDnsInterceptor` 已移除重复的独立 `Answers` 缓存，直接复用统一 DNS Core 缓存与共享后台任务，并以独立每实例 `DnsCacheConfig` 默认开启 `prefetch=true`、`serveExpired=true`、`storage=MEMORY`、`negativeTtlCapSeconds=5`（不修改全局 `RxConfig.INSTANCE`；显式关闭生效）。RSS 代理 RPC 统一只调用 `queryDnsRecord(domain, type, tcp, token)`（已移除旧版 A/AAAA `resolveHost` 兼容回退与 `SocksRpcContract.queryDnsRecord` 默认实现），通过 `Remoting.withDeadlineNanos(deadlineNanos, ...)` 与单次查询共享总预算，并严格校验 `12..65535` 字节长度及 `DnsRecordExchange.validateWireResponse(...)` 后再回填本地 TXID；有效 RPC `SERVFAIL` 直接返回，坏包/异常在剩余预算内切换下一授权候选，绝不回落至本机 DNS。
8. `DnsClient.resolve/resolveAll` 目前不使用 rxlib response cache；它们仍由 Netty `DnsNameResolver` 自身处理 resolve cache。

系统属性配置（通用默认）：

```properties
app.net.dns.cacheEnabled=false
app.net.dns.prefetch=false
app.net.dns.prefetchThresholdPercent=10
app.net.dns.serveExpired=false
app.net.dns.serveExpiredTtlSeconds=86400
app.net.dns.serveExpiredReplyTtlSeconds=60
app.net.dns.serveExpiredClientTimeoutMillis=1800
app.net.dns.negativeTtlCapSeconds=0
app.net.dns.hotWindowSeconds=1800
app.net.dns.hotMinHits=2
app.net.dns.backgroundRefreshPeriodMillis=1000
app.net.dns.backgroundFailureCooldownMillis=30000
app.net.dns.interceptorBreakerOpenMillis=30000

# memory / persistent / hybrid，默认 hybrid（RSS 内置实例默认 memory）
app.net.dns.cacheStorage=hybrid

# memory 模式 maximumBytes>0 时按轻量估算字节限流，否则按 item 数限流。
# persistent/hybrid 模式复用 EntityDatabaseImpl + H2StoreCache，maximumSize 控制 L1 item 数。
app.net.dns.cacheMaximumSize=4096
app.net.dns.cacheMaximumBytes=0
```

`interceptorBreakerOpenMillis` 控制 DNS interceptor 在可恢复异常（连接断开、超时、IO 异常）后的临时冷却时间；设为 `0` 表示不打开该冷却 breaker。

A 与 AAAA 分开缓存。某一族没有答案时，interceptor cache 用 `negativeTtl`（默认 5 秒）记下空结果。空结果响应码仍是 `NXDOMAIN`，不是 `NOERROR/NODATA`。

`DoHClient.resolveHost` 先查 A 再查 AAAA。任一次查询返回 null，整次解析返回 null。`dohEnabled` 默认 false。

## 适用场景
- 在代理服务器或高性能爬虫等需要大量 DNS 解析的场景中，防止 DNS 解析阻塞 Netty 线程池。
- 构建本地防污染 DNS 缓存代理服务器。
- 本地开发 DNS 劫持/劫持测试。
- 配合 SOCKS5 实现智能 DNS 路由。
