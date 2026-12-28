# rxlib 项目约束

通用开发、授权和验证遵循全局 AGENTS。网络能力从 [网络架构](docs/net-architecture.md) 和 [参考目录](docs/README.md) 查起。项目交接统一放在 [`.ai-agents/`](.ai-agents/README.md) 下，按领域维护 `<domain>/handoff.md`。

## 网络与资源

- **性能基线与 JDK 分工**：开发、性能调优、原生加速与压测验收统一以 **Linux、1 vCPU（单线程 CPU）、JDK 21、896 MiB 整机内存** 为主；`master` 对 **JDK 8 仅要求编译与基本运行兼容不报错**（不以 JDK 8 性能或微基准为验收门槛）。使用 Netty，保持 EventLoop 亲和；热路径优先池化/可复用缓冲、基本类型和零拷贝，避免阻塞、反射、正则和临时对象。
- TCP/UDP、握手、加密、压缩、可靠传输、FEC、切换统一扩展 `org.rx.net.transport.core`。DNS 解析、缓存、合并、刷新和 TTL/RCODE 统一扩展 `org.rx.net.dns.DnsResolveCore`。RSS/RPC 只保留策略、路由与协议适配，标准协议和 plain 透明链路保持原线格式。
- 代理保留原始域名与端口，交由远端出口异步解析。IP 字面量直接传递，本机直连和代理端点按各自端点解析。
- RSS Server 按 **Linux 1 vCPU、JDK 21、896 MiB 整机 OS 内存**设计和验收，包含 OS、同机服务、JVM、堆外、栈及内核 socket。连接、relay、在途 DNS 与待写字节按进程合计。长期 DNS 缓存优先放客户端，客户端单独测量。

## 验证与分支

- Maven 显式加 `-DskipTests=false`，本机串行构建和测试。用 `-Dapp.storage.h2DbPath=<临时库路径>` 隔离测试库。默认发现会命中 `TestCore.codec` 的 2 亿次写库，常规回归排除该独立压测。
- 网络改动验证双端 TransportFlags、编解码、背压、连接生命周期、线程、堆外内存、吞吐与延迟。大改同时覆盖单元和集成测试；性能回归与基准以 JDK 21 为主，JDK 8 确认编译与相关兼容用例不报错即可。
- 开发、修复和测试先在 `master` 验证并提交。核对工作树和远端后，在 `rss-21` 执行 `git merge master`，保留 JDK 21、Spring Boot 打包与部署配置。禁止直接开发、复制覆盖或 cherry-pick。通用问题回 `master` 修复。
- 发布前确认 `git merge-base --is-ancestor master rss-21` 成功，在 `rss-21` 完成 JDK 21 回归和部署包验证。RSS 双端沿用现有 GitHub Actions 发布。工作流文件名用小写连字符和功能前缀，名称用对应方括号前缀，改名同步引用与徽章。

## 实机隔离

- 连接信息见同级 `rss-env/readme.md` 的测试机器与双 NAT 章节，凭据仅从环境或 `.envKeys` 读取。
- rx-linux、vps247 和双 NAT 节点只用独立测试目录和空闲端口，结束核验清理。避开生产 RSS 目录 `/home/rss-svr` 和端口 `6885`、`6896–6899`、`9900/tcp`、`8082/tcp`、`9910/udp`、`20000–20127/udp`。
