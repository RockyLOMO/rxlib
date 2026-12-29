# RSS Client / Server 配置参考手册

本文档集中说明 `rssClient`（`conf.yml` 与 `deploy/rss/start.sh`）和 `rssServer`（`deploy/rss-svr/start.sh`、CLI 参数及环境变量）的全部配置项、分层编排原则、校验边界与常见场景配法。

传输协议细节见 [rss-transport.md](rss-transport.md)，WoW 端点与 DDNS 运维细节见 [rss-wow-endpoint.md](rss-wow-endpoint.md)。下文示例统一使用文档保留地址（`192.0.2.x`、`2001:db8::x`）与占位密钥，请替换为实际值。

---

## 0. 配置编排原则（自上而下）

所有配置文件统一遵守以下顺序：

1. **先全局，后局部**：全局基础、默认值、公共载体在上方；具体节点与单用户覆写在下方。
2. **依赖越多的越往下放**：先定义全局策略 → 再定义上游节点 `socksServers` → 再定义默认路由 `defaultRoute` → 最后定义引用上游与覆盖路由的用户 `shadowUsers`。
3. **同功能领域聚合**：监听/基础、传输/出口/载体、RPC/探活、DNS/RRP、公网 IP/WoW/DDNS 各自成段，避免同类字段散落。

> **关于 `conf.yml` 注释与热加载**：
> - `rssClient` 通过 `YamlConfigSource` 监听 `conf.yml` 实现无重启热重载；校验失败时拒绝切换并保留上一份运行时配置。
> - `YamlConfiguration.enableWatch()` 在 **JVM 启动** 时会将内存 `LinkedHashMap` 回写 `conf.yml`：**键与列表顺序完整保留**，但 `#` 注释与空行会在下次进程重启时被 SnakeYAML 剥离（仅热重载时保留）。

---

## 1. `rssClient` 配置文件（`conf.yml`）

源码对应 [RssClientConf.java](../rxlib/src/main/java/org/rx/util/rss/RssClientConf.java)、[ShadowUser.java](../rxlib/src/main/java/org/rx/util/rss/ShadowUser.java)、[RssTransport.java](../rxlib/src/main/java/org/rx/util/rss/RssTransport.java)、[UserRuleMatcher.java](../rxlib/src/main/java/org/rx/util/rss/UserRuleMatcher.java)。

### 1.1 全局基础与本地监听

| 字段 | 类型 / 默认值 | 说明 |
| --- | --- | --- |
| `logFlags` | `int` / `0` | 位掩码：`1` 开启路由日志，`2` 开启调试日志，`0` 关闭。 |
| `socksBindPort` | `boolean` / `false` | `true` 监听真实 `127.0.0.1:<port>`；`false` 走进程内 `LocalAddress` 转发。 |
| `socksPwd` | `String` | 内部 SOCKS5 监听认证口令。 |
| `tcpCipherPorts` | `int[]` | 必须认证加密的 TCP 端口（默认 `21,23,25,80,110,143,389,587,1883,8080`）。不可含 `53`，不可与 `tcpCodecBypassPorts` 重叠。 |
| `tcpCodecBypassPorts` | `int[]` | 跳过业务压缩/加密的 TCP 端口（默认 `22,443,465,636,853,990,993,995,8883`，别名 `tcpAlreadyEncryptedPorts`）。 |
| `udpCipherPorts` | `int[]` | 必须加密保护的 UDP 端口（默认 `[]`）。 |
| `udpCodecBypassPorts` | `int[]` | 跳过业务压缩/加密的 UDP 端口（默认 `443,853`，别名 `udpAlreadyEncryptedPorts`）。 |
| `trafficRetentionDays` | `int` / `60` | 流量统计持久化保留天数。 |
| `memoryRetentionHours` | `int` | 内存统计保留小时数。 |

### 1.2 全局传输超时、出口包装与托管载体

被下方 `socksServers` 和 `shadowUsers` 继承；局部字段显式设置时按 `global → user → upstream` 覆盖。

