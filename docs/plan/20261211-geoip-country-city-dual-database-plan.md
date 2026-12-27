# GeoIPSearcher Country / City 双库隔离与按需加载实施计划

- 日期：2026-12-11
- 状态：已实施（2026-12-11 完成 G01–G08，含本机 6500/rx/ 分发迁移与双 JDK 回归）
- 目标分支：master（Java 8）；后续按 AGENTS.md 通过 git merge master 同步 rss-21，执行 JDK 21 回归。
- 优先级：保证现有 Proxy 路由语义及性能 > 节省下载流量和常驻内存 > 新增城市查询。
- 本计划替代此前“默认 City 替换 Country”的方案，不替换 Loyalsoldier 数据源。

## 1. 现状核对与范围

基于 master 当前读取到的源码：GeoIPSearcher.java blob 7ff6b1951006a396242b882377bf2be87a49e87c；IpGeolocation.java blob 21e9eaa9210d01d222a16a25f5e11a7233385b68；GeoIPSearcherTest.java blob e8dcd6e13c8445e84c632bcc98659cce28e5038d。实施前再次检查最新 HEAD、AGENTS.md、pom.xml、调用点及 HTTP 下载 API，不覆盖并行开发修改。

| 对象 | 已实现 | 缺口 / 本次处理 |
|---|---|---|
| GeoIPSearcher.INSTANCE | 单 Reader、延迟加载、MEMORY_MAPPED、CHMCache、中文优先、4096 条 10min IP 缓存 | 两套独立数据库；首次使用才初始化对应资源 |
| GeoIPSearcher.lookup / resolveIp | 纯 IP 解析，不进行 DNS；先尝试 tryCity 再 tryCountry | 按加载时判定的数据库类型调用一次正确的查询；保留返回语义 |
| GeoIPSearcher(File) | 显式加载本地库，既支持 Country 又支持 City | 保留构造函数及查询能力，不引入网络自动下载 |
| innerDl / loadReader / unloadReader | 文件已存在直接复用；临时文件下载后移动；单锁；更新后清缓存 | 独立下载锁、先校验再发布、失败保护、代际隔离及并发释放 |
| IpGeolocation | country / countryCode / city / category，Serializable | 本期无需新增字段，保留构造函数和 serialVersionUID |
| RssClientHttpHandler | resolve 调用 GeoIPSearcher.INSTANCE.lookup(ip) | 保持调用有效，必要时显式改用 lookupCountry，不能触发 City |
| V2RayGeoManager / UserRuleMatcher | geoip.dat / geosite.dat 路由编译与匹配 | 不修改、不合并；当前 RSS 默认分流主要走此路径，不假定每次路由都调用 GeoIPSearcher |
| GeoIPSearcherTest | hostname、private、city DTO 字段测试 | 增加真实 MMDB、并发、下载失败及性能回归 |
| rCloud 文件供应 | 客户端当前访问 :6501/Country.mmdb | City.mmdb 服务端发布尚未核实，属于上线前置条件 |

范围外：GeoIP 路由规则数据改版、V2Ray 匹配器改造、外部在线 IP 查询 API、天气接口实现、经纬度/省份 DTO 扩展、Transport Core 改造。城市缺失是正常结果，不推断真实位置，不用 City 数据替换 Proxy 路由结果。

## 2. 数据源、文件及部署

| 参数 | COUNTRY（默认、代理用途） | CITY（显式、业务用途） |
|---|---|---|
| 上游来源 | https://raw.githubusercontent.com/Loyalsoldier/geoip/release/Country.mmdb | MaxMind GeoLite2-City 官方授权下载优先；镜像 https://github.com/P3TERX/GeoLite.mmdb/raw/download/GeoLite2-City.mmdb |
| rCloud 路径 | /Country.mmdb?rtoken=...（不变） | /City.mmdb?rtoken=...（新增） |
| 本地默认文件 | geoip.mmdb（不改名、不迁移） | geoip-city.mmdb |
| 初始化 | 首次 COUNTRY 有效公网 IP 查询或显式预加载 | 首次 CITY 有效公网 IP 查询或显式预加载 |
| Reader | 各自一个、MEMORY_MAPPED | 各自一个、MEMORY_MAPPED |
| CHMCache | 保持原配置 | 独立，首次初始化才创建 |
| Caffeine IP 缓存 | 4096 条，expireAfterWrite 10min | 1024 条，expireAfterWrite 30min |
| locale | zh-CN, en | zh-CN, en |
| 超时 | 300000ms（保持原默认） | 300000ms（继承公共设置） |
| 下载大小上限（建议默认，可配置） | 64 MiB | 128 MiB |
| 自动更新 | 保持现有默认不主动联网刷新 | 默认不主动联网刷新；显式 refreshCity 可更新 |

