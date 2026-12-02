# RSS DNS 缓存统一与简单后台刷新计划（V2 精简版）

> 2026-12-02；源码基线 [3dcad77](https://github.com/RockyLOMO/rxlib/commit/3dcad77c8ceef95e1d673c12bc48511faadf0bbb)。本版替代 [V1](https://github.com/RockyLOMO/rxlib/blob/a2988793b25e5645e1b98f59ac59abc092b30c5f/docs/plan/20261202-rss-dns-cache-background-refresh.md) 的复杂调度方案。
> 承接 [DNS 路由重构](20261130-rss-dns-routing-refactor.md) 和 [weak 性能专项](20261202-rss-weak-performance-and-transport-core-consolidation.md)，P1。
> 用户确认：使用 rxlib 自带定时任务与线程池；后台只需一个定时任务慢慢刷新，不考虑 CPU 资源监控，不追求冷域名覆盖率；当前查询就是正常前台 DNS 查询，解析成功写缓存。仅主动维持热域名，冷记录自然到期/淘汰。

## 1. 当前实现与问题

- [DnsResolverSupport.java L235–287](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/net/dns/DnsResolverSupport.java#L235-L287)：通用 DNS MEMORY 使用 MemoryCache；PERSISTENT/HYBRID 均使用 H2StoreCache，第三个构造参数分别 1/2 为写入 stripeCount，不是缓存层数。
- [H2StoreCache.java L528–577](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/core/cache/H2StoreCache.java#L528-L577)：L1 MemoryCache + L2 H2；L1 默认容量由 DNS maximumSize（4096）传入。是否实际启用缓存取决于 interceptor/response cache 配置；HYBRID 是默认存储模式，不代表所有请求必然进入缓存。
- [RssDnsInterceptor.java L58–61](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/util/rss/RssDnsInterceptor.java#L58-L61)：RSS 有地址列表和 wire response 两个独立 MemoryCache，各最多 4096 条，没有自己的 L2。这两份缓存不是 L1/L2。
- [RssRuntime.java L100–101](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/util/rss/RssRuntime.java#L100-L101)、[DnsResolveCore.java L51–56](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/net/dns/DnsResolveCore.java#L51-L56)：RSS queryHandler 绕过通用 response cache。原生 DNS 有命中时 prefetch 和 serveExpired，RSS 自己的缓存未接入。RSS 地址 RPC resolveHost 返回列表无真实 TTL，默认 dnsTtlMinutes=600；wire cache 到期直接删除。

## 2. 默认配置

| 功能 | 通用 DnsServer | RSS |
| --- | --- | --- |
| prefetch | false | true |
| prefetchThresholdPercent | 10 | 10 |
| serveExpired | false | true |
| serveExpiredReplyTtlSeconds | 60 | 60 |
| serveExpiredTtlSeconds | 86400（24h） | 86400 |
| serveExpiredClientTimeoutMillis | 1800 | 1800 |
| RSS 负缓存 | — | 5s 上限 |
| SERVFAIL / timeout 结果缓存 | 不缓存 | 不缓存 |

- 保留原有开关与配置覆盖；RSS 专属默认值不要修改全局 RxConfig.INSTANCE，显式 false 必须生效。两项都关闭时不启动 DNS 背景刷新。
- 现有 10%、24h、1800ms 作为默认；过期回复 TTL 调为 60s（用户要求）。通用 DNS 负缓存沿用现有协议行为，不扩大 RSS 负缓存策略。
- 取消 V1 的 CPU/ResourceWatchman 监控、专用线程池、令牌桶、每上游限额、优先队列、时间轮/堆、冷任务公平性、复杂热度评分与全量覆盖目标。只保留正常网络超时、单 key 合并和后台最多一个在途任务的必要保护。

## 3. 缓存统一：复用现有 L1/L2，不新增第三层

- [ ] DnsResolveCore、DnsServer、RssDnsInterceptor 使用公共 DNS cache/entry/loader 实现，复用 DnsResponseCacheEntry、DnsRecordExchange、MemoryCache、H2StoreCache。RSS 保留路由、用户、ACL、目标解析及上游适配，不再维护独立的 List<InetAddress> 与 wire 两套缓存算法。
- [ ] MEMORY 使用 L1；HYBRID/PERSISTENT 使用现有 H2StoreCache（L1 内存 + L2 H2）。前台 L1 miss 按原有存储配置查 L2，命中后按现有 L1 晋升机制恢复。不要新增缓存层或全量扫描 H2。建议保持 RSS 原有 MEMORY 默认，支持复用现有 storage 选项显式启用 HYBRID/PERSISTENT，不擅自默认写盘；如确需变更默认存储，单独确认。
- [ ] 后台候选只来自 L1 内仍有近期真实访问的正记录；L2 是可选的持久化/冷记录层，不主动遍历/预热/刷新。若 H2StoreCache 缺少 L1 只读遍历入口，仅增加必要的轻量 API，不能用 entrySet() 全量查数据库。容量、过期清理沿用现有缓存实现。
- [ ] 缓存完整 RRset/响应、真实上游 TTL、rcode、freshUntil、retainUntil、必要访问元数据；优先使用已有 queryDnsRecord RPC 或补齐 TTL 返回结构。核对服务端真实 TTL、CNAME/AAAA、ACL 与 fake endpoint；不要把 dnsTtlMinutes=600 当成真实上游 TTL。旧 resolveHost 兼容路径无法提供真实 TTL 时明确保守策略，不冒充真实 TTL。
- [ ] 新鲜记录返回每条 RR 的剩余 TTL，不重置为原 TTL；过期成功记录最多保留 24h，允许 stale 回复 TTL=min(60s, 剩余保留期限)。返回 stale 或刷新失败不延长 freshUntil/retainUntil；正常新解析成功才更新。
- [ ] 保留 A/AAAA、NODATA/NXDOMAIN、SOA、qtype/qclass、flags 的真实语义。RSS 负缓存最多 5s，wire 无有效 SOA 不缓存；TTL=0 不缓存。有效否定响应替换对应旧正记录；SERVFAIL/网络失败不覆盖上次成功结果，BLOCK/ACL 失败不能用 stale 绕过。

## 4. 前台正常查询（不走后台队列）

| 状态 | 处理 |
| --- | --- |
| fresh hit | 立即返回，上游剩余 TTL；记录真实访问 |
| miss | 正常前台查上游，成功写缓存 |
| expired hit | 正常查上游；成功更新，暂时失败或达到现有等待期限时返回上次成功记录（若仍可用，TTL≤60s） |
| 同 key 已有在途请求 | 复用现有 promise/single-flight，不能因后台在途而无限等待；前台仍遵守自身 deadline |
| 无有效历史且解析失败 | 返回实际错误，不缓存 SERVFAIL |
| 明确 NXDOMAIN/NODATA | 返回真实否定响应，不回退历史地址 |

前台无需排队提升权重，也无需独立的优先级调度器。它直接使用现有 DNS/网络执行路径，成功写缓存。背景刷新不替代前台，不阻塞其他 key 的正常查询。若后台与前台恰好同 key，复用已有请求合并机制；不得在同一线程池里同步等待自身提交的子任务造成死锁。

## 5. 一个定时任务，慢慢刷新热域名

直接复用 org.rx.core.Tasks.schedulePeriod / WheelTimer 和 rxlib 已有线程池/网络执行器。建议初始周期 1000ms，每次最多选择 1 条记录，后台最多 1 个在途查询；前一条未完成则跳过本 tick。不需要累积任务队列，也不补刷错过的 tick。

热度仅基于前台真实访问。建议每条 entry 记录 lastAccessAt 和饱和访问计数，或直接复用现有 L1 热记录能力；候选规则保持简单（例如近期访问且至少重复访问一次，建议近期窗口 30min，参数可调）。后台写入不算访问，不让冷域名靠自刷新维持热度。扫描只限有界 L1，允许小批/游标轮询以减少每次工作量；在可见候选中优先最近/常用域名及已过期记录。没有候选即返回。

```text
Tasks.schedulePeriod(refreshTick, 1000)
    if backgroundInFlight: return
    entry = selectOneEligibleHotL1Entry()
    if entry == null: return
    submitToExistingPoolOrAsyncLoader(entry)
    onCompletion:
        if generation/key still valid and valid response:
            updateCache()
        else:
            keepLastSuccessfulRecord()
        clearBackgroundInFlight()
```

以上仅伪代码；实际使用 Tasks 与现有网络调度 API 的生命周期/拒绝语义，异步 DNS 不需要再套一层线程池。定时器不执行阻塞网络 IO；不能新增专用线程或同步等待任务。

- [ ] fresh 正记录在最后 10% TTL 区间可由后台主动刷新，无需新的 DNS 查询；即使没刷新到也允许自然到期。
- [ ] 已过期且仍可用的热正记录在 serveExpired=true 时由后台尝试恢复，即使没有下一次查询。暂时失败保留历史，简单设置下一次可尝试时间（建议 30s），避免每秒连续打同一失败域名。成功按新 TTL 重新安排；背景不更新 lastAccessAt。
- [ ] 热记录失去近期真实访问后停止主动刷新；冷记录不保证覆盖、不保底配额、不为了赶 TTL 增加速率。冷记录可自然过期/淘汰，若配置 L2 则依现有保留期限清理，不永久保存。
- [ ] 背景任务只在 prefetch 或 serveExpired 开启时启动；同一 RSS runtime 共享一个任务（内置 DNS 与 53 拦截不能各起一套），独立通用 DnsServer 若显式开启也复用同一机制。关闭/热更新时取消旧任务并按 generation 拒绝迟到结果；不重复注册。
- [ ] 资源边界：L1 容量按现有配置，背景一个在途任务，无待刷新大队列、无 CPU 监控、无专用调度系统。1000ms、30s、30min 均为建议起始值，并非用户指定的硬参数。

## 6. 路由与安全不变

- [ ] 沿用 DNS 路由计划的 cache key 隔离：generation、用户/策略、必要来源、DIRECT/PROXY、routeId/resolver、qname/qtype/qclass、影响结果的 flags。背景刷新前校验当前 generation 与合法路由，PROXY 不允许失败后改走 DIRECT；合法 failover 使用正确 scope 写缓存。
- [ ] 记录已淘汰、用户删除、ACL/BLOCK、上游撤销/weight=0、配置更新时停止旧任务；旧请求不得覆盖新 generation/新版本。不要持有请求 ByteBuf、旧 runtime 或 channel 作为定时任务状态。
- [ ] 复用现有单 key promise、DNS 响应验证、RPC/标准 SOCKS5 loader、超时及能力健康机制。所有失败、任务拒绝、close 路径清理 in-flight；不得缓存伪造响应、把 SERVFAIL 当 NXDOMAIN 或将过期 DNSSEC 结果宣称已验证。静态 hosts 不参与后台刷新。

## 7. 实施与验收

| 阶段 | 内容 |
| --- | --- |
| D1 | 公共缓存复用、真实 TTL/rcode、RSS 默认开关、前台查询及过期回退 |
| D2 | 一个 Tasks 周期任务、热 L1 候选、慢速刷新、简单失败冷却 |
| D3 | 删除重复 RSS 缓存，路由/ACL/reload/close 回归，双 JDK 测试 |

验收重点：

- 普通 DnsServer 默认无后台刷新；RSS 默认两项开启，独立开关有效。MEMORY/HYBRID/PERSISTENT 使用现有存储层，RSS 不默认增加磁盘开销。
- 前台正常解析有结果写缓存；fresh TTL 衰减；失败可返回上次成功记录，stale TTL≤60s，不延长最大保留期限；真实否定与故障区分。
- 热域名快到期及已过期能在无人继续查询时由后台刷新；冷域名不主动续订。后台一次最多一条，未完成跳过，不补刷，不扫描 L2；1000 条同时到期也不突然提交大量任务。
- 前台与后台同 key 合并、其他 key 前台不排后台队列；错误/超时/线程池拒绝不留永久 in-flight；无死锁。
- 内置 DNS/TCP/UDP 53、RSS RPC/nested SOCKS5/UDPClient/标准 SOCKS5、DIRECT/PROXY/BLOCK 与热更新隔离正确，抓包无 DNS 泄漏；JDK8/21 无泄漏。
- 在 1 vCPU / 768 MiB mixed weak 业务下记录基础 CPU/内存及刷新次数用于验收（不是运行时控制机制），确认无突发调度与资源回归。冷域名刷新率不作为门槛。

更新 docs/reference/net/dns.md、docs/rss-transport.md 及 test-benchmarks/roadmap，记录真实实现与默认值。V2 以简单、易维护为主，不新增依赖，不实现 V1 的复杂调度和 CPU 自适应。仅文档修订，未修改 Java 或运行测试。