| 字段 | 类型 / 默认值 | 说明 |
| --- | --- | --- |
| `connectTimeoutSeconds` | `int` / `10` | 上游建连超时（秒）。 |
| `tcpTimeoutSeconds` | `int` / `120` | TCP 双向 `ALL_IDLE` 空闲关闭超时（秒）。 |
| `udpTimeoutSeconds` | `int` / `1200` | UDP 会话空闲超时（秒）。 |
| `udpMtu` | `Integer` / `null` | 全局可选净 RSS UDP payload 上限（`0` 或 `256..65507`）；`null` 时 `plain=0`、增强档默认 `1300`。 |
| `handshakeMode` | `String` / `lightweight` | 私有 TCP 握手模式：`lightweight`（0 新增 RTT）\| `core`（完整 `RXTC`）。 |
| `securityMode` | `String` / `fast` | 私有安全模式：`fast`（AES-128-GCM + HMAC-SHA256）\| `none`（禁止与受保护端口混用）。 |
| `egress.tcpCodec` | `String` / `none` | 物理 TCP 出口包装：`none` \| `zlib-stored` \| `http`；子级省略（`null`）表示继承上级。 |
| `egress.udpCodec` | `String` / `none` | 当前仅允许 `none`。 |
| `egress.httpRandomHeaders` | `Boolean` / `true` | `tcpCodec=http` 时是否随机生成 Host/Path/Query。 |
| `egress.httpHost` / `httpPath` | `String` | 仅 `httpRandomHeaders: false` 时使用的固定 Host/Path。 |
| `egress.httpBodyEncoding` | `String` / `none` | HTTP 帧体编码：`none` \| `zlib-stored`。 |
| `managedUdp2raw.enabled` | `boolean` / `false` | 是否启用客户端托管 `wangyu-/udp2raw` 载体进程管理器。 |
| `managedUdp2raw.binaryPath` | `String` / `/usr/local/bin/udp2raw` | 本地 `udp2raw` 可执行文件路径（如 `/home/udp2raw/udp2raw`）。 |
| `managedUdp2raw.rawMode` | `String` / `faketcp` | 伪装协议：`faketcp` \| `udp` \| `icmp`。 |
| `managedUdp2raw.authMode` | `String` / `hmac_sha1` | 认证模式：`hmac_sha1` \| `md5` \| `crc32` \| `simple` \| `none`。 |
| `managedUdp2raw.cipherMode` | `String` / `none` | **强制固定 `none`**（避免与 Native v4 AEAD 双重加密；设其他值直接报错）。 |
| `managedUdp2raw.leaseTtlSeconds` | `int` / `180` | 租约 TTL（秒）；续租间隔默认 `30`s，空闲宽限默认 `60`s，`autoRule` 默认 `true`。 |

### 1.3 上游 RPC 控制面、连接池与健康检查

| 字段 | 类型 / 默认值 | 说明 |
| --- | --- | --- |
| `rpcMinSize` / `rpcMaxSize` | `int` / `1`, `6` | 每个上游 RPC 连接池最小/最大连接数，严格校验 `0 <= min <= max <= 64` 且 `max >= 1`。 |
| `rpcPort` | `int` / `0` | 全局默认 RPC 端口；`0` 表示自动取同 host 首个 `socksServer` 端口 `+1`（如 `9900 → 9901`）。 |
| `rpcAuthSecret` | `String` | 可选全局 RPC `FAST` 传输共享密钥（省略时按域分离 HMAC 派生；不入日志）。 |
| `rpcRequestTimeoutMillis` | `int` / `3000` | 单次 RPC 调用超时（毫秒）。 |
| `rpcAutoWhiteListSeconds` | `int` / `120` | 定时向服务端上报白名单周期（秒）。 |
| `upstreamHealthCheckSeconds` | `int` / `10` | 上游健康检查周期（秒）；连续失败阈值 `upstreamHealthFailureThreshold` 默认 `3`。 |
| `upstreamFailOpenWhenAllDown` | `boolean` / `true` | 非指定路由全部上游不健康时是否允许 fail-open（**`proxy:<id>` 与 `proxy:<id1>,<id2>` 严格 fail-closed，不受此开关影响**）。 |
| `udpLeasePoolEnabled` | `boolean` / `true` | 是否启用普通 UDP 租约池（`MinSize=2` / `MaxSize=32` / `MaxIdleMillis=300000` / 熔断阈值 `3` / 冷却 `30s`）。 |

### 1.4 本地 DNS 拦截与 RRP / 节点服务

