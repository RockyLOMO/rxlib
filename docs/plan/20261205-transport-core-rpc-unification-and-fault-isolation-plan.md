# Transport Core 统一收口与 RSS RPC 控制面容错实施计划 V1（2026-12-05）

> 状态：待实施；审查基线 master 对应源码 `2499c3716204e3b839d206e3879d5afa99b9075a`、fake endpoint 修复 `c991d9adacf8c54c8bfcc0d8926e7b07c581c5bb`。C = 源码确认，H = 待验证假设，D = 本计划设计决策。本文仅规划，未执行代码改造、编译、压测或现场抓包。
>
> 承接 [12-02 统一 Native 计划](20261202-rss-native-0rtt-transport-dns-core-unified-plan.md)、[12-03 稳定性计划](20261203-rss-native-weak-performance-regression-and-stability-plan.md)、[12-04 专项 V2](20261204-rss-weak-uplink-performance-and-runtime-hardening-plan.md)。沿用最新用户决策：Server 1 vCPU / 896 MiB OS 整机（含 OS、JVM、堆外、线程栈和 socket），Client 整体 <4 GiB 且按边际收益选预算；1h 长稳，不恢复旧 24h soak。AGENTS 仍写 768 MiB，实施时按 12-04 专项同步，不改写历史实测。master 严格 Java 8，验证后 merge master 到 rss-21 并验证 JDK 21。

## 1. 目标与非目标

- [ ] 保留 TransportClient / TransportServer / TransportSession 公共入口，内部私有可靠传输统一复用 Transport Core；优先复用现行 Native reliable stream、TCP fallback、LocalChannel、TransportPipeline、carrier manager、KcpCore、FEC 和资源预算，不引入第二套 KCP、额外线程池或连接框架。
- [ ] RPC 普通请求、响应、订阅、广播、双向 Event Compute 均通过同一可靠有序双向消息传输契约；RPC 方法、事件、Fury、请求关联及重试语义仍由 Remoting 负责。Transport Core 不依赖 RPC/RSS 业务类型。
- [ ] RSS RPC 与主数据使用同一传输内核但独立故障域：默认独立逻辑会话/父会话预算，不把控制流和大流量数据强制绑定同一物理连接，不让控制面故障关闭健康数据连接。
- [ ] 保留 plain、daily、weak、game-fec、game-replication 五档及已有外部标准 SOCKS5 / SS / plain 透明路径；不改变既有数据面 profile、正常 UDP 无 ARQ、DNS Core、载体配置、单实例等契约。RPC 使用独立的通用传输策略，不由游戏数据 profile 隐式决定。
- [ ] FAST 安全边界不变：AES-128-GCM + HMAC-SHA256；RSS RPC 双向认证加密，缺密钥拒绝创建/启动（含 pool min=0），不因故障静默降级；不新增算法选择。
- [ ] 不把 GFW 当既定根因，不为某一网络环境另造专用传输实现。先完成收口与故障隔离，再以日志、指标、双端抓包和受控故障注入定位。
- [ ] 不重做已完成的 Native 性能专项；不为了统一类名而强制替换所有正常工作的纯 TCP 或外部协议路径。删除仅在迁移覆盖、依赖扫描和门禁通过后进行。

## 2. 源码审查与复用清单（C）

基线链接均为固定提交；后续实现须先核对 master HEAD 与未完成的 12-04 专项，避免覆盖新增改动。