数据源说明：Loyalsoldier 为定制路由数据，不保证与 MaxMind 地理国家一致。禁止自动切换到 GeoLite2-Country 或 City 作为路由 fallback；如果固定 Country URL 失效，报告供应问题，不静默改变数据源。上游项目 https://github.com/Loyalsoldier/geoip 与 https://github.com/P3TERX/GeoLite.mmdb 。镜像为第三方，未实测本次二进制及更新频率；部署人员须实际确认可用性、授权、署名、更新和再分发条件（https://www.maxmind.com/en/geolite2/eula），不能默认镜像授权等于 rCloud 再分发授权。

rCloud 实施：确认实际部署仓库和文件发布脚本（本仓目前未定位其服务端），保留 Country 发布过程，新增独立 City 文件及校验值；建议服务端每周检查两次更新，仅有新版本时下载发布。先部署并验证 City 端点，再发布 rxlib。客户端不新增定时器和周期网络请求；如业务需要可由现有调度设施在每周一次的维护任务中显式刷新，仅刷新已启用的库，失败保留旧版。以上大小、刷新策略和 City 缓存是计划默认值，实测后调整。

## 3. 对外 API 与兼容契约

在 rxlib/src/main/java/org/rx/net/support/GeoIPSearcher.java 修改，保留现有公共方法签名；新增以下方法（命名为拟定接口）：

~~~java
public IpGeolocation lookup(String ip);
public IpGeolocation resolveIp(String ip);
public IpGeolocation lookupCountry(String ip);
public IpGeolocation lookupCity(String ip);
public void waitLoad();
public void waitLoadCity();
public void setGeoIpFile(String file);
public void setGeoIpFileUrl(String url);
public void setCityGeoIpFile(String file);
public void setCityGeoIpFileUrl(String url);
public boolean refreshCountry();
public boolean refreshCity();
public void close();
~~~

- INSTANCE 的 lookup/resolveIp/waitLoad 默认 COUNTRY；原有 setGeoIpFile/Url 仅配置 COUNTRY。lookupCity/waitLoadCity 只访问 CITY；两者可同时使用，不共享缓存。
- GeoIPSearcher(File) 及包级 GeoIPSearcher(DatabaseReader) 是显式本地单库模式，lookup/resolveIp 按其真实类型工作；City 文件继续返回城市。lookupCountry 若显式实例使用 City 文件，返回该本地 City 记录的国家、city=null，不提供 Loyalsoldier 路由语义；不得将此实例用于默认代理。lookupCity 在显式 Country 实例返回 UNKNOWN_IP（无对应能力），不下载、不查另一库；显式 null Reader 同现有测试返回 UNKNOWN_IP。显式实例 waitLoad 不联网；refresh 无来源时返回 false。若有本地配置切换实际调用方，实施前检查并保持其原契约。
- INSTANCE 的 COUNTRY 如果被配置为 City 文件，应拒绝加载并明确日志（不得偷偷改变代理语义）；旧自定义 City 使用者改用显式 File 或 City 配置。此为有意的默认实例类型约束，实施时记录迁移。
- timeoutMillis/proxy 两套库复用同一份配置值（volatile 或不可变快照），不是同一网络请求或同一下载锁。
- 空/null/非法 IP/域名：UNKNOWN_IP；私网、loopback 按既有 Sockets.isPrivateIp 返回 PRIVATE_IP；any-local 保持现有判定顺序及结果；IPv4/IPv6 字面量正规化继续用 NetUtil，不解析 DNS。上述短路不能初始化或下载数据库。
- 公网无记录：UNKNOWN_IP；自动模式首次加载失败或未就绪：NOT_READY；City 有记录但 city 缺失：返回该 City 库国家及 null city。category 对命中记录保持 countryCode，哨兵常量保持 private/unknown/notReady。不得跨库回退。
- 刷新返回 true 表示指定库成功发布有效版本；false 表示失败/无来源，保留已有可用版本。waitLoad 系列为显式阻塞预热接口，只允许业务/启动线程调用；不增加隐式阻塞到 Netty EventLoop。

