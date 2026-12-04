<div align="center">

# ℞lib · rxlib

**High-performance Java infrastructure library**

面向高并发、低延迟与资源受限环境的 Java 基础设施类库

[![Maven Central](https://img.shields.io/maven-central/v/com.github.rockylomo/rxlib?style=flat-square&label=Maven%20Central)](https://central.sonatype.com/artifact/com.github.rockylomo/rxlib)
[![Java 8](https://img.shields.io/badge/Java-8-ED8B00?style=flat-square)](pom.xml)
[![JDK 8 Tests](https://github.com/RockyLOMO/rxlib/actions/workflows/test-jdk8.yml/badge.svg)](https://github.com/RockyLOMO/rxlib/actions/workflows/test-jdk8.yml)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue?style=flat-square)](LICENSE)

[English](#english) · [中文](#中文) · [Documentation](docs/reference/) · [Benchmarks](docs/test-benchmarks.md) · [Releases](https://github.com/RockyLOMO/rxlib/releases)

</div>

---

<h2 id="english">English</h2>

**rxlib** is a reusable Java infrastructure library built around Netty, designed for network-intensive services, distributed applications and resource-constrained deployments. It brings together adaptive network transport, RPC, concurrency, resource pooling, embedded storage and everyday Java utilities.

Its design prioritizes efficient resource utilization, predictable latency and practical APIs, with low-allocation hot paths, buffer reuse, bounded resource management and non-blocking network I/O.

### Highlights

| Capability | What it provides |
| --- | --- |
| **Adaptive transport** | Shared TCP/UDP transport core, reliable streams, multiplexed sessions, adaptive forward error correction (FEC) and carrier selection. |
| **Resource-aware concurrency** | Adaptive thread and object pools with CPU/memory pressure feedback, capacity limits and separate general-purpose and network worker pools. |
| **Network services** | RPC, HTTP, asynchronous DNS, service discovery, traffic routing and peer-to-peer connectivity. |
| **Storage & I/O** | Embedded entity database, key-value storage and hybrid memory/file streams. |
| **Developer productivity** | LINQ-style collections, distributed IDs, configuration reload, asynchronous tracing and common utilities. |

### Quick start

Add the core library to a Maven project. The main branch targets **Java 8**.

```xml
<dependency>
    <groupId>com.github.rockylomo</groupId>
    <artifactId>rxlib</artifactId>
    <version>3.1.0</version>
</dependency>
```

The optional [`rxlib-x`](rxlib-x/) module adds JDBC, Redis and other integration utilities. See [Maven Central](https://central.sonatype.com/artifact/com.github.rockylomo/rxlib) for published versions and [Releases](https://github.com/RockyLOMO/rxlib/releases) for release information.

### Components

The following overview describes the current `master` branch; some capabilities may be newer than the published release.

| Module | Components and documentation |
| --- | --- |
| Network foundation | [Network Core](docs/reference/net/core.md) · [Transport Core](docs/reference/net/transport.md) · [UDP](docs/reference/net/udp.md) · [Flow Control](docs/reference/net/flow-control.md) |
| Distributed communication | [RPC / Remoting](docs/reference/net/rpc.md) · [Service Registry & Discovery](docs/reference/net/nameserver.md) · [NAT Traversal & Relay](docs/reference/net/punch.md) |
| Network services | [HTTP](docs/reference/net/http.md) · [DNS Core](docs/reference/net/dns.md) · [Routing & Protocol Adapters](docs/reference/net/socks.md) · [NTP](docs/reference/net/ntp.md) |
| Concurrency | [ThreadPool V5](docs/reference/ThreadPool.md) · [ObjectPool V5](docs/reference/ObjectPool.md) |
| Data & I/O | [EntityDatabase](docs/reference/EDB.md) · [I/O & HybridStream](docs/reference/IO.md) |
| Java essentials | [Distributed ID](docs/reference/DistributedId.md) · [Nx / Extends](docs/reference/Nx.md) · [Utilities](docs/reference/Util.md) · [Configuration](docs/reference/Config.md) |

#### Adaptive networking

- **Transport Core:** shared byte-buffer-oriented TCP/UDP foundation, reliable delivery, stream multiplexing, adaptive FEC and configurable compression.
- **Transport policies:** selectable profiles for transparent forwarding, everyday workloads, lossy networks and latency-sensitive applications.
- **Secure sessions:** configurable authentication and authenticated encryption using HMAC-SHA256 and AES-128-GCM; encryption requires explicit configuration and a secret.
- **Network resilience:** backpressure, bounded queues, bandwidth policies, direct-first peer connectivity and relay fallback.
- **Protocol interoperability:** SOCKS5, Shadowsocks and RRP adapters for TCP/UDP forwarding and reverse relay.

#### Adaptive concurrency and resource management

- **ThreadPool V5:** Global + Net worker pools, shared thread budgets, resource-aware scaling, managed blocking and asynchronous trace propagation.
- **ObjectPool V5:** demand-driven capacity, configurable hard limits, lease-based ownership, health checks and idle-resource retirement.
- **Resource monitoring:** `ResourceWatchman` and `ResourcePressure` provide feedback for adaptive resource management.
- **Network I/O:** Netty EventLoop affinity, pooled buffers and separation of I/O from blocking business work.

#### Communication, storage and utilities

- **RPC:** lightweight interface-based remote invocation, Fury serialization, connection pooling and distributed events.
- **HTTP & DNS:** asynchronous DNS resolution with request coalescing and caching, HTTP client/server support and `RestClient`.
- **Storage:** H2-based `EntityDatabase` with sharding, `KeyValueStore` and `HybridStream` with memory-to-file switching.
- **Utilities:** distributed ID generation, LINQ-style collection operations, YAML configuration, reflection and cryptographic helpers.

### Typical use cases

- High-concurrency backend services and internal RPC communication.
- Distributed service discovery, private network connectivity and remote device access.
- Real-time applications and network transport under packet loss or variable latency.
- Edge services and small servers where CPU and memory efficiency matter.
- Embedded data storage and reusable Java application infrastructure.

---

<h2 id="中文">中文</h2>

**rxlib** 是一套基于 Netty 构建的高性能 Java 基础设施类库，面向高并发服务、分布式系统、实时通信及资源受限的部署环境，提供从网络传输到并发调度、资源池、数据存储和开发工具的通用能力。

项目以**资源利用率、低延迟、稳定性与易用性**为主要设计目标，在关键路径优先采用低分配、缓冲区复用、非阻塞 I/O 与有界资源管理。

### 核心亮点

| 核心能力 | 技术特点 |
| --- | --- |
| **自适应网络传输** | 统一 TCP/UDP 传输内核、可靠字节流、多路复用、自适应 FEC 与载体选择。 |
| **资源感知并发** | 动态线程池、动态对象池、CPU / 内存压力反馈、容量上限与网络业务隔离。 |
| **分布式通信** | 轻量 RPC、HTTP、异步 DNS、服务发现、流量路由与 P2P 连接。 |
| **存储与 I/O** | 内嵌实体数据库、KV 存储、内存与文件自适应混合流。 |
| **开发效率** | LINQ 风格集合操作、分布式 ID、配置热加载、异步 Trace 及基础工具。 |

### 快速开始

在 Maven 项目中引入核心类库。主分支以 **Java 8** 为技术基线。

```xml
<dependency>
    <groupId>com.github.rockylomo</groupId>
    <artifactId>rxlib</artifactId>
    <version>3.1.0</version>
</dependency>
```

按需使用扩展模块 [`rxlib-x`](rxlib-x/)，获取 JDBC、Redis 等集成工具。已发布版本见 [Maven Central](https://central.sonatype.com/artifact/com.github.rockylomo/rxlib)，发布记录见 [Releases](https://github.com/RockyLOMO/rxlib/releases)。

### 功能模块与技术文档

以下功能以当前 `master` 分支为准，部分能力可能尚未进入正式发布版本。

| 模块 | 组件与文档 |
| --- | --- |
| 网络基础设施 | [Network Core](docs/reference/net/core.md) · [Transport Core](docs/reference/net/transport.md) · [UDP](docs/reference/net/udp.md) · [背压与流控](docs/reference/net/flow-control.md) |
| 分布式通信 | [RPC / Remoting](docs/reference/net/rpc.md) · [服务注册与发现](docs/reference/net/nameserver.md) · [NAT 直连与中继](docs/reference/net/punch.md) |
| 网络服务 | [HTTP](docs/reference/net/http.md) · [DNS Core](docs/reference/net/dns.md) · [流量路由与协议适配](docs/reference/net/socks.md) · [NTP](docs/reference/net/ntp.md) |
| 并发与资源池 | [ThreadPool V5](docs/reference/ThreadPool.md) · [ObjectPool V5](docs/reference/ObjectPool.md) |
| 存储与 I/O | [EntityDatabase](docs/reference/EDB.md) · [I/O 与 HybridStream](docs/reference/IO.md) |
| 通用基础组件 | [分布式 ID](docs/reference/DistributedId.md) · [Nx / Extends](docs/reference/Nx.md) · [工具类](docs/reference/Util.md) · [配置管理](docs/reference/Config.md) |

#### 自适应网络传输

- **Transport Core：** 统一的 TCP/UDP 传输基础设施，以 ByteBuf 为核心数据类型，提供可靠传输、多路复用、自适应 FEC 与可选压缩。
- **场景化传输策略：** 支持透明转发、日常通信、弱网及低延迟场景，按需求平衡带宽开销、CPU 占用与传输延迟。
- **安全通信：** 支持 HMAC-SHA256 认证与 AES-128-GCM 认证加密；启用加密时需显式配置并提供密钥。
- **网络韧性：** 支持背压控制、有界队列、带宽管理、P2P 直连优先及中继回退。
- **协议互操作：** 提供 SOCKS5、Shadowsocks、RRP 等协议适配，支持 TCP/UDP 转发与反向中继。

#### 自适应并发与资源管理

- **ThreadPool V5：** Global + Net 双动态业务线程池、共享线程预算、资源感知扩缩容、受管阻塞与异步 Trace。
- **ObjectPool V5：** 按实际借用需求调整容量，支持硬上限、租约式资源管理、健康检查及空闲回收。
- **资源监控：** 通过 `ResourceWatchman` 与 `ResourcePressure` 提供自适应资源管理所需的反馈。
- **网络 I/O：** 保持 Netty EventLoop 线程亲和性，复用缓冲区，分离 I/O 与阻塞业务任务。

#### 通信、存储与通用组件

- **RPC：** 轻量级接口式远程调用、Fury 序列化、连接池与分布式事件。
- **HTTP 与 DNS：** HTTP 客户端/服务端、`RestClient`，以及支持并发请求合并与缓存的异步 DNS 解析。
- **存储：** 基于 H2 的 `EntityDatabase` 与分片能力、`KeyValueStore`、支持内存到文件切换的 `HybridStream`。
- **通用工具：** 分布式 ID、LINQ 风格集合操作、YAML 配置、反射与加密工具。

### 适用场景

- 高并发后端服务及内部 RPC 通信。
- 分布式服务发现、私有网络互联及远程设备访问。
- 实时应用、弱网通信与对传输延迟敏感的业务。
- 对 CPU、内存占用有要求的边缘服务与小型服务器。
- 内嵌数据存储及通用 Java 应用基础设施。

---

## Architecture / 架构与设计

| Layer / 层级 | Responsibilities / 职责 |
| --- | --- |
| Applications / 应用层 | RPC · HTTP · DNS · Service Discovery · Protocol Adapters |
| Networking / 网络层 | Transport Core · Routing · TCP/UDP · Backpressure |
| Runtime / 运行时 | Global / Net ThreadPool · ObjectPool · Resource Monitoring |
| Data & utilities / 数据与工具 | Embedded Storage · Serialization · Hybrid I/O · Configuration |

Conceptual overview, not a strict dependency graph. / 上表为功能分层概览，并非严格的模块依赖图。

- [Network architecture / 网络架构](docs/net-architecture.md)
- [Technical references / 技术参考](docs/reference/)
- [Benchmarks and test results / 性能与测试记录](docs/test-benchmarks.md)
- [Roadmap / 演进计划](docs/roadmap-plan.md)

## Build & test / 构建与测试

```bash
git clone https://github.com/RockyLOMO/rxlib.git
cd rxlib
mvn clean install -DskipTests=true -Dgpg.skip=true
```

Run tests explicitly / 显式运行测试：

```bash
mvn clean test -DskipTests=false -Dgpg.skip=true
```

See the [JDK 8 test workflow](.github/workflows/test-jdk8.yml) for the repository's test configuration. / 测试配置请参阅仓库 JDK 8 工作流。

## License / 许可证

Licensed under the [Apache License 2.0](LICENSE). See [Third-party licenses](THIRD-PARTY-LICENSES.md) for dependency notices.

<div align="center">

**Build reliable Java infrastructure with rxlib.**

[Issues](https://github.com/RockyLOMO/rxlib/issues) · [Releases](https://github.com/RockyLOMO/rxlib/releases)

</div>
