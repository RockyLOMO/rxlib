# RXlib 项目 AGENTS 规范（项目级）

## 1. 项目定位与模式
- 当前项目：`rxlib`
- 模式结论：**高性能模式（Netty 底层网络编程）**
- 适用范围：涉及网络协议、长连接、传输层、编解码、连接管理、多线程并发模型的所有代码。

### RSS 代理的硬件设计基线

- RSS Server 按 **1 个 CPU 核、768 MiB 整机内存（含 OS）** 设计与验收。预算需覆盖 OS、同机必要服务、JVM 堆、堆外、线程栈及内核 socket 缓冲。当前部署机规格可高于此基线。
- 服务端优先复用 EventLoop、resolver、执行器和缓冲池。为连接、relay、DNS 在途请求和待写字节同时考虑进程总量。长期 DNS 答案缓存优先放在 RSS Client；Server 保留出站解析、并发查询合并和必要控制状态。
- RSS Client 不受上述单核与 768 MiB 限制。两端都以降低实际内存占用为目标，分别验证延迟、吞吐和资源占用。

## 2. 强制技术基线
- Java 版本：**严格 Java 8**。
- 网络框架：优先原生 Netty 能力，避免引入 Spring 风格封装到性能敏感路径。
- 性能目标：零分配优先、低延迟优先、吞吐优先。

- **框架内部公共能力优先复用**：新增功能或重构前先检查 rxlib 已有公共实现；线程池、对象池、定时任务、缓存等优先使用或扩展框架自身能力（网络 I/O 保持 Netty EventLoop 亲和性，禁止为复用而阻塞 I/O）。通用 TCP/UDP 传输、认证握手、加密、压缩、可靠传输、FEC、路径切换等优先使用或扩展 `org.rx.net.transport.core`（Transport Core）；DNS 解析、缓存、请求合并、刷新及 TTL/rcode 处理优先使用或扩展 `org.rx.net.dns.DnsResolveCore` 及其公共 DNS 组件（统称 DNS Core），复用现有缓存与调度设施。RSS/RPC 等业务层只保留业务策略、路由及协议适配，不另建平行的通用实现；外部标准协议及 plain 透明路径不因此强制引入私有握手或额外封装。确需引入外部实现或独立公共组件时，先说明现有能力不足、性能/兼容性及资源影响，并优先将可复用能力收敛到对应公共层。

## 3. 代码与性能约束（高性能模式）

### 3.1 内存与对象分配
- 热点路径禁止频繁 `new` 对象。
- 优先 `PooledByteBufAllocator`、Direct Buffer、零拷贝。
- `ByteBuf` 必须遵守引用计数语义，确保成对释放（必要时使用 `ReferenceCountUtil.release()`）。
- 禁止在高频路径构造临时字符串、正则对象、反射调用。

### 3.2 并发与线程模型
- 优先使用 `EventLoop` 线程亲和性，避免无意义线程切换。
- I/O 线程不得执行阻塞逻辑（阻塞 I/O、长计算、阻塞锁等待）。
- 业务线程池与 I/O 线程池职责分离，避免相互抢占。
- 降低锁竞争，优先无锁或低锁开销结构。

### 3.3 协议与编解码
- 自定义协议解析必须保持浅调用栈、低分支开销、低对象分配。
- 性能敏感循环避免过度抽象和高频 Lambda。
- 优先基本类型集合（例如 fastutil）而非装箱集合。

### 3.4 DNS 与网络策略
- 代理请求优先传递原始 host 和端口。客户端收到域名时保留 unresolved 地址，交给远端代理在实际出口异步解析并连接。IP 字面量直接传递，本机直连和拨号到代理服务器按各自端点解析。
- 避免系统阻塞式 DNS 解析（如 `InetAddress.getByName()`）进入关键链路。
- 优先使用 Netty DNS 组件（如 `DnsNameResolver`）或远程解析策略，降低本地污染风险。

## 4. 必须覆盖的工程风险
任何网络改动都必须显式评估并验证以下项：
- 内存泄漏风险（ByteBuf/Channel/任务对象）
- 背压处理（读写水位、队列堆积、限流策略）
- 连接生命周期（建连、保活、半关闭、异常断开、重连）
- 线程模型合理性（EventLoop 数量、业务池隔离）
- 协议兼容性与编解码性能
- 核心监控指标（至少包含堆外内存占用、连接数、吞吐/延迟）

## 5. 本仓网络代码地图（快速定位）
核心目录：`rxlib/src/main/java/org/rx/net`
- `transport`：TCP/UDP 基础传输
- `socks`：SOCKS5/Shadowsocks/UDP 中继/HTTP Tunnel
- `rpc`：Remoting RPC
- `http`：HTTP Server/Client
- `dns`：DNS Client/Server
- `support`：路由、域名匹配、上游选择

优先关注类：
- `TransportFlags`、`Sockets`、`BackpressureHandler`
- `SocksProxyServer`、`SocksContext`
- `Remoting`、`RpcClientConfig`、`RpcServerConfig`
- `TcpServer`、`TcpClient`、`UdpClient`