| 字段 | 类型 / 默认值 | 说明 |
| --- | --- | --- |
| `shadowDnsPort` | `int` / `753` | 内置 DNS 服务监听端口。 |
| `dnsTtlMinutes` | `int` / `600` | DNS 缓存 TTL（分钟）。 |
| `rrpPort` / `rrpToken` | `Integer` / `String` | RRP 反向代理端口与认证令牌（需在 `start.sh` 启用 `RRP_SERVER_ENABLED=true` 才拉起服务端）。 |
| `nameserver` / `nodeRegistry` / `nodeService` | 对象 | 可选分布式名字服务、节点目录与公网中继配置，默认关闭。 |

### 1.5 公网 IP 观测、WoW 直连端点与 DDNS 联动

| 字段 | 类型 / 默认值 | 说明 |
| --- | --- | --- |
| `publicIpEndpoints` | `String[]` | 公网 IPv4 投票源列表（须为无凭据 HTTPS，2 个独立源一致即采纳；失败源按 `60s → 180s → 600s` 自动冷却）。默认：`ip.3322.net`、`icanhazip.com`、`checkip.amazonaws.com`、`ifconfig.me/ip`、`myip.ipip.net/json`。 |
| `wowEndpointClientId` | `String` | 家中主机唯一标识（与服务端 `RSS_WOW_CLIENT_ID` 一致）。 |
| `wowEndpointWriterKey` | `String` | 独立写入密钥（≥32 字节，与服务端 `RSS_WOW_WRITER_KEY` 一致；不入日志）。 |
| `wowEndpointReadyFile` | `String` | 本地就绪回执 JSON 文件路径（如 `/run/wow-endpoint-ready.json`）。 |
| `wowEndpointRpcEndpoint` | `String` | 绑定的目标服务端 RPC 地址（如 `192.0.2.10:9901`）。 |
| `ddnsJobSeconds` | `int` / `0` | DDNS 与本地联动脚本周期（秒）；`0` 表示关闭。 |
| `ddnsLocalCommandTimeoutSeconds` | `int` / `10` | 单个本地联动脚本超时（秒，范围 `1..60`）。 |
| `ddnsLocalCommands` | `List<String[]>` | 顺序执行的本地命令参数数组（不经 shell 拼接），通过环境变量 `RSS_DDNS_IPV4` / `RSS_DDNS_CHANGED` / `RSS_DDNS_OBSERVED_SUCCESS` 传参。 |

### 1.6 上游节点定义（`socksServers[]`）

先在此处统一定义全部上游，下方 `defaultRoute` 与 `shadowUsers` 仅按 `id` 引用。推荐按物理服务器分组排列，单节点字段统一顺序：`id` → `type` → `weight` → `managedUdp2raw` → `endpoint` → `rssEndpoint` → `rpcEndpoint` → `egress`。

| 字段 | 类型 / 默认值 | 说明 |
| --- | --- | --- |
| `id` | `String`（必填） | 上游唯一标识，区分大小写，不含空白与逗号。 |
| `type` | `rss` \| `socks5` \| `udpclient` | 默认 `rss`。详见下表。 |
| `weight` | `Integer` / `1` | 负载均衡权重。**`weight <= 0` 视为停用**；若用户 `socksServers` 或 `route` 引用了停用上游，校验直接失败。 |
| `managedUdp2raw` | `Boolean` / `false` | `type: rss` 时设为 `true` 可自动向服务端申请托管 `udp2raw` 租约并拉起本地客户端。 |
| `endpoint` | `user:pass@host:port` 或 `host:port` | `rss`：RSS Server 入口；`socks5`：标准/外层 SOCKS5 入口。IPv6 须带方括号 `[2001:db8::1]:9900`。 |
| `rssEndpoint` | `user:pass@host:port` | 仅 `type: socks5` 嵌套承载 RSS 时填写（外层 SOCKS5 隧道内的目标 RSS Server）。 |
| `rpcEndpoint` / `rpcUdpEndpoint` | `host:port` | 可选显式 RPC 地址；省略时自动取 `endpoint`/`rssEndpoint` 端口 `+1`。 |
| `rpcAuthSecret` | `String` | 可选单上游 RPC 密钥覆盖。 |
| `tcpClient` / `udpClient` / `adaptiveUdpClient` | 地址 | 仅 `type: udpclient`（手工固定外部 UDP 映射）使用。 |
| `udpPort` | `Integer` | 可选服务端 UDP-first 入口端口覆盖。 |
| `egress` | `Egress` | 可选单上游出口包装覆盖（标准第三方 `socks5` 仅允许 `none`）。 |

四种上游形态速查：