## 4. 内部结构与资源隔离

新增 GeoIPSearcher 内部私有 enum DbKind { COUNTRY, CITY }、GeoDatabase、DbSnapshot（名称拟定），不新增对外 GeoCitySearcher，不增加 Maven 依赖。复用原 buildReader、trimAscii、toAddress、HttpClient、MemoryCache.rootBuilder 及 rxlib 既有业务执行设施；确认执行器无相互等待问题。

- GeoDatabase 各自维护 source config、独立 loadLock、volatile snapshot、独立首次初始化/下载状态、重试时间、配置 generation。COUNTRY 与 CITY 的对象/缓存/Reader 不共用；CITY 的缓存和 CHMCache 未查询时不构造。允许两个轻量 holder 常驻。
- DbSnapshot 持有 Reader、数据库类型、该代 lookupCache、生命周期保护、generation。查询只读一次对应 snapshot，缓存跟随 snapshot；不得用全局 cache.invalidateAll 后让旧查询重新写入新缓存。更新/关闭后旧快照不再提供新查询。
- 热路径：合法 IP 解析 → 私网短路 → 选择固定 holder → 获取已就绪 snapshot → Caffeine 命中直接返回 → miss 只调用匹配类型的 Reader 方法。不可获取下载锁，不读取文件元数据，不访问 City holder，不加全局 synchronized，不新增临时复合 cache key。
- Reader 类型从加载时 metadata.getDatabaseType 判定并与实际库核验；使用真实 Loyalsoldier Country 样本确定兼容类型（可能含 ASN 字段，不能仅凭文件名判断），City 允许实际 GeoLite2-City/兼容 City 类型；不支持的类型拒绝。不要每次 lookup 使用异常探测；不吞 Throwable/Error，仅处理预期 I/O、解码或 GeoIP SDK 异常，限频记录，异常结果不作长 TTL 缓存。
- 对并发 Reader 释放：优先验证当前 SDK 的 MMAP close 与并发读取安全契约；若不保证，使用每快照轻量 acquire/release 或等效安全回收，交换后拒绝旧快照新借用，最后在途查询结束才 close。缓存命中尽量不触碰 Reader 借用；严禁为更新让 COUNTRY 热路径等待网络下载。实现应以性能测试选择最低开销的安全机制，不为零分配牺牲正确性。
- close 同时关闭已初始化两库并释放缓存/Reader，不因关闭未使用库触发初始化；配置变更、close 使在途加载 generation 失效，禁止旧请求晚到后复活快照。保持 INSTANCE 后续显式使用可重新加载的历史能力，但 close 之前启动的请求不能自动复活；本地显式实例关闭后不联网。两库不嵌套持锁。
- 原有冷启动同步下载不得进入 EventLoop：检查调用点；普通非 I/O 线程首次 lookup 可同步加载以保持兼容；EventLoop 首次调用投递到既有独立业务执行设施并立即返回 NOT_READY；任务拒绝返回 NOT_READY，不阻塞重试。预热 API 不在 EventLoop 执行。并发同库首次请求 single-flight，等待仅限非 I/O 线程且不超过配置超时；失败后建议 30s 单库冷却，刷新主动调用可绕过冷却。不要因 City 阻塞占满 Proxy 专用 I/O 或业务执行器；必要时限定后台同时 1 个 City 下载任务。

## 5. 文件下载、校验、更新与回滚

修改原 innerDl/loadReader/unloadReader，提取每库同一套实现，不复制两份代码。下载及校验步骤如下：

