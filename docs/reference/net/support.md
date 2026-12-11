# 辅助支持模块 (org.rx.net.support)

提供给高级网络组件（尤其是 DNS 和 Proxy）的路由与域名规则匹配底层支持。它使用了高性能的数据结构，以极低延迟完成大量规则的命中匹配。

## 核心类介绍

- **`UltraDomainTrieMatcher`**:
  基于双数组 Trie 的域名后缀匹配器。`DomainDoubleArrayTrie` 整类已注释，不再使用。

- **`V2RayGeoManager` / `GeoSiteMatcher` / `IpGeolocation`**:
  V2Ray `geoip.dat` / `geosite.dat` 与 IP 归属。`match`、`resolve` 一类 API 首次调用只触发后台加载，可能暂时返回 false 或 null；配置期要同步生效时调用 `compile` 或 `waitLoad`。没有 `GeoManager` 这个类。RSS 规则入口是 `org.rx.util.rss.UserRuleMatcher`，默认规则为 `geosite:cn direct`、`geoip:cn direct`、`default proxy`。默认远程下载地址已迁移至 `:6500/rx/geoip.dat` 与 `:6500/rx/geosite.dat`（携带 `rtoken`）。

- **`GeoIPSearcher`**:
  Country / City 双库隔离与按需懒加载 IP 归属地查询器。`GeoIPSearcher.INSTANCE` 维护完全独立的 `COUNTRY`（默认 `geoip.mmdb`、`:6500/rx/Country.mmdb`，热点功能）与 `CITY`（默认 `geoip-city.mmdb`、`:6500/rx/City.mmdb`，非热点业务按需查询）两套 `DatabaseReader`、锁、缓存和配置代际；两库缓存大小、过期时间与 `CHMCache` 容量均由 `RxConfig.net.geoIp`（`rx.yml` `app.net.geoIp.*` / 同名系统属性）统一配置，默认 `countryCacheMaximumSize=4096` / `countryChmCacheSize=4096`、`cityCacheMaximumSize=256` / `cityChmCacheSize=256`、`expireMinutes=10`：
  - `lookup(ip)` / `resolveIp(ip)` / `lookupCountry(ip)` / `waitLoad()` / `refreshCountry()` 仅操作 Country 库，绝不触发 City 初始化或下载；`RssClientHttpHandler` 显式调用 `lookupCountry`。
  - `lookupCity(ip)` / `waitLoadCity()` / `refreshCity()` 仅操作 City 库，无跨库 fallback。
  - 加载时依据 `metadata.getDatabaseType()` 固定库类型，消除 Country miss 时 `tryCity` 异常探测；热路径缓存命中无 Reader 借用原子开销，miss 使用轻量 refcount 保证并发 `close()` 安全。
  - Netty EventLoop 线程首次冷启动不阻塞 I/O，异步投递至 `Tasks` 并立即返回 `NOT_READY`；下载支持流式落盘与字节上限（Country 64 MiB / City 128 MiB）、MMDB 魔数及探针校验、Windows MMAP 版本文件回退与 `.active` 原子指针，日志自动脱敏 `rtoken` 与代理凭据。
  - 显式本地单库构造 `new GeoIPSearcher(File)` 保留单库语义（City 文件 `lookup` 返回城市，`lookupCountry` 返回 `city=null`；Country 文件 `lookupCity` 返回 `UNKNOWN_IP` 且不联网）。

- **`PublicSuffixMatcher`**:
  公共后缀列表（Public Suffix List）解析器，可将类似 `www.sub.example.com.cn` 准确提取为根域名 `example.com.cn`，从而提升 DNS 缓存和 Cookie 管理等场景的准确率。

- **`EndpointTracer` / `Sockets.newUnresolvedEndpoint`**:
  网络连接端点追踪与未解析地址构造入口。未解析地址统一使用 `InetSocketAddress` 表达，字面量 IP 会转为已解析地址，域名保持 unresolved，避免触发本机 DNS。

---

## 核心实现细节

### UltraDomainTrieMatcher
高性能双数组 Trie 域名后缀匹配器。

| 特性 | 说明 |
|------|------|
| **Suffix Compression (Tail)** | 共享后缀存储，大幅降低内存占用 |
| **Zero-Allocation 查询** | 使用 `Window` 滑动窗口 + `CompactLabelMap` 扁平哈希，无临时对象分配 |
| **FastThreadLocal 零拷贝** | 查询过程不生成中间字符串，直接基于原始字符数组比较 |
| **CompactLabelMap** | 自定义开放寻址哈希表，替代 fastutil 运行时依赖，序列化友好 |

**复杂度：**
- 构建：O(N × L)，N 为规则数，L 为平均域名长度
- 查询：O(L)，与规则数无关

### GeoSiteMatcher
V2Ray GeoSite 格式规则匹配器，支持完整规则类型。

| 特性 | 说明 |
|------|------|
| **四层匹配策略** | 按优先级：①后缀 (Trie) ②完整 (HashSet) ③关键词 (Aho-Corasick) ④正则 (Regex) |
| **Aho-Corasick 多模式** | 使用 `hankcs/AhoCorasickDoubleArrayTrie` 实现 O(N) 多关键词匹配 |
| **零分配 Case-Insensitive** | `LowerAsciiCharSequence` 包装器避免 toLowerCase 字符串分配 |
| **线程安全 Regex** | `ReusablePattern` 使用 `FastThreadLocal<Matcher>` 避免重复编译 |

**规则格式支持：**
- `domain:example.com` - 后缀匹配（默认）
- `full:example.com` - 完整匹配
- `keyword:example` - 关键词包含
- `regexp:.*example.*` - 正则匹配

### 地址字面量
`UdpManager.addressType` 按字面量选择 SOCKS 地址类型：IPv4、IPv6，其余当域名。`Sockets.parseIpAddress` 对带 `%` 的 IPv6 保留 zone。`Sockets.isPrivateIp` 覆盖 IPv4 站点本地/回环/链路本地，以及 IPv6 site-local（`fec0::/10`）；ULA（`fc00::/7`）不在此范围内。

## 适用场景
- `socks` 代理和 `dns` 模块背后的核心路由引擎。
- 业务方需要高性能、大数据量的域名或 IP 归属地判断引擎。