| 上游形态 | 关键字段 | 适用 Profile |
| --- | --- | --- |
| 直连 RSS | `type: rss` + `endpoint`（+ 可选 `managedUdp2raw: true`） | 全部 5 档（开启 `managedUdp2raw: true` 配合 `udp2raw: true` 增强档） |
| 标准第三方 SOCKS5 | `type: socks5` + `endpoint`（不填 `rssEndpoint`） | 仅 `plain`；命中 `tcpCipherPorts`（如 80）直接拒绝，443 等旁路端口放行 |
| 嵌套 SOCKS5 → RSS | `type: socks5` + `endpoint`（外层代理）+ `rssEndpoint`（目标 RSS） | 全部 5 档（须 `udp2raw: false`） |
| 手工固定 UDP 映射 | `type: udpclient` + `tcpClient` + `udpClient` + `adaptiveUdpClient` | 4 个增强档（须 `udpHop: false` 且显式 `udpMtu`） |

### 1.7 路由规则语法（`defaultRoute` 与 `shadowUsers[].route`）

```yaml
defaultRoute:
  enabled: true
  srcSteeringTTL: 1800   # 同源地址上游亲和秒数，0 关闭
  rules:
    - "<匹配目标> <动作>"
```

- **匹配顺序**：自上而下**取首条命中**，更具体的规则（如 `keyword:gemini`）必须放在宽泛规则（如 `domain:google.com`、`geosite:cn`、`default`）之前。
- **继承与覆盖**：若某用户配置了启用且非空的 `route.rules`，将**整组覆盖** `defaultRoute.rules`（不做合并）。

**支持的目标语法**：

| 语法 | 说明 | 示例 |
| --- | --- | --- |
| `domain:<host>` 或裸域名 | 匹配根域及所有子域（忽略大小写） | `domain:google.com` |
| `full:<host>` | 精确匹配完整域名 | `full:gemini.google.com` |
| `keyword:<substr>` | 域名包含子串即命中（忽略大小写） | `keyword:gemini` |
| `geosite:<tag>` | V2Ray GeoSite 分类 | `geosite:cn` |
| `geoip:<tag>` | V2Ray GeoIP 国家/地区 | `geoip:cn` |
| `ip:<addr>` / `cidr:<net>` / 裸 IP 或 CIDR | 目标 IP 或网段匹配 | `192.168.0.0/16` |
| `srcIp <ip\|cidr>` / `dstIp <ip\|cidr>` | 源/目标 IP 或网段（也支持冒号 `srcIp:`） | `srcIp 192.168.31.7` |
| `srcPort <p\|p1-p2>` / `dstPort <p\|p1-p2>` | 源/目标端口或端口段 | `dstPort 443`、`dstPort 3724-3725` |
| `default` | 兜底规则（放最后） | `default` |

**支持的动作语法**：

| 动作 | 行为 | 负载均衡 / 故障切换 |
| --- | --- | --- |
| `direct` | 直连出口（DNS 走本地 hosts/直连） | 不走代理 |
| `block` | 拒绝连接（DNS 53 返回 `REFUSED`） | — |
| `proxy` | 走该用户 `socksServers` 中全部已启用上游 | 按 `weight` 加权负载均衡 + 源地址亲和 |
| `proxy:<id>` | **严格指定单个上游** | **不参与多上游负载均衡**；目标不可用直接失败（fail-closed，不跨上游回退） |
| `proxy:<id1>,<id2>` | **严格指定上游子集**（逗号分隔，不可有空白/重复） | 仅在子集内按 `weight` 负载均衡与健康切换；子集全不可用时 fail-closed，**绝不泄露到子集外上游** |

### 1.8 接入用户与局部策略（`shadowUsers[]`）

推荐字段顺序：**身份接入 → 上游白名单 → 传输档位 → 用户路由**。