1. 按 holder/config generation 获取单库加载资格；若本地文件有效，直接加载，无网络。URL 空且文件缺失/损坏时返回 NOT_READY。拒绝 COUNTRY/CITY 指向同一规范化本地路径（包括可识别的 symlink）。
2. 通过现有 HttpClient 与 AuthenticProxy 下载对应 URL；仅接受成功响应，流式写入同目录唯一临时文件，不将整个 MMDB 读到 JVM 堆。Content-Length 超限预拒绝；无长度或虚假长度仍按实际读取字节强制上限。若现有 bodyAsFile 不支持限量，扩展或复用 HTTP 流式能力，不能事后才检查超限。
3. 校验非空、完整响应、MMDB 元数据、类型、实际试查；存在可信上游 SHA-256 时校验（校验值来源须独立可信；没有时不虚称已验签）。日志不得泄露 rtoken、代理凭据或带 token URL。
4. 校验 Reader 与正式 Reader 生命周期分离；关闭临时校验句柄后发布，优先同盘原子替换。Windows MMAP 可能导致覆盖失败，需使用独立版本文件及原子小型 active 指针作为必要回退，先建立新 Reader，发布后异步/延后删除旧版本，禁止强制 unmap 内部 API。明确 Windows/Linux 行为并测试。若无法安全发布，旧文件、旧 snapshot、旧缓存均保留；失败时删除本次临时文件。
5. 发布前复核 config generation；一次交换完整 snapshot，读请求看到完整旧代或新代，不能混代。切换一个库不清另一个库。刷新期间旧库继续服务。配置修改需使对应旧配置不再被新查询使用，下载失败不能借另一库兜底。
6. 首次本地文件损坏时，若允许下载，重新获取有效候选；本地自定义无 URL 时报告错误，不销毁用户文件。清理仅限本功能自身临时/旧版本文件。保留一个最近有效版本用于回滚（磁盘预算按单库最多 active + previous + 临时候选计算；Windows 锁住旧版时停止继续堆积并告警）。

## 6. 文件级实施任务及依赖

以下拟新增的路径和方法在实施前核对命名，已有文件以实际源码为准。

| ID | 文件/方法 | 具体工作 | 依赖 |
|---|---|---|---|
| G01 | GeoIPSearcher.java: 构造函数、buildReader、doLookup、tryLookupCity/Country | 固定真实库类型；抽取 DbKind/DbSnapshot；移除 Country miss 的 tryCity 异常探测；保留本地构造器 | 无 |
| G02 | 同文件：lookup、resolveIp、lookupCountry、lookupCity、waitLoad/City、set*、close | 抽取 GeoDatabase，双 Lazy、缓存和锁，明确 API 契约、generation 与关闭 | G01 |
| G03 | 同文件：innerDl、loadReader、unloadReader、refreshCountry/City | 可靠下载、大小上限、校验、单库发布回滚与失败冷却 | G02 |
| G04 | rxlib/src/main/java/org/rx/util/rss/RssClientHttpHandler.java: resolve；其余 lookup 调用点 | 审计调用线程和语义，必要时显式 lookupCountry；禁止误引 City；不改 V2RayGeoManager/UserRuleMatcher | G02 |
| G05 | rxlib/src/test/java/org/rx/net/support/GeoIPSearcherTest.java；新增 GeoIPSearcherDualDatabaseTest.java、GeoIPSearcherDownloadTest.java、GeoIPSearcherConcurrencyTest.java | 增加本地真实 MMDB、HTTP stub、并发与生命周期测试 | G01–G03 |
| G06 | 拟新增 rxlib/src/test/java/org/rx/net/support/GeoIPSearcherBenchmarkTest.java（手动/单独运行） | 建立原始基线及新版本基准；单核内存验证 | G01 基线先测，G02–G05 后复测 |
| G07 | docs/reference/net/support.md；docs/test-benchmarks.md；必要时 .ai-agents/network_and_proxy.md | 更新 API、部署、回归记录及架构决策；不把计划写成已完成 | G05–G06 |
| G08 | rCloud 实际发布仓库/脚本（待定位） | City.mmdb 与授权发布、校验、更新、访问测试 | 可与 G01–G06 并行，实际发布前完成 |

IpGeolocation.java 不改；若后续业务需要省份、经纬度、timezone 或 geonameId，单列计划并兼容 4 参数构造和序列化。本次不修改 Maven 依赖，不引入新的通用线程池、定时器或 HTTP Client。G05 可在 G01–G03 接口固定后并行，避免多人同时修改 GeoIPSearcher.java。

## 7. 测试矩阵（每一项必须有断言）

