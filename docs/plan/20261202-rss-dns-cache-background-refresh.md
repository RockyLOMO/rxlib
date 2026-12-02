# RSS DNS 缓存统一、提前刷新与过期记录平滑恢复计划

> 日期：2026-12-02；源码基线：[master 3dcad77](https://github.com/RockyLOMO/rxlib/commit/3dcad77c8ceef95e1d673c12bc48511faadf0bbb)。
> 承接 [RSS DNS 路由重构](20261130-rss-dns-routing-refactor.md) 和 [weak 性能与 Transport Core 收口](20261202-rss-weak-performance-and-transport-core-consolidation.md)。本计划为独立 DNS 专项，优先级 P1；不阻塞安全 P0，不重新引入 DNS 本地泄漏。
> 用户确认：通用 DnsServer 的提前刷新与过期记录恢复默认关闭，RSS 默认开启；有效记录使用上游实际剩余 TTL，过期记录在解析失败时短 TTL（60 秒）返回上次成功结果；提前刷新与过期记录重试均由后台定时任务调度，待刷新记录多时平滑慢慢刷，当前查询与常用域名优先。

## 1. 当前源码问题

| 位置 | 当前行为 |
| --- | --- |
| [RxConfig.DnsCacheConfig](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/core/RxConfig.java#L549-L586) | prefetch/serveExpired 默认 false；阈值 10%，过期保留 86400s，过期回复 TTL 30s，客户端等待 1800ms；已有 MEMORY/PERSISTENT/HYBRID 配置 |
| [DnsResolveCore L472–492](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/net/dns/DnsResolveCore.java#L472-L492) | fresh 命中接近到期才触发 prefetch；已有过期回退，但没有统一主动刷新队列 |
| [DnsResolveCore L593–635](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/net/dns/DnsResolveCore.java#L593-L635) | responseRefreshPromises 合并后台刷新，但直接提交 upstream.query，未统一所有前台 miss/后台刷新及平滑限速 |
| [RssRuntime L100–101](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/util/rss/RssRuntime.java#L100-L101) / [DnsResolveCore L51–56](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/net/dns/DnsResolveCore.java#L51-L56) | RSS 内置 DNS 使用 queryHandler，绕过旧 response cache/prefetch/serveExpired |
| [RssDnsInterceptor L58–61、L176–192、L257–280](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/util/rss/RssDnsInterceptor.java#L257-L280) | 两个独立 4096 条缓存；地址列表不带原始 TTL，使用 dnsTtlMinutes（默认 600 分钟）；返回空列表负缓存 5s |
| [RssDnsInterceptor L491–512](https://github.com/RockyLOMO/rxlib/blob/3dcad77/rxlib/src/main/java/org/rx/util/rss/RssDnsInterceptor.java#L491-L512) | wire cache 会衰减 TTL，但过期直接删除，无历史回退或预刷新 |

保留旧 DNS 路由、ACL、fake endpoint 恢复、上游选择、能力健康及热更新契约。上述是静态审查结果，不是运行测试结论。

## 2. 配置与最终行为

| 配置（建议复用原字段） | 通用 DnsServer 默认 | RSS 默认 |
| --- | --- | --- |
| prefetch | false | true |
| prefetchThresholdPercent | 10 | 10 |
| serveExpired | false | true |
| serveExpiredReplyTtlSeconds | 60 | 60 |
| serveExpiredTtlSeconds | 86400（24h） | 86400 |
| serveExpiredClientTimeoutMillis | 1800 | 1800 |
| negativeTtl | 5s | 5s |
| SERVFAIL/timeout 结果缓存 | 禁止 | 禁止 |

- 通用 DnsServer 未开启任一功能时，不注册后台刷新任务；cacheEnabled 与原有 storage 配置语义保持，不能因本轮强制打开缓存。
- RSS 内置 DNS 和显式 TCP/UDP 53 拦截共享一套按策略分区的缓存与调度；使用 RSS 专属有效配置默认启用两项功能，不修改 RxConfig.INSTANCE 全局值。允许显式关闭；热更新应识别未配置与显式 false。
- prefetch 与 serveExpired 可独立控制。仅 prefetch 开启时，提前刷新但不返回过期结果；仅 serveExpired 开启时，过期后允许恢复/后台重试，不提前刷新。两项都关闭时不产生后台请求。
- 60s 是过期回复 TTL 的默认值；不能延长实际缓存有效期或最大过期保留时间。接近 24h 保留上限时回复 TTL 不超过剩余可保留时长；若无可用时长则返回失败。
- 现有 24h、1800ms、10% 继续作为默认候选。用户指定的是默认开关与约一分钟过期 TTL；调度额度、热度算法、冷记录保留窗口属于待实测的实现建议。

## 3. 统一 DNS 缓存组件

建议在 org.rx.net.dns 中抽取 DnsCache、DnsCacheEntry（优先复用 DnsResponseCacheEntry）、DnsRefreshScheduler、DnsCacheKey、DnsQueryResult/DnsQueryLoader 等必要组件，类名可调整。不要复制现有 DNS wire parser 或新增依赖。

- [ ] DnsServer、DnsResolveCore、RssDnsInterceptor 使用同一缓存实现及同一刷新状态机；各自实例/namespace 按有效策略隔离。原有普通 resolver、Hosts、DoH、RPC、标准 SOCKS5 适配通过明确 loader 接入；Hosts 等静态记录不参与上游刷新。
- [ ] RSS 只负责用户身份、ACL、路由决策、上游能力与查询适配，提供可重放的规范化 query descriptor（不可持有请求 ByteBuf、Channel、旧 runtime 对象）；缓存管理 TTL、负缓存、历史成功记录、刷新队列、single-flight。
- [ ] 缓存保存完整 DNS RRset/响应语义（rcode、question、answer、authority、必要 additional、每条 RR TTL、存入时间），不用单独 List<InetAddress> 丢失 TTL。保留 wire 解析、ID 重写和 flags 校验；禁止复用带客户端 transaction ID 的可变共享响应。
- [ ] RSS 地址查询优先复用已有完整记录 RPC queryDnsRecord 或扩充必要的结果结构携带 TTL/rcode；核对服务端真实上游 TTL、ACL、fake endpoint 与 CNAME/AAAA 路径，不能只把本地固定 TTL 填进新结构。旧 resolveHost 兼容入口只做适配，不能以空列表混淆 NODATA/NXDOMAIN/SERVFAIL。若旧上游不能提供真实 TTL，明确兼容策略/保守有界 TTL 并记录，不宣称已尊重上游真实 TTL。
- [ ] dnsTtlMinutes=600 不再作为新的正常 RR TTL 的固定替代值；若保留为可选 TTL 上限/旧上游兼容项，需明确迁移语义及测试。有效缓存回复 TTL 应按每条 RR 的上游 TTL 衰减，不把剩余 TTL 重新设回初始 TTL。
- [ ] 保留 A/AAAA 的独立 qtype 与 CNAME/否定语义；NODATA 为 NOERROR 无所问 RR，不能统一伪造 NXDOMAIN。TTL=0 不缓存、不后台刷新。负缓存遵守 SOA 及现有最多 5s 的 RSS 策略；无有效 SOA 的 wire 否定响应不缓存。通用 DNS 的现有可配置/协议 TTL 行为在迁移时明确，不意外改变。
- [ ] 新的真实 NXDOMAIN/NODATA 是有效上游响应，应更新/使相应正缓存失效，不能当故障永远返回历史 IP。SERVFAIL、timeout、断链、畸形回复、权限拒绝不混入正负缓存；仅允许明确的暂时性上游失败触发合法旧正记录回退，ACL/route block 绝不回退。
- [ ] fresh 与 retainUntil 分离：freshUntil 根据原始 TTL，retainUntil 根据原 freshUntil + 过期保留期限；刷新失败、命中、返回 60s stale 不改变这两个时间。缓存淘汰、达到保留上限、策略撤销后不得继续回复旧记录。
- [ ] 保留有界存储（RSS 现有每类 4096 条作为容量基线，统一后按总条目/字节限制实测；不能无界叠加历史副本、队列或持久化索引）。优先复用 MEMORY/PERSISTENT/HYBRID 和原有磁盘策略，RSS 不因统一组件默认引入 H2 IO；持久化命中/恢复必须非阻塞 EventLoop，后台分批恢复，不全量立即刷新。

## 4. 查询和后台刷新状态机

### 4.1 前台查询

| 状态 | 当前请求 | 后台行为 |
| --- | --- | --- |
| fresh | 立即返回，TTL=上游剩余 TTL | 更新真实访问热度；到刷新区间则提高已有任务优先级 |
| fresh 即将过期 | 不等待刷新，仍立即返回原记录 | 定时任务已安排，未完成时提升优先级；同 key 只查一次 |
| expired、有可用历史正记录 | 请求/加入同 key 刷新，最多等待配置的客户端时限；成功返回新记录，暂时性失败或等待超时则返回旧记录 TTL≤60s | 优先恢复任务；若已有退避且近期确认上游失败，直接返回允许的 stale，不重复冲击上游 |
| miss / 无可用历史记录 | 前台解析或加入同 key in-flight，有界超时 | 使用前台预留额度，不能排在数千冷域名后面 |
| 已超保留期或策略撤销 | 不返回历史记录；合法解析失败才返回对应错误 | 移除失效记录与刷新任务 |
| 负缓存 | 按剩余负 TTL 返回 | 到期淘汰；不延长、不主动长期重试 |

有效 NXDOMAIN/NODATA 按真实响应返回。若前台期限先到、上游随后返回新结果，可按 generation 校验后更新缓存，不能二次回复已经完成的客户端请求。

### 4.2 主动提前刷新（本轮改变）

现有按访问触发的 prefetch 不是用户要求的最终行为。新设计在成功写入正缓存时登记下一次刷新时间，即使之后没有查询，后台调度器也能在刷新区间内主动处理；访问仅调整优先级，不是触发刷新的必要条件。

- [ ] freshUntil = storedAt + upstreamTtl；prefetchAt = freshUntil - thresholdWindow（默认最后 10%）。使用小范围稳定抖动把任务分散在预刷新窗口内，保留到期前余量；不提前大量浪费尚未到期的 TTL。
- [ ] TTL 很短、过期压力大时仍遵守限速，宁可部分冷记录到期也不瞬时刷爆。避免短 TTL、TTL=0 或持续访问导致 tight loop；最低后台刷新间隔是调度约束，不是篡改返回 TTL。
- [ ] 对历史有效正记录，过期后即使没有新查询也可按调度恢复；暂时性失败后重新安排 retryAt，并逐步退避；不能等待下一次前台访问才首次恢复。
- [ ] 为防止一次访问的冷域名永久产生后台流量，建议候选 idleRefreshHorizon=24h（按最后一次真实客户端访问，不按后台刷新更新），可配；到期/淘汰/撤销即停止自动续订。该冷记录截止是建议资源边界，不是用户已指定参数。保留期内的当前查询可重新激活；常用域名可持续续订。
- [ ] 成功刷新后按新 TTL 计算下一次 deadline、重置失败次数；仅后台成功不增加热度。否定回答替换旧正记录并取消周期续订；异常不得覆盖上次成功记录。

## 5. 平滑后台定时任务（单核 VPS 优先）

### 5.1 调度架构

```text
DnsCache (bounded)
    -> refresh descriptor / nextDueTime
    -> DnsRefreshScheduler (shared, bounded)
         due-time index (min heap or timing wheel)
         ready queue (priority + aging)
         shared foreground/background single-flight
         background global rate + per-upstream rate
         in-flight limits + adaptive resource pressure
    -> existing async DNS / RPC / SOCKS5 loader
    -> cache publish (generation checked)
```

- [ ] 每个运行实例最多一个共享调度循环，进程级共享限额覆盖多个 DNS 实例；不要每条记录一个 ScheduledFuture、每个域名线程或每 tick 全量遍历缓存。优先复用现有 scheduler/异步 IO；若 RPC 为阻塞调用，只在有界网络工作池运行，不阻塞 EventLoop/定时器。
- [ ] deadline heap 或 timing wheel 存每 key 唯一有效任务；到期移动至 ready queue，消费有界。实现可用单次最早 deadline 调度配合限速 tick，不需要固定高频空闲轮询。更新优先级/取消应避免大量陈旧 heap 节点，限制总内存。
- [ ] 背景定时任务只负责挑选与异步派发，不同步等待整个批次完成。每次有限工作量、有限提交数；上一批未完成时继续受 in-flight 限制，不积压到执行器无界队列。
- [ ] 全局令牌桶/漏桶按时间均匀释放额度，burst 默认 1；额外 per-route/peer 并发限额，避免同一故障上游占满后台资源。不同 loader 一次逻辑 DNS 查询可能有多次 RPC、UDP/TCP fallback 或 failover，实际网络尝试也需有界并记账，不能仅限制逻辑任务数。
- [ ] 无可执行任务时休眠，下一次按 deadline/token/refill/in-flight 完成唤醒；不要累积休眠期间的无限 token 或发生恢复后 catch-up burst。
- [ ] 前台缓存 miss 使用独立预留额度；不被后台令牌饥饿，但前台自身仍有并发、超时、队列与每 key 限制。前台访问触发同 key 优先级提升/加入刷新，不直接绕过 single-flight 重发。

### 5.2 起始参数（候选，实测后收敛）

以下不作为固定性能结论，先在 1 vCPU / 768 MiB 环境验证；后台节奏独立于 Transport Core 的实时 KCP/FEC tick。

| 参数 | 建议起始值 |
| --- | --- |
| backgroundRefreshRatePerSecond | 2 次逻辑派发/秒（约每 500ms 一次） |
| backgroundRefreshBurst | 1 |
| backgroundMaxInFlight | 2 |
| perUpstreamBackgroundMaxInFlight | 1 |
| foregroundReservedInFlight | 4（独立预留，仍受全局网络资源预算） |
| backgroundRetryInitialSeconds | 5 |
| backgroundRetryMaxSeconds | 300 |
| retryJitterPercent | ±20% |
| idleRefreshHorizonSeconds | 86400 |
| ready/queued keys | 不超过缓存容量及独立字节预算 |

例如 1000 条同时待刷，若稳定速率为 2 条/秒且每次请求均能及时完成，至少需要约 500 秒；不会为了让冷记录全在 TTL 前更新而突然提交 1000 次请求。优先处理正在访问的记录，其他记录逐步推进。实际耗时还受上游 RTT、并发、退避和资源限额影响。

- [ ] 适配现有 ResourceWatchman/资源压力接口（具体 API 先核查，非强制新增依赖）：结合 CPU 平滑值、网络工作池队列、EventLoop lag、in-flight 与前台 DNS 延迟，压力升高时降低后台额度/暂停，稳定恢复后缓慢加回；使用滞回避免频繁震荡。不为调度频繁采样昂贵 CPU 指标。
- [ ] 有资源压力时优先保证 RSS weak 业务及前台 DNS，不自动增开线程/CPU 或提高后台 burst。即使暂停背景，也能响应合法 foreground；压力过大时明确有界失败。
- [ ] 失败指数退避（5/10/20/40... 最大 300s，带随机抖动），与现有 RPC/DNS capability cooldown 协调；同一上游持续故障时等待其可用时机，不让每个域名单独猛烈探测。仅受限的正常健康探测/恢复试探，不因背景失败将所有无关 TCP/UDP 能力标为不可用。

## 6. 权重与公平性

将「何时允许刷新」和「轮到谁刷新」分开：nextDueTime 控制资格，priority 决定已到期任务的顺序。尚未到预刷新窗口的健康域名不因热度高就频繁刷新。

建议三档优先级：

| 优先级 | 记录 |
| --- | --- |
| HIGH | 当前前台查询正在等待、刚查询的过期记录、当前活跃且快到期记录 |
| NORMAL | 常访问域名、已经到刷新时间的正记录 |
| LOW | 不常用、无当前访问、失败退避结束的冷记录 |

- [ ] 同档可用 score = boundedHeat + recency + urgency + boundedAging。候选：真实访问次数用衰减计数/EWMA（例如 10min 半衰期）、最近访问时间、距过期时间/已等待时间；score 计算 O(1) 或摊销有界，不每次全量排序。热度只统计真实有效客户端查询，背景任务不增加 heat；单用户异常高频请求应有限权重。
- [ ] 当前查询显式提升至 HIGH，同 key 在队列中移位而不是新增任务；已有 in-flight 则直接加入，无需重新发送。
- [ ] 保留冷任务公平性（候选：可用背景额度的 80% 给 HIGH/NORMAL，20% 给 LOW 或最久等待任务；无任务时可借用），叠加 aging 避免冷域名无限饥饿。前台保留额度优先于此背景比例，故障退避和总限额不可绕过。
- [ ] 多用户/路由之间保持公平；相同域名不同用户、路由策略的独立记录不能仅按域名合并。指标只输出聚合档位/队列深度，不将所有域名作为永久高基数标签。
- [ ] 取消任务必须同时清理热度和调度状态；若记录仍有合法前台请求，按前台规则处理，不因后台低优先级淘汰误伤它。

## 7. 路由、安全及热更新

- [ ] 保留前案 key 隔离：runtime generation、用户/有效策略、必要源地址、DIRECT/PROXY、routeId/resolver、规范化 qname、qtype/qclass 及影响结果的 flags（如 DNSSEC/EDNS）。不能把不同 resolver/权限的缓存合并；复用相同策略需有明确等价性证明。
- [ ] 每次后台执行前解析当前 generation 与路由权限。只在原 scope 仍有效时执行；PROXY 必须走原允许的远程路径，远程失败不得改走 DIRECT。本地地址解析仅限明确 bootstrap/原 DIRECT 策略。若允许 failover 到另一 peer，重新按正确 routeId 缓存，不能污染原 key。
- [ ] 缓存命中也需经过当前路由/ACL 校验。配置 reload、用户删除、规则改为 BLOCK、上游变更/weight=0、resolver 变化：取消或隔离旧任务、旧结果不能发布到新 generation。不能让后台持有旧 manager/facade 使资源无法排空。
- [ ] 同 key 前台 miss、prefetch、stale refresh 共用 single-flight，带 deadline、generation、entry version；迟到旧查询不得覆盖新结果。同步失败、异常、超时、取消、关闭都释放 slot 和 promise；后续重试能继续进行。
- [ ] 维护合法 DNS 回复验证（问题字段、ID、来源、长度、TC fallback、DNSSEC/flags 等）；不将过期 DNSSEC 签名或依赖已失效安全证明的数据冒充验证通过，不能盲目保留 AD；无法安全返回时 fail closed。旧记录仅用于允许的暂时性失败。
- [ ] 关闭 DnsServer/RSS 时停止调度、取消或有界排空 in-flight，清理 cache/index，确保不泄漏线程/FD/ByteBuf；保留原有磁盘 flush 契约。

## 8. 验收与测试矩阵

优先可控时钟、可控 scheduler 和 fake upstream 单测；真实时间/公网用于集成和资源测试，不用大量 sleep 代替确定性测试。

| 测试 | 验收 |
| --- | --- |
| 默认开关 | 普通 DnsServer 两项默认 false，无后台流量；RSS 两项 true；显式开关组合独立生效 |
| 主动 prefetch | TTL=600s，约最后 10% 窗口内即使无人访问也启动刷新；hot 优先；新 TTL 正确 |
| TTL | fresh 回复按上游 RR 剩余 TTL 衰减；stale ≤60s；反复失败不延长原保留上限；TTL=0 无缓存 |
| 过期恢复 | 上游故障后返回上次成功记录；无人查询时后台仍退避重试；上游恢复后自动更新，后续请求命中新值 |
| 否定/错误 | NXDOMAIN/NODATA 区分、RSS 负缓存≤5s、无有效 SOA wire 不缓存、SERVFAIL 不缓存；真实否定不回退旧正记录 |
| 大量同时到期 | 100/1000/4096 条同 deadline，实际派发速率及 burst/in-flight 不突破配置；当前查询提升优先级，冷任务有进展 |
| 并发 | 前台+后台同 key 只有一个在途查询；前台 miss 不被背景冷记录堵塞；超时/取消/异常后无残留 |
| 上游故障 | per-peer 限流、指数退避、抖动；恢复不 catch-up burst；合法 failover 与 capability cooldown 一致 |
| 路由 | 内置 DNS、TCP/UDP 53、RSS RPC、nested SOCKS5、UDPClient、标准 SOCKS5；DIRECT/PROXY/BLOCK、用户隔离，抓包无 DNS 泄漏 |
| 生命周期 | 热更新、用户移除、上游撤销、旧结果迟到、缓存淘汰、重启、持久化恢复；无串代、无任务泄漏 |
| 资源 | 1 vCPU / 768 MiB，weak 100MiB 下载/上传并发 + DNS 热缓存/大批刷新；记录 CPU 时间序列、EventLoop lag、GC、P99、网络字节与峰值内存 |
| 长稳 | 24h 故障/恢复循环；缓存、队列、in-flight、FD/线程/内存回到有界稳态；JDK8/21、PARANOID LEAK=0 |

- [ ] 指标：freshHit/staleHit/negativeHit/miss、scheduled/due/ready、各优先级等待时间、prefetch success/fail、stale refresh success/fail、coalesced、retry/cancel/evict、foregroundTimeout、后台逻辑派发率/实际网络尝试率、in-flight、token deficit、压力暂停时间、CPU/内存/上游 RTT。聚合低基数。
- [ ] CPU 平滑目标：在相同 weak 业务负载下比较关闭后台刷新、原实现与新实现的 CPU P50/P95/P99/峰值、EventLoop lag、业务 P99；不凭平均 CPU 掩盖突发尖峰。具体回归阈值由冻结基线决定，沿用前案 5% 作为调查候选，不预先声称性能提升。
- [ ] 无人访问的待刷记录在额度允许时可主动刷新；不要求任意规模冷记录全部赶在 TTL 前完成。任何过期回退都必须合法且有限；不牺牲前台或路由安全来提高后台完成率。

## 9. 实施次序及提交

| 阶段 | 内容 |
| --- | --- |
| D1 | 冻结行为与测试，复用真实 TTL/rcode 查询结果，补齐 RSS 与通用 DNS 统一 cache key/entry/loader |
| D2 | fresh/stale/negative 状态机、单 key single-flight、独立默认配置，修复 RSS 预刷新及过期回退缺口 |
| D3 | 共享后台 scheduler、时间索引、限速、并发、热度/aging、失败退避、资源压力控制 |
| D4 | generation/ACL/路由/关闭回归，验证标准 SOCKS5、RPC 等真实路径，删除确认无用的 RSS 私有缓存逻辑 |
| D5 | 弱网 + 低配 VPS 平滑刷新测试、24h soak、指标与文档；独立 commit 可回滚 |

与第三轮 weak 计划共用低配长稳与混合业务测试，不将 daily/game 专项调优提前。更新 docs/reference/net/dns.md、docs/rss-transport.md、docs/test-benchmarks.md、docs/roadmap-plan.md；记录默认配置、旧 dnsTtlMinutes 迁移、队列限额及失败验收。仅在测试完成后勾选。

本计划未修改 Java、未运行 Maven、未执行公网/CPU 压测。调度参数与热度算法为建议初值，需实测；保留之前 DNS 路由计划及 weak 计划作为历史基线。