| 字段 | 类型 / 默认值 | 说明 |
| --- | --- | --- |
| `socksUser` | `String`（必填） | 内部关联用户名（若未设 `username`，同时作为用户显示名）。 |
| `username` | `String` | 可选外部 SS 用户名（省略时等同 `socksUser`）。 |
| `ssPort` | `int`（必填） | Shadowsocks 监听端口。 |
| `ssCipher` | `String` / `aes-256-gcm` | SS 加密方式（如 `aes-256-gcm`、`chacha20-ietf-poly1305`）。 |
| `ssPwd` | `String`（必填） | Shadowsocks 密码。 |
| `ipLimit` | `int` / `-1` | 同时在线公网源 IP 上限，`-1` 不限。 |
| `socksServers` | `List<String>` | 该用户允许使用的上游 ID 列表（省略时继承全部全局 `socksServers`）。**兼具权限白名单与裸 `proxy` 默认池两重作用**：`route` 中任何 `proxy:<id>` 都必须在此列表中。 |
| `transport.profile` | `plain` \| `daily` \| `weak` \| `game-fec` \| `game-replication` | 默认 `plain`（旧 `game` 已移除）。 |
| `transport.udpHop` / `udp2raw` | `Boolean` / `false` | 严格互斥，且 `plain` 禁止开启；启用 `udp2raw: true` 时所选上游须为 `managedUdp2raw: true` 或 `type: udpclient` 且建议显式设 `udpMtu`（如 `1260`）。 |
| `transport.udpMtu` | `Integer` | 单用户 UDP payload MTU 覆盖。 |
| `transport.protocol` | `auto` \| `native` \| `socks5` | 默认 `auto`；`plain` 禁止 `native`。 |
| `transport.zeroRtt` | `Boolean` / `true` | 增强 Native 0-RTT 开关；`plain` 禁止 `true`。 |
| `transport.tcpCompressionLevel` | `Integer` / `3` | 业务 zlib 压缩级别 `1..9`。 |
| `transport.egress` | `Egress` | 单用户出口包装覆盖全局 `egress`。 |
| `route` | `UserRule` | 用户级路由，非空且 `enabled: true` 时整组覆盖 `defaultRoute`。 |
| `bandwidth` | `BandwidthLimitConfig` | 可选单用户限速配置。 |

#### 常见路由场景配法（如何「仅 Gemini 走 `main`，其他 0% 均衡到 `main`」）

由于 `shadowUsers[].socksServers` 同时是权限白名单，当需要为某用户把 `keyword:gemini` 单独指到 `main` 时：
1. 把 `main`（或 `main-udp2raw`）加入该用户的 `socksServers`（授予访问权限）；
2. 在该用户的 `route.rules` 中：
   - 首行写 `keyword:gemini proxy:main`（或 `proxy:main-udp2raw`）；
   - **不要留下裸 `proxy`**——单主上游用户把其余代理规则和 `default` 全写 `proxy:vps247-hysteria`，双主上游用户全写 `proxy:vps247-v6a,vps247-v6b`。

这样常规流量 **100% 锁定在 `vps247`（单节点或双节点子集内均衡）**，`main` 只承接 host 含 `gemini` 的请求，既不会分摊常规流量，也不会因 `vps247` 故障而意外串流。

### 1.9 `conf.yml` 完整参考模板（按分层顺序）