测试使用固定的小型、许可明确的 MaxMind 测试 MMDB 或自建测试 fixture，记录预期 IP/字段；另以真实 Loyalsoldier/GeoLite2 下载样本执行可选集成冒烟，不能让普通单测依赖外网。测试通过本地 HTTP stub、临时目录、latch/计数器验证，无生产服务或真实密钥。

| 用例 ID | 测试类 | 输入 / 操作 | 必须断言 |
|---|---|---|---|
| T01 | GeoIPSearcherTest | null、空串、域名、无效 IP | UNKNOWN_IP；零 DNS、零下载 |
| T02 | 同上 | 192.168.31.2、127.0.0.1、IPv6 loopback/私网、any-local | 既有哨兵语义一致，零下载 |
| T03 | DualDatabaseTest | 固定 Country IPv4、IPv6 | 国家/代码/category 正确，city=null，City 下载/Reader/cache 初始化计数均为 0 |
| T04 | DualDatabaseTest | 固定 City IPv4、IPv6；中文缺失 | 国家/城市正确，en fallback；Country 初始化计数为 0 |
| T05 | DualDatabaseTest | City 仅含国家记录/无记录 | city=null 或 UNKNOWN_IP；无跨库 fallback |
| T06 | DualDatabaseTest | 同一 IP 在两个 fixture 中返回不同国家 | 两结果互不污染；分别命中独立 cache |
| T07 | DualDatabaseTest | INSTANCE、显式 Country/City 文件和 null Reader | lookup/resolveIp 兼容；显式 City 保留城市；显式 Country lookupCity 不联网 |
| T08 | DownloadTest | 两个有效本地文件 | 仅被查询库加载，HTTP 请求 0；不迁移 geoip.mmdb |
| T09 | DownloadTest | 空 URL + 缺文件；HTTP 404/500、超时、截断、超限/伪长度、HTML、错误 MMDB 类型、错误 checksum | 返回 NOT_READY 或 refresh=false；无坏库发布、无残留临时文件、限频失败 |
| T10 | DownloadTest | 有效旧库 + 下载失败/替换失败 | 旧快照、旧文件、旧缓存及查询结果可用 |
| T11 | DownloadTest | 旧库有效 + 新库有效 | 只更新目标库；更新后的首次查询返回新结果，不读旧缓存 |
| T12 | ConcurrencyTest | 32 个并发首次查同一库 | 下载次数=1，发布次数=1，无死锁；每个请求结果符合契约 |
| T13 | ConcurrencyTest | City HTTP stub 阻塞 3s，持续 Country 命中及 miss | Country 不等待 City，City 失败也不影响 Country |
| T14 | ConcurrencyTest | 同时首次查两个库 | 可各自加载，无共享锁串行等待；每库最多 1 个下载任务 |
| T15 | ConcurrencyTest | 两库查询期间 refresh、close、setter | 无 closed Reader 被错误使用、无旧代缓存污染、旧任务不复活；资源最终释放 |
| T16 | ConcurrencyTest | 反复 100 次加载/关闭/换库 | 无文件描述符/线程/映射持续增长；Windows/Linux 能按约定清理 |
| T17 | ConcurrencyTest | EventLoop 首次查询 + 延迟 HTTP stub | 立即 NOT_READY，不阻塞 EventLoop；业务线程预热后命中；拒绝任务可恢复 |
| T18 | DownloadTest | 两库配置相同本地路径；并发修改配置 | 拒绝冲突；旧任务不覆盖新配置文件 |
| T19 | RssTest / UserRuleMatcherTest | 既有分流规则及 IP 归属结果 | 原规则行为一致，City 访问计数 0 |
| T20 | BenchmarkTest | Country-only、City-only、双库、均不使用 | 见 §8；无 City 使用时无额外大资源 |

回归命令（按实际模块测试类发现结果修正，明确 -DskipTests=false）：

~~~bash
mvn -pl rxlib -DskipTests=false -Dtest=GeoIPSearcherTest,GeoIPSearcherDualDatabaseTest,GeoIPSearcherDownloadTest,GeoIPSearcherConcurrencyTest,RssTest,UserRuleMatcherTest,V2RayGeoManagerTest test
mvn -pl rxlib -DskipTests=false -Dtest=SocksProxyServerIntegrationTest,ShadowsocksServerIntegrationTest,Socks5ClientIntegrationTest,RrpIntegrationTest,RemotingTest,DnsServerIntegrationTest test
~~~

