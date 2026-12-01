# 服务发现模块 (org.rx.net.nameserver)

基于 Netty 与共享 Transport Core 实现的轻量级内部命名服务（Name Server），类似于微缩版的 Nacos 或 Eureka。

## 核心类介绍

- **`Nameserver`**:
  命名服务器的服务端契约接口，负责服务实例注册、心跳保活、路由发现以及已鉴权副本增量/分页快照同步（`syncDelta`、`syncSnapshotPage`）。

- **`NameserverReplicaProtocol`**:
  副本同步协议模型，定义稳定实例身份、`(epoch, version)` 单调版本、墓碑（tombstone）与分页快照载荷，并对每条副本消息执行 HMAC-SHA256 签名与防伪校验。

- **`NameserverImpl`**:
  服务端核心实现：
  - 注册与发现服务入口通过 `Remoting.register(...)` 暴露在 `TransportServer` 上，会话属性直接绑定在 `TransportSession` 上，连接断开前自动注销实例。
  - **强制认证 v2 AEAD 传输**：传输密钥取 `transportAuthToken`，为空则用 `replicaAuthToken`，再为空且挂了 `NodeRegistry` 才用 `RxConfig.rtoken`。挂了 `NodeRegistry` 但这三项都空时构造失败。非空时 `NameserverImpl`、`NameserverClient` 与副本 RPC 强制开启 `Transport Core v2` 双向 HMAC 鉴权与每会话 AES-128-GCM（fail-closed）。副本同步另用 `replicaAuthToken`（空则 `rtoken`）做 HMAC，并按 `authorizedReplicaPeers` 白名单校验来源。标准 DNS TCP/UDP 端口不改为私有传输。
  - **可选 `NodeRegistry` 权威源与子系统会话隔离**：当注入已启用的 `NodeRegistry` 时，`NameserverImpl` 通过子系统会话挂载（`authenticateAndAttachSession`/`detachSubsystemSession`）将本机注册实例同步托管至 `NodeRegistry` 服务表与在线索引；与同机共享 `NodeRegistry` 的 `RendezvousService`/`RrpServer` 互相隔离，单子系统离线不误踢其他在线子系统，节点禁用或改密则跨全部子系统立刻吊销会话；远端副本实例按租约 TTL 自动过期清理。
  - **副本同步已全面迁移至 Transport Core RPC（默认 `daily` 自适应双轨模式）**：不再使用旧版 UDP `syncPort` / `DatagramTransport` 同步；Peer 之间复用 `registerPort` 上的已鉴权加密 RPC 通道。对端地址是 `replicaEndpoints`（`host:registerPort` 列表），HMAC 密钥是 `replicaAuthToken`，白名单是 `authorizedReplicaPeers`（sourceId 或 IP；空表示凭据有效即可）。
  - **状态一致性与内存边界**：实例身份使用 `instanceId`（而非仅 `appName#ip`），支持单调 `(epoch, version)` 防旧覆盖、显式墓碑删除避免重启/重连死而复生、按页全量对账（`syncSnapshotPage`）避免单包溢出；同步回调统一调度到后台线程池执行，不阻塞 Netty EventLoop。

- **`NameserverClient`**:
  客户端。默认每 120 秒上报心跳，携带稳定 `instanceId`。注册后把 DNS 端口注入 `Sockets.injectNameService`。

- **配置变更**：`NameserverConfig` 已移除旧 `syncPort`。副本同步默认全量对账周期为 60 秒（`replicaFullSyncPeriodMillis`）。当前字段是 `transportAuthToken`、`replicaAuthToken`、`replicaEndpoints`、`authorizedReplicaPeers`，没有 `authToken`、`replicaSecret`、`replicaPeers`。无持久化 Outbox。

## 适用场景
- 没有引入外部中间件（如 Nacos、Zookeeper）时的集群内 RPC 服务寻址、动态负载均衡与多节点轻量化注册表同步。