```yaml
# ==============================================================================
# 1. 全局基础与本地监听
# ==============================================================================
logFlags: 0
socksBindPort: true
socksPwd: change-me-inner-pwd

# ==============================================================================
# 2. 全局传输超时、出口包装与托管载体（被上游和用户继承）
# ==============================================================================
connectTimeoutSeconds: 10
tcpTimeoutSeconds: 120
udpTimeoutSeconds: 1200

egress:
  tcpCodec: zlib-stored
  udpCodec: none

managedUdp2raw:
  enabled: true
  binaryPath: /home/udp2raw/udp2raw
  rawMode: faketcp
  authMode: hmac_sha1

# ==============================================================================
# 3. 上游 RPC 控制面与健康检查
# ==============================================================================
rpcMinSize: 2
rpcMaxSize: 12
rpcRequestTimeoutMillis: 5000
rpcAutoWhiteListSeconds: 240
upstreamHealthCheckSeconds: 10

# ==============================================================================
# 4. 本地 DNS 拦截与 RRP 内网穿透
# ==============================================================================
shadowDnsPort: 753
dnsTtlMinutes: 300

rrpPort: 4001
rrpToken: change-me-rrp-token

# ==============================================================================
# 5. 公网 IP 观测、WoW 直连端点与 DDNS 联动
# ==============================================================================
publicIpEndpoints:
  - https://ip.3322.net/
  - https://icanhazip.com/
  - https://checkip.amazonaws.com/
  - https://ifconfig.me/ip

wowEndpointClientId: wow-home
wowEndpointWriterKey: replace-with-32-plus-char-random-writer-key
wowEndpointReadyFile: /run/wow-endpoint-ready.json
wowEndpointRpcEndpoint: 192.0.2.10:9901

ddnsJobSeconds: 15
ddnsLocalCommandTimeoutSeconds: 10
ddnsLocalCommands:
  - - python3
    - /srv/wow/wow-realm-wan-sync.py
  - - python3
    - /home/rss/ddns-dynadot.py

# ==============================================================================
# 6. 上游节点定义（先定义上游，再由下方路由与用户引用）
# ==============================================================================
socksServers:
  # --- main ---
  - id: main
    type: rss
    weight: 9
    managedUdp2raw: false
    endpoint: rssUser:rssPass@192.0.2.10:9900
  - id: main-udp2raw
    type: rss
    weight: 1
    managedUdp2raw: true
    endpoint: rssUser:rssPass@192.0.2.10:9900

  # --- vps247 ---
  - id: vps247-v6a
    type: rss
    weight: 1
    managedUdp2raw: true
    endpoint: rssUser:rssPass@[2001:db8:1::a]:9900
  - id: vps247-v6b
    type: rss
    weight: 1
    managedUdp2raw: true
    endpoint: rssUser:rssPass@[2001:db8:1::b]:9900
  - id: vps247-hysteria
    type: socks5
    weight: 1
    endpoint: 127.0.0.1:1081

# ==============================================================================
# 7. 默认路由规则（用户未单独配置 route 时生效）
# ==============================================================================
defaultRoute:
  enabled: true
  srcSteeringTTL: 1800
  rules:
    - domain:google.com proxy
    - domain:googleapis.com proxy
    - geosite:cn direct
    - geoip:cn direct
    - 192.168.0.0/16 direct
    - default proxy

# ==============================================================================
# 8. 接入用户与局部策略（依赖上方全局配置、上游节点与默认路由）
# ==============================================================================
shadowUsers:
  # 场景 1：单上游，继承 defaultRoute
  - socksUser: user-main
    ssPort: 6897
    ssPwd: change-me-ss-pwd-1
    ipLimit: 6
    socksServers:
      - main
    transport:
      profile: plain
      egress:
        tcpCodec: zlib-stored

  # 场景 2：增强档双路子集均衡 + 仅 gemini 走 main-udp2raw（0% 常规流量漏到 main）
  - socksUser: user-weak
    ssPort: 6898
    ssPwd: change-me-ss-pwd-2
    ipLimit: 10
    socksServers:
      - vps247-v6a
      - vps247-v6b
      - main-udp2raw
    transport:
      profile: weak
      udpHop: false
      udp2raw: true
      udpMtu: 1260
    route:
      enabled: true
      rules:
        - keyword:gemini proxy:main-udp2raw
        - domain:google.com proxy:vps247-v6a,vps247-v6b
        - geosite:cn direct
        - geoip:cn direct
        - 192.168.0.0/16 direct
        - default proxy:vps247-v6a,vps247-v6b

  # 场景 3：单主上游 + 仅 gemini 走 main（0% 常规流量均衡到 main）
  - socksUser: user-hy
    ssPort: 6896
    ssCipher: chacha20-ietf-poly1305
    ssPwd: change-me-ss-pwd-3
    ipLimit: -1
    socksServers:
      - vps247-hysteria
      - main
    transport:
      profile: plain
    route:
      enabled: true
      rules:
        - keyword:gemini proxy:main
        - domain:google.com proxy:vps247-hysteria
        - geosite:cn direct
        - geoip:cn direct
        - 192.168.0.0/16 direct
        - default proxy:vps247-hysteria
```

---

## 2. `rssServer` 运行配置（`deploy/rss-svr/start.sh`）

`rssServer` **没有 `conf.yml`**，全部参数通过 [deploy/rss-svr/start.sh](../deploy/rss-svr/start.sh) 环境变量 + CLI 参数 + 独立凭据文件提供。

### 2.1 `start.sh` 分层变量（均可经环境变量覆盖）

