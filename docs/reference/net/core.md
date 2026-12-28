# rxlib 核心网络模块 (org.rx.net)

本包为 `rxlib` 提供高性能底层网络编程的基石，主要基于 Netty 进行抽象和增强。包含了全局网络配置、底层 Sockets 封装以及处理背压、编解码等基础处理器。

## 核心类介绍

- **`Sockets`**:
  底层 Socket 操作和网络参数提取的核心工具类。提供了端口检查、IP 解析、Netty `EventLoopGroup` 分配、`isEventLoopThread()` 线程守卫（V5 R6-05 优先通过 `ThreadExecutorMap.currentExecutor() instanceof EventLoop` 同时覆盖 `Sockets` 管理的及外部 Netty `EventLoop`）、快速获取本地/远程地址以及全局 `Sockets.scheduler()` 网络业务池入口等静态工具方法。

  - **UDP 传输入口**。`org/rx/net/Sockets.java` 的 `transportUdpBootstrap(group, maxDatagramSize)` 绑定调用方事件循环，关闭地址复用，沿用 `configureUdpRecvBatching` 的批读规则。调用方安装 pipeline 后自行 bind。供 `TransportServer`、`RssUdpFirstHub`、`MultiplexTransportSession`、`RssUdpFirstSession` 使用。与普通 `udpBootstrap` 共用通道选择及收发缓冲请求，普通入口仍保留地址复用和 64 KiB 读取分配器。内核实际接收缓冲需读回 `SO_RCVBUF`，与读批大小分开计量。见 `R2EventLoopBatchingTest`。

  - **Linux RSS 接收缓冲**。`org/rx/util/rss/RssLauncher.java` 在客户端或服务端创建监听器前执行一次检查。`RssLinux.tuneRmem` 用系统 `/bin/sh` 执行内置 `rss-net.sh`，用固定的 `/bin/cat` 完整读取系统参数。仅当 `net.core.rmem_max` 低于 `Sockets.UDP_SOCKET_BUF_BYTES`（2 MiB）时提高到该值并读回。当前网络命名空间的其他程序也可申请更大的接收缓冲。保留更高值，不改默认缓冲、发送上限和持久配置。无权限、只读、读取异常或等待超时（1 秒）时记录警告并继续启动。使用 `-Dapp.rss.tuneRmem=false` 关闭检查，已提高的上限不会随 RSS 退出而还原。脚本加载与换行处理和 `RssUdpFirewall` 共用。`RssLinuxTest` 用临时文件验证写入，Linux 另对 `pid_max` 做只读验证。

- **`NetObjectPool<T>`**:
  位于 `org.rx.net` 的薄网络对象池层（V4 新增，V5 强化），以组合方式委托给核心零网络依赖的 `org.rx.core.ObjectPool<T>`：
  - 默认以 `Sockets.scheduler()` 作为维护执行器、默认开启 `cpuAwareWarmup(true)`（高 CPU 压力抑制主动预热但不阻塞按需借用），并在静态初始化中向 `ResourceWatchman` 注册基于 Netty `PlatformDependent` 的 `DirectMemoryProvider`（保持 `org.rx.core` 零 Netty 依赖）。
  - 提供 **`NetObjectPool.ResourceBudget`**（实现 `ObjectPool.AdmissionBudget`）：支持多池共享总量上限与并发在途创建上限，仅在慢路径创建/销毁时计费（热路径空闲命中零锁/零全局 CAS），支持动态降配渐进缩容而不误杀活跃连接。
  - 同步 `borrowLease()` / `borrow()` 与 `awaitAsync(...)` 均强制 `guardBlockingThread` 禁止在 `WheelTimer`、内部或外部 Netty `EventLoop` 上同步阻塞；新增非阻塞空闲借用 **`tryBorrowLease()`**。
  - `awaitAsync(...)` 使用 `BlockReason.IO` 避免 EventLoop I/O 等待误触发 Net Worker 依赖补偿，强制严格单调截止时间拒绝超时后迟到交付，采用单所有权清理防止非幂等资源双重销毁；同步暴露 `capacity()`、`inFlightCreateCount()`、`createLatencyEwmaMillis()`、`createFailureCount()`、`budgetRejectedCount()`、`pressureSuppressedCount()`。
  - 服务于 `RpcTransportClientPoolImpl`、`Socks5UpstreamPoolManager.UdpLeasePool` 及 `TcpWarmPool` 的异步建连助手。

- **`TransportFlags`**:
  传输特征位：压缩（`COMPRESS_*`）、对称加密（`CIPHER_*`）、HTTP 伪装、TLS、RSS 认证 TLS、RSS PSK AES。旧 `GFW`（`1 << 14`）已彻底移除并保留为禁用退役位（解析 `"GFW"` 或 `0x4000` 显式抛 `IllegalArgumentException`）；外层 TCP 出口包装统一收口至 `EgressCodec` / `EgressConfig`，私有安全通道默认使用 `SecurityMode.FAST`（`AES-128-GCM + HMAC-SHA256`，fail-closed），可靠 UDP-first 传输由 `org.rx.net.transport.core` 统一实现。

- **`TcpBackpressureHandler`**:
   `org/rx/net/TcpBackpressureHandler.java` 监听写端的 `channelWritabilityChanged`。写端不可写时立即暂停来源读取，恢复可写时立即解除背压。两种状态变化都会取消待执行的复查，只有同状态重复通知才合并复查。默认回调通过 `Sockets.pauseRead/resumeRead` 只管理 `READ_PAUSE_BACKPRESSURE`，保留带宽限制等其他暂停原因。`RssNativeHub` 通过 `installPair` 双向安装，定制回调用 `install`。重复跨越水位、事件传播及关闭恢复见 `TcpBackpressureHandlerTest`。

- **`GlobalChannelHandler`**:
  全局 Channel 处理器，通常用于处理未捕获的异常、拦截连接生命周期并对接指标监控框架。

- **`org.rx.net.udp.UdpResilience` / `UdpResilienceEncoder` / `UdpResilienceDecoder`**:
  可插拔 UDP resilience pipeline，提供轻量 XOR FEC、按 peer/session 分组、变长 payload 恢复和可选多倍发包，适用于自有代理公网链路的游戏 UDP 抗丢包优化。

- **`CipherEncoder` / `CipherDecoder`**:
  基础的数据加密/解密处理器，用于轻量级自定义协议中的对称加密。

## 适用场景
为整个 `org.rx.net` 生态提供基础设施。如果您需要建立新的基于 Netty 的 Server/Client，或者是优化现有的连接管理和协议解析，这里是不可缺少的底层基石。