## 6. 测试与验收要求
- **执行策略**：条件允许时，单元测试尽量走 GitHub Actions 运行，本地运行作为兜底。
- **Actions 命名**：`.github/workflows/` 的文件名和顶层 `name` 按主要产出加功能前缀。文件名用小写 kebab-case，`name` 用对应方括号前缀。例如单元测试 `test-` / `[TEST]`，SSH 等服务部署 `deploy-` / `[DEPLOY]`，Maven 等制品发布 `publish-` / `[PUBLISH]`。一个 Workflow 兼有多类工作时，按最终主要产出归类。改名时同步 `workflow_call` 路径、README 徽章和相关文档；不改触发条件、步骤、环境变量、Secrets 和权限。
- 小改动：必须补充对应单元测试并验证通过。
- 大改动：必须补充单元测试 + 集成测试并验证通过。
- 默认构建跳过测试；需要运行测试时必须显式传入 `-DskipTests=false`。
- 网络相关优先回归：
  - `SocksProxyServerIntegrationTest`
  - `ShadowsocksServerIntegrationTest`
  - `Socks5ClientIntegrationTest`
  - `RrpIntegrationTest`
  - `RemotingTest`
  - `DnsServerIntegrationTest`

## 7. 提交前检查清单
- 是否引入热点路径对象分配。
- 是否存在 ByteBuf/Channel 生命周期泄漏点。
- 是否出现 I/O 线程阻塞。
- 客户端/服务端 `TransportFlags` 是否对齐。
- 是否补充并执行了相应测试。

## 8. master 与 rss-21 分支流程（强制）

- 所有功能开发、缺陷修复及配套测试必须先在 `master` 修改、验证并提交；`master` 保持严格 Java 8 基线。
- `rss-21` 必须通过 `git merge master` 接收这些提交，禁止直接在 `rss-21` 开发或修复，也禁止用复制文件、单独重做提交或 cherry-pick 替代合并 `master`。
- 合并时保留 `rss-21` 已有的 JDK 21、Spring Boot 打包及部署配置。若发现通用代码需要修正，回到 `master` 修改、验证并提交，再合并到 `rss-21`。
- 发布前核查提交关系：`git merge-base --is-ancestor master rss-21` 必须返回 0，确保本次 `master` 提交已被 `rss-21` 包含；仅代码内容相同不算完成合并。
- `master` 验证通过后，合并后的 `rss-21` 还需执行相应回归和 JDK 21 部署包构建验证。RSS Client / Server 程序发布使用既有 GitHub Actions 流程。
- 调整分支前先检查工作树和远端状态，不覆盖已有未提交修改，不通过强推或重写历史补救流程问题。

## .memory 架构库使用规范
- **定位**：.memory/ 目录用于存放项目所有的核心架构决策记录（ADR）和演进历史，采用**领域模块化（Domain-Driven）**结构，专为 AI 上下文读取设计。
- **AI 读取规范**：当 AI (如 Cursor、Gemini) 收到修改特定模块的任务时，**可以按需（根据改动的领域）**去查阅对应领域下的 .memory/*.md 文件，以获取历史上下文作为代码分析和修改的参考，不作强求。
- **AI 写入规范**：在完成任何重大的架构演进、核心模块重构、或是解决极具价值的疑难 Bug 后，AI 应当主动将本次决策与重构的经验提炼，按时间节点追加到相关的 .memory 领域档案中，确保项目记忆库与时俱进。

## 9. 测试机器与双 NAT 实测环境（仅登记角色与入口，凭据统一放 `rss-env` / `.envKeys`）
- 详细连接信息与凭据统一维护在工作区同级 [rss-env/readme.md](../rss-env/readme.md)「测试机器与双 NAT 验证环境」及 `${env:~~}\.envKeys\ssh\`，**本仓库不存明文密码或私钥**。
- **高丢包公网传输 / 公网节点服务机**：`182.255.85.247`（Debian 12，1 vCPU / 960 MiB，OpenJDK 21，高丢包公网线路）。GitHub Actions 服务端目标 id 是 `vps247`，RSS Server 目录 `/home/rss-svr`，占用 `9900/tcp`、`8082/tcp`、`9910/udp` 和 `20000-20127/udp`。传输实测仍可用，但必须避开这些端口和该目录。
- **双 NAT 测试节点**：`AnZhi-PC`（`cloud.f-li.cn:6014`，Win10 LTSC，JDK 21，私钥 `D:\home\.envKeys\ssh\AnZhi-PC\id_ed25519`）与 `Xsy-PC`（`cloud.f-li.cn:6012`，Win10 LTSC，JDK 21，私钥 `D:\home\.envKeys\ssh\Xsy-PC\id_ed25519`）；跨不同公网 NAT 对照可结合本机 `Youfan-PC` / `rx-linux`。
- 所有真机测试必须使用独立临时端口与临时目录，结束后彻底清理，禁止影响线上 RSS（`6885` / `6896-6899`）或其他生产服务。