| 分段 | 关键变量（默认值） | 说明 |
| --- | --- | --- |
| **1. 服务端口与进程标识** | `PORT=9900`、`FIXED_UDP_PORT=9910`、`HTTP_SERVER_PORT=8082` | 主 SOCKS/Native 端口、固定 UDP-first 入口端口、HTTPS 控制面端口（RPC 默认 `PORT+1=9901`，不得与前述端口或 `udpHopPorts` 冲突）。 |
| **2. 发布归档与 stdout 轮转** | `MAX_BACKUP_COUNT=5`、`APP_LOG_FILE=./app.out`、`APP_LOG_MAX_BYTES=33554432`、`APP_LOG_KEEP=3`、`APP_LOG_DISCARD_BYTES=536870912` | 历史 JAR 保留份数与 `app.out` `copytruncate` 轮转阈值（每日 03:00 cron）。 |
| **3. 协议出口、流控背压与 FakeEndpoint** | `TCP_EGRESS_CODEC=auto`、`GLOBAL_TRAFFIC_ENABLED=false`、`GLOBAL_UDP_MAX_PENDING_BYTES=131072`、`GLOBAL_UDP_MAX_PENDING_PACKETS=256`、`FAKE_ENDPOINT_RECOVER_WAIT_MILLIS=1200`、`FAKE_ENDPOINT_SERVER_EXPIRE_SECONDS=3600` | 默认开启 `auto` 出口探测与 TCP/UDP 背压、关闭 JVM 整形队列。 |
| **4. 服务端 DNS 缓存** | `DNS_CACHE_ENABLED=true`、`DNS_CACHE_STORAGE=MEMORY`、`DNS_CACHE_MAXIMUM_SIZE=256`、`DNS_CACHE_MAXIMUM_BYTES=65536`、`DNS_CACHE_SERVE_EXPIRED=true`、`DNS_CACHE_PREFETCH=false` | 服务端仅保留轻量内存缓存，长效缓存由 `rssClient` 持有。 |
| **5. JVM 配额、线程与调试** | `JVM_XMS=128m`、`JVM_XMX=160m`、`JVM_MAX_METASPACE=80m`、`JVM_CODE_CACHE=64m`、`JVM_MAX_DIRECT=160m`、`REACTOR_THREADS=1`、`NETTY_MAX_ORDER=8`、`FLOW_DEBUG_FLAGS=0` | 按 1 vCPU / 896 MiB 整机基线收口；大规格主机可用环境变量覆写。 |
| **6. 派生启动参数** | `GC_OPTIONS`（默认 `-XX:+UseSerialGC -XX:-OmitStackTraceInFastThrow`）、`MEM_OPTIONS`、`APP_OPTIONS`、`DUMP_OPTS` | 由上方变量统一拼装。 |

### 2.2 `RssServer` CLI 启动参数