| 证据 | 已有能力及差距 | 决策 |
| --- | --- | --- |
| [RssUpstreamManager L1252–1305](https://github.com/RockyLOMO/rxlib/blob/2499c371/rxlib/src/main/java/org/rx/util/rss/RssUpstreamManager.java#L1252-L1305)、[RssServer L148–180](https://github.com/RockyLOMO/rxlib/blob/2499c371/rxlib/src/main/java/org/rx/util/rss/RssServer.java#L148-L180) | pooled + stateful 都显式关闭 Adaptive UDP/压缩并使用 FAST；server pureTcpServer；可经外层 SOCKS carrier | 已使用 Core API，但未共享 Native 可靠传输实现；统一策略入口，不将开启旧 adaptive 开关当作完成 |
| [Remoting L624–751](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/rpc/Remoting.java#L624-L751)、[L963–1073](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/rpc/Remoting.java#L963-L1073)、[L1076–1174](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/rpc/Remoting.java#L1076-L1174) | 已通过 TransportSession 收发 MethodMessage/EventMessage；onSessionReady 重订阅、pending 重放；事件调度拒绝处理 | 保留 RPC 业务语义，不重复实现传输 |
| [RpcTransportClientPoolImpl L23–150](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/rpc/RpcTransportClientPoolImpl.java#L23-L150) | pooled/shared client 工厂、独立配置克隆、连接+握手 deadline、取消/迟到成功关闭、会话健康校验、passivation | 提炼通用 TransportClient 创建/租约/健康契约，复用 NetObjectPool，不另造池 |
| [NetObjectPool](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/NetObjectPool.java) | ResourceBudget、awaitAsync、单调 deadline、Managed Block IO、EventLoop/WheelTimer guard、tryBorrowLease、单所有权清理 | 原地复用/扩展，不复制实现到 Core |
| [Remoting L300–450](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/rpc/Remoting.java#L300-L450)、[L550–620](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/rpc/Remoting.java#L550-L620)、[L750–887](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/rpc/Remoting.java#L750-L887) | 健康判断重复；stateful/pooled 的引用及租约不同；先借连接后独立等待响应；按 TCP config 判断重连 | 健康、连接创建、剩余预算及生命周期抽象下沉；请求级语义留 RPC；修正总 deadline 与载体耦合 |
| [TransportSession](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/transport/core/TransportSession.java)、[DefaultTransportSession](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/transport/core/DefaultTransportSession.java) | 已有消息帧、send/sendAsync 消费 ByteBuf、接收借用、半关闭、PING/PONG；仍暴露 channel()/adaptiveHandler()/adaptiveUdpKey() | 保留有效帧边界和所有权；抽离特定载体信息、统一健康与发送完成语义 |
| [MultiplexSessionPool](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexSessionPool.java)、[MultiplexSessionConfig](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexSessionConfig.java)、[MultiplexStreamChannel](https://github.com/RockyLOMO/rxlib/blob/c991d9ad/rxlib/src/main/java/org/rx/net/transport/core/multiplex/MultiplexStreamChannel.java) | 已有 single-flight、隔离 pool key、共享父会话、逻辑流、预算及半关闭；配置仍有 SocksConfig/授权入口依赖 | 提取通用可靠流 admission / service accept 适配，不让 RPC 依赖 SocksConfig、RssNativeHub 或 RSS RPC 获取自身授权；不复制 Native 传输协议 |
| [c991d9ad](https://github.com/RockyLOMO/rxlib/commit/c991d9adacf8c54c8bfcc0d8926e7b07c581c5bb) | fakeEndpoint 注册失败/超时继续，server TTL 3600s，client 基准 TTL 300s；Boolean TRUE 复用成功与降级语义 | 保留故障容错；修复迟到回调、碰撞与映射一致性 |
| [KcpClient](https://github.com/RockyLOMO/rxlib/blob/2499c371/rxlib/src/main/java/org/rx/net/transport/KcpClient.java)、[KcpClientConfig](https://github.com/RockyLOMO/rxlib/blob/2499c371/rxlib/src/main/java/org/rx/net/transport/KcpClientConfig.java) | 分别 996/59 行，整文件注释，非现行 API | 删除；现用 KcpCore/ARQ/FEC/版权文件保留 |

## 3. 最终分层与复用边界（D）

```text
Remoting / RSS / RRP / Nameserver / Rendezvous
  业务协议、调用/事件、授权策略、路由
                    |
 TransportClient / TransportServer（保留公共门面）
 TransportSession（可靠有序双向消息）
 通用 reliable stream / datagram（现有 Core 能力）
                    |
  Transport Core: effective config / session lifecycle
  framing / security / backpressure / deadline / diagnostics
  resource admission / single-flight / carrier management
                    |
  TCP | Native reliable UDP / existing TCP fallback | LocalChannel
```

| 下沉/复用能力 | 归属及限制 |
| --- | --- |
| 通用客户端创建、连接/握手取消与迟到清理 | Core 工厂复用 NetObjectPool.awaitAsync；配置 snapshot、绝对 deadline、单一资源所有者 |
| 通用池 lease、健康校验、销毁、总资源/在途创建预算 | Core + 现有 NetObjectPool/ObjectPool；池的业务容量策略仍由调用方指定 |
| 会话就绪、连接代际、重连通知、断连分类、心跳及 RTT | Core；单调时钟做 elapsed/deadline，墙钟仅日志；连接 READY 与 RPC 服务 READY 分离 |
| 通用帧界限、ByteBuf 所有权、发送 admission 与异步结果 | Core；RPC 不依赖物理 channel 取 allocator；帧头和业务帧大小边界统一、拒绝后无泄漏 |
| 单调截止时间、剩余预算、取消传播、异步桥接 | 复用已有公共基础设施，Core 负责连接及发送阶段，RPC 持有整次调用 deadline |
| 统一诊断、上下游资源压力、网络任务调度 | Core / DiagnosticMetrics / Sockets.scheduler；RPC/RSS 补业务标签及业务级结果 |
| Fury 编解码、接口代理、MethodMessage、EventMessage、MetadataMessage、方法/事件版本 | RPC 专属 |
| 请求 ID、响应关联、远端错误、幂等白名单、业务重试、pending map、调用总超时 | RPC 专属；Core 不做跨会话盲目重放，不承诺 exactly-once |
| SUBSCRIBE / UNSUBSCRIBE / PUBLISH / BROADCAST / DIRECT / COMPUTE_ARGS、计算选择与关联 | RPC 专属；传输全部经 Core |
| 重订阅、事件回调执行/拒绝、应用层 readiness 与 RPC ping | RPC 专属；底层 ping 只证明传输活性，不能代替 RPC 服务探针 |
| fakeEndpoint、DNS RPC、UDP relay/lease、Native grant 业务授权 | RSS/RPC/DNS Core 既有业务边界；不得挪入通用传输 |

## 4. T00（P0）：冻结基线、取证和契约盘点

- [ ] 记录 master / rss-21 commit、现网两端 JAR SHA、实际 RPC 和数据面的传输模式、RPC endpoint/载体、配置代际、pool min/max、请求/连接/握手超时、heartbeat、是否外层 SOCKS、配置生效值。禁止记录密钥、敏感参数、DNS 明文或真实目的地址到公共日志。
- [ ] 全量搜索 TransportClient/Server/Session、getTcpConfig、channel、adaptiveHandler/adaptiveUdpKey、RpcTransportClientPool、Remoting.isHealthy/ping、LocalCarrier、KcpClient 的运行时调用和测试，列出 RSS 双 facade、Nameserver、RRP、NodeRegistry/Rendezvous、数据库 RPC、WOW endpoint、外部调用者；列出公开 API、现存 wire 兼容性和滚动升级要求。
- [ ] 将现网异常区分为网络连接失败、握手失败、认证失败、pool borrow timeout、服务端排队/执行慢、响应超时、事件订阅异常。对照同一时段数据面可用性；没有证据时仅标 H。
- [ ] 建立现行 TCP RPC + RSS 数据基准，后续单因素比较，不直接改 12-04 性能参数。

## 5. T01（P0）：fakeEndpoint 容错与正确性

现状：注册失败和超时继续连接属于可用性策略，不代表远端已注册。c991d9ad 仍可能在超时后由异步回调修改 destination；明确碰撞与未确认结果不能混淆。

- [ ] 用明确的注册结果（例如 REGISTERED、RPC_UNAVAILABLE、TIMEOUT、COLLISION、AUTH_REJECTED）替代混用的 Boolean；允许继续的判定与 ACK 缓存分离，失败不得写成功 ACK。
- [ ] 将候选映射、目标地址和连接代际绑定，只有 EventLoop 上的唯一决策点能提交最终 destination；超时/取消/上游复用后迟到回调只能进行安全缓存更新或释放，不能改正在使用的地址；碰撞一旦确认则拒绝该候选，重试必须受同一截止时间和次数约束。
- [ ] RPC 暂时不可达时，已建立连接不受影响；有效的既有映射可继续；对未确认映射，只有服务端能安全验证该映射属于当前授权身份及正确目标时才建立连接；缺失或冲突不能转发到其他目标，不能因 timeout 忽略已知碰撞。必要时显式失败，而非无条件发送 fakeHost。若旧协议无法证明未确认候选正确归属，则保守拒绝该候选。严禁静默切换为明文或改变 DNS/路由策略。
- [ ] 审核 H2 fakeDict、ACK/route/local cache 与 recovery 的作用域（peer/用户/代际/目标）、过期与容量；默认 server TTL 3600s、client 300s、ACK 270s、local 600s、失败冷却 5s、等待 4s/1.2s；这些不是无限重试或无限缓存依据。校验有效 TTL、刷新延迟及热重载，保留服务器持久化但限制陈旧映射和缓存体积。
- [ ] 反向 Event Compute recovery 仍由 RPC 执行；只接受当前授权身份、正确请求代际与目标映射的结果，旧回调不能覆盖新映射；无映射且 recovery 不通时安全失败。恢复事件不阻塞 EventLoop。
- [ ] 测试 server 缓存命中/缺失/重启、注册响应丢失、负 ACK、超时与碰撞竞态、迟到成功/失败、上游对象复用、多并发同目标 single-flight、不同身份隔离；验证不错误转发、不误写 ACK。

## 6. T02（P0）：控制面与数据面故障域

- [ ] 独立记录 data TCP/UDP、RPC transport、RPC method、stateful event、DNS、grant/lease 等能力健康；RPC 异常仅影响依赖该能力的操作，不把可用上游整体摘除；复核 RssUpstreamManager 已有 capability health、plain-RPC 解耦与 fail-open 策略，最小修正遗漏。
- [ ] 主数据存量连接不依赖周期 RPC 心跳；已有有效凭证/租约按原生命周期继续，过期或吊销必须遵守授权规则，不因 RPC 故障延长授权；依赖新授权的操作安全失败。
- [ ] RPC 请求、事件和大流量数据分别拥有有界资源份额；控制请求留有最小进展预算，限制 global/per-peer/stream queue bytes、inflight 和创建数量，不靠无限扩容或新增线程解决。
- [ ] 不将 RPC 缺失变成 DNS 本地解析、认证绕过或业务协议静默降级；保持既有 DNS Core stale/缓存与显式错误语义。

## 7. T03（P1）：TransportSession 通用契约与消息边界

- [ ] 保留 TransportClient / TransportServer 对外门面及 send/sendAsync / setReceiveHandler / onSessionReady / disconnect 等契约。通过内部通用 stream adapter 接入 TCP、Native、Local，不新增与 Remoting 平行的公开客户端框架。
- [ ] TransportSession 面向可靠有序双向 frame；字节流与消息流明确区分。复用现有有界 length/type framing：Native 分块/合并不得改变 RPC 消息边界；frame max、解压预算、非法长度、截断和半关闭行为一致。不要双重加密/双重压缩/双重 FEC。
- [ ] 提供 allocator、执行上下文、通用地址/身份、代际、健康与异步写结果等必要能力，逐步移出 adaptiveHandler/adaptiveUdpKey 及对 TCP config 的隐式依赖；内部确需 Netty Channel 的消费者可使用窄适配器，不机械删除仍有调用的方法，也不暴露可变密钥。
- [ ] ByteBuf send/sendAsync 所有路径消费一次，receive callback 借用，跨线程 retain/release；发送成功明确是本地接纳/写出而非远端业务执行成功，背压/失败可观察；保留半关闭排空与顺序契约。
- [ ] transport session generation 统一 READY、ACTIVE、CLOSING、CLOSED；路径切换不等于新业务会话，只有新 generation 才触发 RPC 恢复；晚到 close/ready 不能污染新代际。
- [ ] 先做现有 TCP/Local adapter 回归，再接 Native，禁止先改业务协议。

## 8. T04（P1）：将 RPC 有价值的传输能力收口

### T04a 通用工厂、pool 与资源生命周期
- [ ] 从 RpcTransportClientPoolImpl 的 createPooledClient/createSharedClient 提炼可复用的通用 TransportClient 工厂与健康判定；使用现有 NetObjectPool、ObjectPool.Lease、ResourceBudget 和 awaitAsync，不复制 ABA 防护、迟到清理、Managed Block、guardBlockingThread。
- [ ] 区分 pooled lease 独占、stateful 长期持有和 Native parent/child ownership；借用时验证 session generation、READY、认证与活性；归还清理旧 handler/属性/pending，不能关闭共享父会话或误杀活跃流。连接销毁和取消幂等且恰好释放一次。
- [ ] 保留 RpcTransportClientPool 接口（必要时薄适配），移走重复 transport 工厂。不要创建第三种池；Native 物理会话由 MultiplexSessionPool 管理，逻辑 RPC 资源受现有通用预算约束。先保持现有 Pool/Stateful API 和并发模型，后续实测再决定 pooled 物理连接是否替换为逻辑流。
- [ ] 连接池 min/max、全局/按端点预算有上下限；资源压力可渐进收缩空闲，不因误判或缩容使必要控制流永久饥饿；临时不可创建时快速、可分类失败。

### T04b 超时与取消
- [ ] RPC 从调用开始建立单调绝对 deadline，借用/排队/连接/握手/发送/响应/重连等待全部消耗剩余预算，不因重试重新获得完整超时。RPC request timeout 与 transport connect/handshake timeout 各自语义保留，取最早截止。
- [ ] Core 提供/复用通用 deadline 与 cancellable creation 契约，消除重复 timeout 包装；迟到连接、迟到写、迟到响应按代际与唯一所有权清理；修复 awaitMethodResponse timeout 与合法 null 返回值/迟到回包的竞态，不能靠 returnValue==null 判定完成。
- [ ] 禁止 EventLoop/WheelTimer 同步等待；网络 I/O 等待使用现有 managed block IO 分类；不以新增全局线程池绕过资源约束。

### T04c 健康、心跳、重连与异步发送
- [ ] 合并 RpcTransportClientPoolImpl.isClientSessionReady 与 Remoting.isClientHealthy 的 transport 判定；Core 以单调 elapsed、接收活性和 READY 判断，区分未知/未采样状态，不将未收到 heartbeat 永久视为健康；评估现有 lastHeartbeatMillis 的 NtpClock 与 System.currentTimeMillis 混用。
- [ ] 复用 Core 现有 PING/PONG、Native RTT/ACK 与重连生命周期；避免重复高频心跳。RPC __remotingPing 保留为业务 readiness 探针，不等价于 transport ping。
- [ ] 将 Remoting 的 getTcpClientConfig().isEnableReconnect 等载体耦合替换成通用 lifecycle policy；Local carrier 关闭后不得无授权重连。区分重连与 carrier 内部切换，不让旧 generation 的断连事件终止新会话。
- [ ] Remoting sendEncoded 不再依赖物理 channel allocator；在请求发送/重放时观察异步 admission/failure，保留保守的“可能已发送”判断，非幂等请求不得因写失败自动重放；Core 仅负责传输重传，不做业务请求重放。

## 9. T05（P1）：Native 可靠传输接入与配置统一

- [ ] 以现行 MultiplexTransportSession / MultiplexStreamChannel / MultiplexSessionPool 和 TransportPipeline 为唯一现成能力，评估抽取 SocksConfig、RssNativeHub target metadata、grant supplier 等业务耦合。Core 对通用 service/stream admission 暴露最小适配边界，上层自行处理业务目标及授权；RPC 端点必须独立完成安全建连，不能依赖该 RPC 自身发 grant 或调用其 capabilities 才能启动。
- [ ] 配置：TransportConfig 统一有效配置 snapshot 与 transport policy（命名以代码规范为准）；RPC client/server 两端协商匹配，保留纯 TCP/Local 模式；旧 RXTC + adaptive 与 Native 具体实现的共存/迁移范围由调用盘点和兼容矩阵决定，不保留重复的通用逻辑。
- [ ] Native RPC 初版以受认证的常规可靠流为主，不将 RPC 方法或事件作为未验证 early data；尤其 relay 创建、授权、fakeEndpoint、订阅变更、计算事件不得因 0-RTT 业务重放发生副作用。严格维持认证/授权与反重放边界。
- [ ] 池 key 含协议/服务、身份/凭证、路由、配置代际、安全参数、载体、故障域与预算类；复用现有 MultiplexSessionConfig.SessionPoolKey 的隔离原则。RPC 与数据默认独立父会话/队列预算，必要时经实测再评估共享。
- [ ] 纯 TCP、Native 可靠 UDP、Local 均通过同一 TransportSession 消息契约；标准 SOCKS5 外层仅提供其真实支持的载体，不假设支持 UDP；既有 RRP Local bridge 保持零额外物理 socket。认证失败不触发降级，兼容切换只允许配置与协商认可的安全路径。
- [ ] 首先为通用 RPC 做隔离实验与部署兼容验证，逐步接入 RSS pooled/stateful、Nameserver 等；禁止未验证即批量改变默认部署策略。用配置显式回滚到已验证的安全纯 TCP 路径；不保留两套业务协议。

## 10. T06（P1）：RPC Pool / Stateful / 事件语义保全

- [ ] 普通方法 Pool 模式与 Stateful 长期会话均保留；所有 MethodMessage/EventMessage/MetadataMessage 通过 Core。事件订阅仍要求 Stateful，pool 归还不得带有长订阅。业务 metadata 版本交换在 transport READY 后，定义 RPC service-ready 条件，防止首个调用与订阅竞争。
- [ ] 保留 SUBSCRIBE/UNSUBSCRIBE、DIRECT、BROADCAST、COMPUTE_ARGS 请求关联、服务端订阅清理、事件执行拒绝 fallback、敏感日志脱敏。事件回调业务线程和 I/O 隔离；无新独立线程池。
- [ ] onSessionReady 每 generation 恰好一次；重连按最新订阅集合恢复，去重并处理 subscribe/unsubscribe 并发及迟到旧事件。载体切换若逻辑会话未断，不重订阅；断开清理旧 session 的 subscriptions/compute contexts，不误删新会话。
- [ ] 请求关联、计算 ID、响应及事件归属校验绑定身份与代际；COMPUTE_ARGS 不得从其他会话或旧代际错误完成当前计算；不能在传输迁移中扩大业务授权。
- [ ] 明确传输顺序与业务回调调度顺序不同；保留既有可观察契约，测试并发/重入/拒绝/取消。业务回调是否可乱序以现有语义为准，不擅自承诺跨重连事件不丢失、不重复或 exactly-once。
- [ ] 保留 idempotentMethods 显式白名单与非幂等 fail-fast：未确认执行的非幂等请求不得跨会话自动重发；允许重试的调用仍受原 deadline 限制。事件 PUBLISH/COMPUTE 不作为通用 transport 重放队列。
- [ ] 验证 RSS FakeEndpointRecovery、WOW endpoint、Nameserver 副本同步、RRP Local RPC、NodeRegistry/Rendezvous 授权等长事件与双向回调。

## 11. T07（P1）：删除无效实现、收口文档与配置

- [ ] 删除整文件注释的 org.rx.net.transport.KcpClient.java、KcpClientConfig.java；全仓扫描旧类、FuryUdpClientCodec、旧 UdpClient/Hybrid/旧 TcpClient/TcpServer 等是否仅剩注释，确认无现用依赖后才删除对应废弃壳、无效配置、测试与 import。外部 UdpClientUpstream/udpClient 配置语义不同，不能误删。
- [ ] 保留当前 Native KcpCore、FEC、RS、ARQ、许可/NOTICE/来源记录；仅在依赖树与编译证明无引用时清理旧外部依赖，不按名称批量删除。
- [ ] 对旧 RXTC v2 / adaptive 实现逐项映射：通用 frame、认证、纯 TCP、Local、兼容调用者有价值则保留适配；仅删除已完全替代且回归通过的实现，不能以“统一”之名牺牲外部协议兼容或可靠 TCP。
- [ ] 更新 AGENTS、docs/reference/net/transport.md、rpc.md、udp.md、docs/net-architecture.md、rss-transport.md、roadmap-plan.md、部署配置说明与架构图；实际落地后追加 .ai-agents/network_and_proxy.md，记录决策与实际测量，不提前宣称完成。

## 12. T08（P1）：统一诊断与断连归因

使用现有 DiagnosticMetrics/日志设施，命名实施时对齐 rx.net / rx.rpc 约定。以下是语义清单而非已存在的指标名。

| 层 | 指标/事件 |
| --- | --- |
| Core | connect/handshake/ready 耗时、失败阶段与 cause、auth failure、disconnect reason、carrier、generation、reconnect、lastRx/Tx age、RTT、backpressure、pending bytes、admission rejection |
| Pool | borrow wait、timeout stage、active/idle/inflight create/validation、late success cleanup、budget reject、resource pressure level |
| RPC | method deadline / queue / execution / response timeout、service ping、pending、event subscription generation、compute timeout、scheduler reject、non-idempotent fail-fast |
| RSS | 数据 capability 与 RPC capability 状态、fakeEndpoint cache hit/miss、degraded/timeout/collision/recovery、DNS/lease 业务失败 |

- [ ] 用低基数标签（组件、失败阶段、载体、错误分类）；关联 ID 仅异常日志限频输出；正常运行只累积计数/采样直方图，异常再记录上下文；不开启 per-connection 高频定时器、无界 trace、敏感 payload 日志。
- [ ] 现场故障先看 pool 等待/创建失败，再看 connect、握手、认证、心跳及远端执行；两端时钟对齐，必要时双端抓包检查重传、RST、空闲回收等证据。此前 Linux MemAvailable 误判导致 RPC pool 缩至 0 的历史故障须回归，不将 borrow timeout 当成 TCP 断开。
- [ ] H：GFW/其他中间设备、NAT、连接池耗尽、网络丢包、线程池饥饿、握手/认证配置、服务端慢执行皆可能。只有证据支持才归因；路径或协议调整不能代替故障定位。

## 13. T09（P0/P1 发布门禁）：测试与性能验收

### 13.1 正确性与故障注入

| 场景 | 验收 |
| --- | --- |
| TCP、Native、Local 三载体 | RPC 方法/响应/合法 null、帧拆分粘包、大帧限制、并发、背压、半关闭、断连契约一致 |
| 完全切断 RPC 路径 | 已建立的主数据持续，已有合法映射的新连接可用；未知映射/无授权操作安全失败 |
| 仅数据路径故障 | 独立控制面仍可用；不误清理所有 RPC session |
| pool 饱和/缩容/线程池拒绝 | 有界等待和明确异常，无永久饿死、死锁、无界扩容或误关闭活跃会话 |
| 慢 connect/handshake/响应/迟到回调 | 同一总 deadline，无迟到资源泄漏、旧代际污染、错误转发 |
| 认证错误/缺密钥/重放/协议不匹配 | fail-closed，禁止静默安全降级；认证前不进入 Fury |
| 多路复用大流量与控制请求 | 控制面可进展；逻辑流关闭不误杀父会话，资源限额有效 |
| Stateful 事件与重连 | 订阅/取消/广播/DIRECT/COMPUTE、回调拒绝、重复断连、恢复订阅正确；非幂等不重放 |
| 配置热重载/授权撤销/过期 | 代际隔离、旧映射与授权不越权、不泄漏 |
| fakeEndpoint 竞态 | T01 全场景；确认碰撞、未确认映射、错误身份均不能误路由 |

- [ ] 回归 RemotingTest、RpcLeaseAbaAndDualSaturationTest、RssTest、RssReviewFixesTest、SocksProxyServerIntegrationTest、ShadowsocksServerIntegrationTest、Socks5ClientIntegrationTest、RrpIntegrationTest、DnsServerIntegrationTest，以及 Native Z2/R1/R2/Z3/Z5 等现有测试；新增通用 transport contract、carrier matrix、pool deadline/lifecycle、RPC event matrix、fake endpoint failure matrix。实际类名按仓库检查，不因名称变化漏测。
- [ ] master Java 8 显式 -DskipTests=false，Netty PARANOID LEAK=0；回归后正常 git merge master 到 rss-21，确认 merge-base --is-ancestor，执行 JDK 21 回归及打包。优先现有 GitHub Actions；本地兜底。不要用发布成功代替测试成功。
- [ ] 真机使用独立临时端口/目录，遵守 AGENTS 测试规范，清理所有临时资源；不影响生产。

### 13.2 性能与长稳（D：建议的候选门槛，实施前冻结基线）

- [ ] 交错多轮相同硬件/同一最终制品的 A/B：原 TCP RPC、候选 Core TCP、候选 Native RPC；冷/热调用、DNS、事件、租约续租、1/多并发、不同 RTT/丢包、控制与数据混载。记录成功率、P50/P95/P99、吞吐、线流量/业务字节、CPU/GiB、堆/堆外/整机内存、socket/线程数、空闲包量与唤醒。
- [ ] 无损链路默认候选 RPC 热调用 P95/P99、CPU 与线流量建议不比基准恶化超过 10%（小样本或低基数同时报告绝对值；若有显著可靠性收益的权衡，须记录并由用户确认，不自动放宽）。主数据沿用 12-04 既有门槛，不得为 RPC 优化牺牲 weak/game 契约。
- [ ] 受控高丢包/断连测试必须通过正确性门禁；报告改善与代价，不预设性能胜负。RPC 稀疏小包不得默认引入不划算的压缩/FEC/常驻资源。
- [ ] 1 vCPU / 896 MiB OS 整机与 Client <4 GiB 边际预算验证，至少 1h 最终制品混载；包含短连接、持续上下行、DNS、RPC、事件、UDP、故障注入及恢复；无 OOM、资源单调增长、持续控制饥饿或泄漏。保留历史 768/960 MiB 实测记录，不能冒称新环境结果。
- [ ] 性能未达门槛保持原安全 TCP 策略，单因素定位；不得靠增加硬件预算、降低认证或跳过失败样本达标。

## 14. 执行与提交顺序

| 批次 | 范围 | 进入下一批门禁 |
| --- | --- | --- |
| A | T00/T01/T02，恢复控制面容错及观测基线 | fakeEndpoint 竞态和 RPC 独立故障注入通过 |
| B | T03/T04，保留门面、抽取已有通用工厂/健康/期限/帧契约 | 原 TCP、Local、Pool/Stateful 回归通过 |
| C | T05/T06，Native adapter 与 RPC 事件迁移 | 三载体契约、安全、事件与故障隔离通过 |
| D | T07/T08，删除废弃壳、统一诊断与文档 | 依赖扫描、编译、诊断验证 |
| E | T09，双 JDK、真实公网/混载 1h、最终配置决策 | 同一候选制品达标并记录真实结果 |

- [ ] 每批最小可审查 commit，保持 master 可编译；不重写历史，不覆盖用户本地修改。
- [ ] 各批独立回归与证据记录；最终提交更新计划勾选、实际命令、失败及豁免原因、制品 SHA、测试结果；无证据不标完成。
- [ ] 默认策略的切换由完整门禁决定；如发现通用 API 兼容性或资源成本与预期冲突，保留已验证模式并记录取舍，不机械强推 Native。

**最终完成定义**：TransportClient / TransportServer 仍是统一门面；RPC 事件与方法共享 Transport Core 可靠消息能力；通用 RPC 连接工厂、deadline、健康和 lease 能力被其他传输消费者安全复用；没有废弃 KcpClient 壳或重复可靠传输实现；控制面故障不无故中断主数据；FAST 安全边界与所有业务语义保全；凭证、资源、兼容与性能门禁全部有证据。