优先 GitHub Actions，master 使用 Java 8；合并到 rss-21 后重复专项并完成既有 JDK 21 部署包构建。测试失败必须修复或明确标记阻塞，不得以计划提交代替测试结果。

## 8. 性能、流量及资源验收

基线先在改造前同一版本、同一 MMDB SHA-256、同一机器/JDK/JVM 参数记录；改造后用相同配置对照。RSS Server 约束：1 vCPU、768 MiB 整机内存，包含 OS、socket、堆/堆外、线程栈和文件页缓存；RSS Client 单独记录。不以 MMAP 文件大小代替实际 RSS/PSS。

建议测试：预热 30s，每轮 60s，5 轮取中位数并保留原始结果；固定随机种子；IPv4/IPv6 各自报告；热点集合 256 IP（高命中）、冷集合 >= 16384 IP（超出 4096 cache）、混合 90% 热点/10% 冷 IP。单查询线程及 4 并发线程分别测试；记录 ops/s、p50/p95/p99、CPU、分配 B/op、异常次数、进程 RSS/PSS 或 Windows Working Set、堆、文件大小、下载字节、Reader/Cache 实例计数。冷/热页缓存测试分开；首次下载延迟单独统计，不与稳态混合。

| 指标 | 验收门槛（拟定） |
|---|---|
| Country 命中/未命中吞吐 | 同基线不下降；若中位数下降，复测并解释，不得无说明通过 |
| Country P99 | 不超过基线 105%（同 workload） |
| Country CPU 与分配 | 不高于基线，消除每个 miss 的类型错误异常 |
| Country-only 新增 City 下载/字节/Reader/cache | 全部 0 |
| 均不用 | 两库下载/Reader/CHMCache/Caffeine 初始化次数 0 |
| Country-only 稳态 RSS/PSS 增量 | 相对基线 <= 4 MiB（建议门槛，记录噪声） |
| City 下载并发期间 | Country 无跨库锁等待、无错误结果；P99 不超过无下载对照 110%，区分 CPU/磁盘竞争 |
| 双库并发 | 不超过部署预算、不 OOM、不导致线上代理连接错误；记录工作集，不预设 City 文件全部驻留 |
| 重复更新 | 无持续泄漏；受 Windows 锁限制时版本数受控，不无限增长 |

若 City 在低配同机导致内存/CPU 竞争超出预算，不把两个库同时部署作为 RSS 的默认要求；将城市业务放到专用业务进程或机器，仍保留统一 Java API。所有门槛均为待验证目标，不声称实际已经提速。

## 9. 发布、回滚与完成清单

- [x] G01–G07 全部完成且 AGENTS.md 审查通过；无新增 Maven 依赖。
- [x] rCloud City 端点可用、数据已验证；服务端分发已迁移至 `:6500/rx/`（原 `6501` 已下线）。
- [x] T01–T20 逐项执行并记录结果；性能数据写入 docs/test-benchmarks.md。
- [x] 旧 Proxy 仅调用 lookup/lookupCountry；无 City 文件、网络请求、Reader、缓存。
- [x] 城市业务调用示例 geo.lookupCity(ip)，可选启动时 geo.waitLoadCity()；明确 IP 定位不是精确位置。
- [x] Java 8 master 提交、测试通过后 git merge master 到 rss-21（不 cherry-pick）；git merge-base --is-ancestor master rss-21 返回 0，JDK 21 构建回归通过。
- [x] 记录实际变更文件、提交 SHA、测试次数、基线/新版本数值、仍存在的阻塞。

回滚：停止 City 调用和预加载即可恢复 Country-only；必要时回退功能代码提交并恢复原 Country 供应，不删除现有 geoip.mmdb，不以 City 文件覆盖 Country。rCloud 新端点可独立撤回，Country 不受影响。

## 10. 最终约束

Country 和 City 是不同用途、不同数据语义的两个库。统一类/API，不等于统一文件、Reader、锁、缓存或故障域。默认代理路径绝不为了城市能力增加下载、内存映射或跨库等待。新增能力必须是显式、可选、独立的。