源码对应 [RssServer.java](../rxlib/src/main/java/org/rx/util/rss/RssServer.java)。

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-port=<n>` | 必填（`9900`） | 主监听端口。 |
| `-shadowMode=1` | `1` | 启用 RSS Server 模式。 |
| `-shadowUser=<u:p@host:port>` | 必填（读取 `transport/shadow-user`） | 服务端内部认证账号口令。 |
| `-rpcPort=<n>` | `port + 1`（`9901`） | 控制面 RPC 端口（Native v4 `RXU4`，同号绑定 TCP+UDP）。 |
| `-rpcAuthSecret=<secret>` | 省略则派生 | 可选显式 RPC `FAST` 认证密钥（也可通过 `RSS_RPC_AUTH_SECRET` 环境变量传入）。 |
| `-fixedUdpPort=<n>` | `0`（脚本设 `9910`） | 固定外部 UDP / 托管 `udp2raw` 目标解复用端口。 |
| `-udpHop=0\|1` / `-udpHopPorts=20000-20511` | `1` / `20000-20511` | 按需启用 512 端口（256 对）UDP 跳跃池。 |
| `-managedUdp2raw=0\|1` | `0`（脚本设 `1`） | 开启服务端托管 `udp2raw` 租约（配套 `-udp2rawBin`、`-udp2rawRawMode`、`-udp2rawAuthMode`、`-udp2rawListenHost`、`[ :: ]` 启用双栈 IPv6、`-udp2rawListenPort`、`-udp2rawSecret`）。 |
| `-tcpEgressCodec=<mode>` | `auto` | `auto`（推荐，自动识别 `none`/`zlib-stored`/`http`）或单一编码。 |
| `-handshakeMode=<mode>` / `-securityMode=<mode>` | `lightweight` / `fast` | 与客户端五维正交配置对齐。 |
| `-tcpCipherPorts=...` / `-udpCipherPorts=...` | 同默认表 | 服务端强制加密端口表（非空时分别要求 `RSS_TCP_AES_KEY` / `RSS_UDP_AES_KEY`）。 |
| `-tcpCompressionLevel=1..9` / `-udpMtu=<n>` / `-maxBusinessInflateBytes=<n>` | `3` / 继承 / `4194304` | 业务 zlib 压缩级别、MTU 上限、单流解压输出上限。 |
| `-debug=0\|1` | `0` | 是否开启调试日志。 |

### 2.3 服务端凭据与私有环境文件

- **`transport/` 目录**（启动脚本自动读取，勿提交仓库）：
  - `transport/tcp-key` → 导出 `RSS_TCP_AES_KEY`
  - `transport/udp-key` → 导出 `RSS_UDP_AES_KEY`
  - `transport/shadow-user` → 注入 `-shadowUser`
- **`/home/rss-svr/wow-endpoint.env`**（可选，须为 `root:root` 且权限 `0600` 的常规非符号链接文件）：
  - `RSS_WOW_CLIENT_ID`、`RSS_WOW_WRITER_KEY`、`RSS_WOW_QUERY_KEY`、`RSS_WOW_HTTP_CERTIFICATE_PATH`。

---

## 3. `rssClient` 启动脚本配置段（`deploy/rss/start.sh`）

[deploy/rss/start.sh](../deploy/rss/start.sh) 顶部同样按 4 层组织：

| 分段 | 关键变量（默认值） | 说明 |
| --- | --- | --- |
| **1. 服务端口与进程标识** | `PORT=6885`、`HTTP_SERVER_PORT=8082` | 本地 SOCKS 监听端口与内部 HTTP 端口。 |
| **2. 发布槽位、热切排空与归档** | `DEPLOY_SLOTS=(a b)`、`DEPLOY_MODE=replace`、`MAX_LIVE_PROCESSES=2`、`STARTUP_WAIT_SECONDS=45`、`DRAIN_TIMEOUT_SECONDS=180`、`MAX_BACKUP_COUNT=5`、`LOG_RETENTION_DAYS=2` | A/B 槽位平滑替换、排空等待与历史包/日志清理。 |
| **3. 线程模型、流控、FakeEndpoint、DNS 与 RRP** | `REUSE_PORT_BIND_COUNT=2`、`REACTOR_THREAD_AMOUNT=8`、`GLOBAL_TRAFFIC_ENABLED=false`、`FAKE_ENDPOINT_REGISTER_WAIT_MILLIS=4000`、`FAKE_ENDPOINT_CLIENT_EXPIRE_SECONDS=300`、`DNS_INTERCEPTOR_BREAKER_OPEN_MILLIS=0`、`RRP_SERVER_ENABLED=false`、`FLOW_DEBUG_FLAGS=0` | `fakeEndpoint` 服务端 TTL（3600s）须大于客户端 TTL（300s）；直连 DNS 默认 `192.168.31.1:53`。 |
| **4. 派生 JVM 与应用启动参数** | `MEM_OPTIONS`（`-Xms1g -Xmx2560m -XX:MaxDirectMemorySize=3g`）、`GC_OPTIONS`（G1 `MaxGCPauseMillis=50`）、`APP_OPTIONS`、`JDK21_MODULE_OPTS` | 由上方变量统一拼装。 |

---

## 4. 热重载与常见校验排错

- **修改 `conf.yml` 的安全方式**：先备份，再写入临时文件后原子 `mv` 覆盖，观察 `logs/rss-<slot>_info.log` 出现 `rssConf reload ok`（约 5–30 秒，取决于托管载体与上游初始化）。
- **常见 `Invalid config rss` 原因**：
  1. `route.rules` 中 `proxy:<id>` 引用了不存在、`weight <= 0` 或不在该用户 `socksServers` 列表中的上游 ID；或 `proxy:id1,id2` 包含空段、空白或重复 ID。
  2. `plain` 用户开启了 `udpHop: true`、`udp2raw: true`、`protocol: native` 或 `zeroRtt: true`。
  3. 同时开启 `udpHop: true` 与 `udp2raw: true`。
  4. `udp2raw: true` 的用户绑定了既非 `managedUdp2raw: true` 也非 `type: udpclient` 的上游。
  5. `rpcMinSize`/`rpcMaxSize` 不满足 `0 <= min <= max <= 64` 且 `max >= 1`。
  6. `managedUdp2raw.cipherMode` 被设为非 `none`。
