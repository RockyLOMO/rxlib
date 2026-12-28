# rxlib 网络传输与协议历史测试 / 基准记录

> 本文档按时间顺序汇总 `rxlib` 网络与传输层历次基准测试、A/B 对照实验（含被淘汰方案的数据）及双 JDK 回归结果，用于后续优化的横向基线对比。

---

## 1. 2026-11-24 · `weak` 尾包探测与 `game` 冷启动/跳载基准（Linux 1 vCPU / 768 MiB cgroup）

- **基线提交**：`a22cd28a` / `7a46f427`
- **环境**：Linux 1 vCPU / 768 MiB（no-swap cgroup），独立 Client / Server JVM，对比 `kcptun`（`10:1`、fast、AES、默认压缩）；统计 `tc` 双向 IPv4 字节（扣除 14 B L2 头）。

### 1.1 早期对照与 `zlib` 微基准
- **旧版 `daily` 20 PPS / 5% 名义丢包模拟**：随机丢包恢复 `33 / 83`；突发丢包（平均连续 3 包，反向无丢包）恢复 `1 / 63`。
- **串行 TCP Echo（100 次，150 ms RTT / 5% 双向丢包）**：`weak` `30,551 B`（P99 `792.2 ms`，Max `1,354 ms`，较 kcptun 省流 ~72%）；`daily` `29,346 B`（P99 `644.5 ms`）；`kcptun 10:1` `109,172 B`（P99 `510.1 ms`，Max `694.1 ms`）。
- **1000 PPS UDP（2,000 请求，80 ms RTT / 5% 双向丢包）**：冷启动 `game` `1,561/2,000 (78.05%)` / P99 `213.7 ms` vs `plain` `1,803/2,000 (90.15%)` / P99 `184.9 ms`；热会话 `game` `1,875/2,000 (93.75%)` vs `plain` `1,800/2,000 (90.0%)`。
- **`zlib 6` vs `zlib 3` 微基准**：长文档 `-7.8%` 字节 / `+71%` CPU；短 JSON `-5.1%` 字节 / `+10%` CPU；合成游戏短包 `-0.6%` 字节 / `+21%` CPU；JAR `-0.14%` 字节（因此不默认升级到 `zlib 6`）。

### 1.2 `weak` 尾包探测 A/B（100 串行 SOCKS TCP Echo，164 B/方向，150 ms RTT，5% 随机丢包/方向）

| Seed | 方案 | 双向字节 | P95 / P99 / Max (ms) | Server JVM CPU | cgroup 总 CPU |
| --- | --- | ---: | --- | ---: | ---: |
| 718 | 旧 `weak` | 27,259 B | 547.2 / 1168.3 / 1320.9 | 0.55 s | 1.17 s |
| 718 | **`weak` UDP 探测** | **38,968 B** | **495.5 / 676.5 / 928.0** | 0.63 s | 1.34 s |
| 718 | `weak` TCP 探测 | 36,708 B | 448.1 / 567.8 / 1784.5 | 0.84 s | 2.77 s |
| 718 | `kcptun 10:1` | 110,036 B | 339.3 / 694.9 / 874.9 | 0.38 s | 1.68 s |
| 2063 | 旧 `weak` | 28,526 B | 514.3 / 640.6 / 932.9 | 0.74 s | 1.53 s |
| 2063 | **`weak` UDP 探测** | **35,387 B** | **303.2 / 341.7 / 391.7** | 0.60 s | 1.23 s |
| 2063 | `weak` TCP 探测 | 35,359 B | 397.2 / 522.1 / 624.0 | 0.76 s | 1.76 s |
| 2063 | `kcptun 10:1` | 108,960 B | 334.9 / 576.8 / 2235.2 | 0.43 s | 1.78 s |
| 3491 | 旧 `weak` | 31,907 B | 524.2 / 580.2 / 690.7 | 0.49 s | 1.13 s |
| 3491 | **`weak` UDP 探测** | **38,083 B** | **349.6 / 411.5 / 439.2** | 0.55 s | 1.29 s |
| 3491 | `weak` TCP 探测 | 37,453 B | 347.3 / 498.2 / 638.4 | 0.56 s | 1.35 s |
| 3491 | `kcptun 10:1` | 108,620 B | 333.8 / 581.9 / 1080.9 | 0.27 s | 1.71 s |

- **结论**：`weak` UDP 探测三组种子全过 `< 40,000 B` 且 `<= 1.2x kcptun` P99/Max（流量省 **~65.6%**、cgroup CPU 降 **~25.3%**）；Server RSS 峰值 `135.5–142.0 MiB`，Netty Pooled Direct `4 MiB`，GC 增量 `0 ms`。移包后 Java 21 复测（seed 718）：`36,128 B`，P99 `492.4 ms`，Max `682.0 ms`。
- **突发丢包 + 并发 128 KiB 文件流**（80 ms RTT，Gilbert-Elliott seed 626：2% 进坏态 / 30% 出坏态 / 95% 坏态丢包 / 0.1% 好态丢包）：`weak` `189,159 B`（短流 P99 `460.7 ms`，Max `621.3 ms`）vs `kcptun 10:1` `281,895 B`（P99 `413.1 ms`，Max `631.9 ms`）。

### 1.3 `game` 冷启动与跳载（2,000 UDP 请求，1000 PPS，164 B/方向，MTU 1300，40 ms + 10 ms 抖动，5% 丢包/方向）
- **冷 JVM 新会话**：seed 626 `plain` `1803 / 175.8 ms` vs `game` `1826 / 255.9 ms / 1.21 MB / 0.278 s EL CPU`；seed 718 `plain` `1733 / 199.7 ms` vs `game` `1830 / 194.7 ms / 1.19 MB / 0.272 s`。
- **热 JVM 新会话**：seed 626 `plain` `1801 / 113.6 ms` vs `game` `1885 / 107.7 ms`；seed 718 `plain` `1806 / 99.9 ms` vs `game` `1891 / 102.1 ms`。
- **热会话**：seed 626 `plain` `1801 / 98.6 ms` vs `game` `1904 / 96.2 ms`；seed 718 `plain` `1806 / 100.9 ms` vs `game` `1902 / 98.2 ms`。
- **低→高 PPS 跳载（20→1000 PPS）**：seed 626 `plain` `1796 / 97.9 ms` vs `game` `1906 / 96.5 ms`；seed 718 `plain` `1800 / 97.6 ms` vs `game` `1888 / 105.9 ms`。
- **40 ms RTT / 1% 丢包补充（20 / 200 / 300 PPS）**：`game` `158/160`、`398/400`、`598/600` vs `plain` `155/160`、`393/400`、`591/600`；`game` 堆外分配器 `512 KiB`，0 重复交付，0 OOM。

---

## 2. 2026-11-25 · Linux NetNS 对照与 Windows 热点优化基准

### 2.1 Linux Network Namespace（1 vCPU / 768 MiB 容器，基线 `2ade72bc`）
- **被淘汰方案：P1-01 `weak` 独立 Repair Wire**（100 串行 Echo，164 B/方向）：
  - 150 ms / 5%：seed 718 `36,193 B / 859.3 / 953.9 ms -> 36,513 B / 458.0 / 639.2 ms`；seed 2063 `35,912 / 388.4 / 685.7 -> 33,566 / 370.9 / 717.2`；seed 3491 `38,374 / 395.5 / 425.7 -> 39,059 / 439.7 / 531.2`。
  - 80 ms 突发 + 128 KiB 并发（seed 626）：`188,915 B / 1035.8 / 1153.4 ms -> 179,762 B / 346.6 / 500.5 ms`。
  - **结论**：2/3 Echo 种子流量上升且 seed 3491 延迟恶化，**未合入**。
- **P1-02 TCP 回落省略应用 ACK**（30 ms RTT，4 MiB 不可压缩下载 + 恢复 Echo，3 次中位数）：
  - 双向阻断 UDP：应用 ACK `92 -> 33`，ACK 载荷 `460 -> 165 B`，双向 IP `4,235,449 -> 4,229,960 B`。
  - 下行阻断 UDP：应用 ACK `100 -> 2`，ACK 载荷 `500 -> 10 B`，双向 IP `4,234,583 -> 4,240,905 B`。
- **被淘汰方案：P1-03 `game` 进程级启动预热**（256 次加解密预热，耗时 `1.54–3.26 s` / `0.72–1.15 CPU s`）：冷 JVM seed 626 改善显著（P99 `295.7 -> 179.3 ms`），但 seed 718 P99 反升（`154.2 -> 273.1 ms`）、热态 RSS/GC 上升，**未采用**。
- **OpenTTD 15.3 真实 TCP 客户端经 SOCKS**：seed 626 加入耗时 `7.411 s -> 8.554 s`（双向 IP `45,737 -> 65,710 B`）；seed 718 `8.185 s -> 6.364 s`（`47,882 -> 55,724 B`）。
- **JDK 8 回归**：`219` 运行 / `217` 通过 / `2` 跳过 / `0` 失败。

### 2.2 Windows 热点优化与加密基准（Temurin JDK `21.0.12.1` & `1.8.0_504`，提交 `ded9bbb9` ~ `2f6bed70`）
- **1 小时 UDP 阻断与空闲探测退避**（65 B/探包）：
  - 空闲：探包 `1,800 -> 1`（控制流量 `117,000 -> 65 B`，**-99.94%**），定时器唤醒 `1,800 -> 2`，下次写后 `30 ms` 恢复。
  - 6 s / 20 s / 1 s 周期写入：探包 `1,800 -> 130–132`（**-92.7%~92.8%**），恢复 `30–660 ms`。
- **高 BDP 流与被淘汰的 `daily-w256`**（150 ms RTT，seed 718/2063/3491 均值）：
  - 128 KiB 单写溢出预检 vs 32 KiB 循环中排空（16 MiB @ 8 Mbps）：`17,509,798 -> 17,298,952 B`（**-211 KiB**）。
  - `daily-w256` vs `daily-w64`（16 MiB @ 8 Mbps）：0%/1%/5% 丢包流量分别增加 `+318 KiB` / `+918 KiB (+5.2%)` / `+979 KiB (+5.3%)`，**淘汰**。
- **有界 FEC 累加器复用与 Skip-XOR**（`10,000 × 1,200 B`，seed 17/43/89 均值，`PARANOID` 0 泄漏）：
  - 20 PPS / 1% 丢包：分配 `4,228 -> 49`（**-98.8%**），KiB `17,439 -> 12,539`，CPU `31 -> 20 ms`。
  - 20 PPS / 5% 丢包：分配 `6,381 -> 182`（**-97.1%**），CPU `31 -> 26 ms`，恢复 `536 / 1,510`。
  - 50 PPS / 1% 与 200 PPS / 1%：分配分别降 **-96.0%** / **-90.1%**。
  - **被淘汰方案**（无 `parityCredit` 直发 `DATA`）：60 ms 间隔 + 16 包突发恢复率从 `90.7% (272/300)` 暴跌至 `72.3% (217/300)`，**拒绝**。
- **`game` 滞回降档 / `weak` 低 PPS 微突发 / `zlib 1/3/6`**：
  - `game` 15% 突发→3x→2% 轻丢包：平均副本降至 `2.05x / 2.31x / 2.01x`（20/200/300 PPS），送达 `99.32%–99.37%`；稳态 5% 保持 `99.57%–99.62%`。
  - `weak` 1/2/5 PPS 均匀流 `0` 额外上报；成对微突发发 `19/24/29` parity 包恢复 `4/7/6` 分片。
  - 4 MiB TCP `zlib 1 / 3 / 6`：JSON 压缩比 `0.9% / 0.9% / 0.5%`（耗时 `3.91 / 2.60–3.91 / 7.81–9.11 ms/MiB`）；随机不可压缩流三档均为 `100.1%`（`35.16–37.76 ms/MiB`）。
- **Shadowsocks AEAD 加密优化（`2f6bed70`）**：

| 场景 | JDK 21 优化前 | JDK 21 优化后 | CPU 变化 | JDK 8 优化后 |
| --- | --- | --- | --- | --- |
| TCP `chacha20-ietf-poly1305` 1,400 B | 32.18 ms/MiB (23.3 kpps) | **15.21 ms/MiB (49.2 kpps)** | **-52.7%** | 21.07 ms/MiB (35.6 kpps) |
| TCP `chacha20-ietf-poly1305` 16,383 B | 28.75 ms/MiB (2.2 kpps) | **11.00 ms/MiB (5.8 kpps)** | **-61.7%** | 15.50 ms/MiB (4.1 kpps) |
| UDP `chacha20-ietf-poly1305` 256 B | 76.80 ms/MiB (53.3 kpps) | **54.40 ms/MiB (75.3 kpps)** | **-29.2%** | 70.40 ms/MiB (58.2 kpps) |
| UDP `chacha20-ietf-poly1305` 1,200 B | 34.82 ms/MiB (25.1 kpps) | **17.75 ms/MiB (49.2 kpps)** | **-49.0%** | 25.26 ms/MiB (34.6 kpps) |
| `SaltHistory.newCrypto` (50k 次) | 1,562.5 ns/conn | **~0–312.5 ns/conn (0 MD5)** | — | 312.5 ns/conn |
| TCP `aes-256-gcm` 1,400 / 16,383 B | 12.87 / 5.75 ms/MiB | 11.70 / 6.50 ms/MiB | — | 13.46 / 7.75 ms/MiB |

- **双 JDK 回归（`PARANOID` 0 泄漏）**：每版 JDK 各 `101` 用例（RSS 50 + SS AEAD/Python 互操作 51），`100` 通过、`1` 跳过（Windows）、`0` 失败。

---

## 3. 2026-11-26 · Netty `4.2.21.Final` 升级与双 JDK 回归

- **提交**：`f95c1199` / `1517f6cf` / `bf635b9d` / `7845b55b`
- **依赖校验**：`mvn -pl rxlib dependency:tree -Dincludes=io.netty` 确认全部 `40` 个 `io.netty` 构件（含 `linux-x86_64` / `aarch_64` / `riscv64` Epoll）统一为 `4.2.21.Final`。
- **双 JDK 回归（JDK `21.0.12.1` & `1.8.0_504`，`PARANOID` 0 泄漏）**：
  - RSS + SOCKS5 + `RssTest`（含 `udpHop`/`udpMtu`/`ssCipher` 新用例）：`98` 运行 / `96` 通过 / `2` 跳过（Linux-only）。
  - SS AEAD + `SaltHistory` + 36 组合半关闭矩阵 + Python `cryptography` 互操作：`55` 运行 / `55` 通过。
  - 合计每版 JDK **`153` 用例（151 通过，2 跳过，0 失败，`LEAK: 0`）**。

---

## 4. 2026-11-27 · Transport Core 整合与高丢包 VPS 实测（`182.255.85.247`）

### 4.1 单元测试与双 JDK 回归（提交 `68e7f887`、`8062526c`）
- `TransportCoreTest`：`6/6` 通过（`PARANOID LEAK: 0`：纯 TCP `udpPort()==0`、daily 自适应 UDP、`FRAME_READY` 屏障、背压/半关闭、鉴权拒绝、认证分片 + FEC）。
- DDNS / WoW / RSS 回归（`-DskipTests=false -Dio.netty.leakDetection.level=PARANOID`）：
  - JDK 21：`DdnsJobTest`(6/6) + `WowEndpointTest`(7/7) + `RssReviewFixesTest`(5/5) + `RssTest`(81/81, 2 skip) = **99 run, 0 fail, `LEAK: 0`**。
  - JDK 8：`DdnsJobTest`(6, 1 skip) + `WowEndpointTest`(7/7) + `RssReviewFixesTest`(5/5) = **0 fail, `LEAK: 0`**。

### 4.2 真实高丢包公网 VPS 实测（`182.255.85.247`）
- **环境**：Debian 12、`nftables v1.0.6`、1 vCPU / 960 MiB、公网实测 **10%–15% 丢包 / 181.8 ms RTT**，真实 Shadowsocks `aes-256-gcm` 入站。
- **负载**：两轮交错顺序（R1：`plain -> daily -> weak`，R2：`weak -> daily -> plain`）；每轮含 `512 KiB` 冷下载 + `512 KiB` 热下载 + `256 KiB` 上传 + `58 × 256 B` 交互 Echo + `150 × 256 B` 普通 UDP Echo。

| Profile | 轮次 | 冷/热下载 (KiB/s) | 上传 (KiB/s) | 持续交互 P50 / P95 / P99 (ms) | 全交互 P95 (ms) | 普通 UDP 送达 / P95 | 总流量 (TCP+UDP KiB) | 峰值堆外 / RSS |
| --- | :---: | --- | ---: | --- | ---: | --- | --- | --- |
| `plain` | R1 | 14.3 / 12.7 | 106.1 | 189.1 / 999.2 / 1791.3 | 1791.3 | 74.0% / 1739.8 ms | 1742.9 (1657+86) | 0.25–2.35 MiB / 313–470 MiB |
| `plain` | R2 | 15.2 / 18.4 | 133.1 | 188.1 / 1379.7 / 1814.8 | 1770.8 | 86.7% / 287.9 ms | 1684.8 (1589+96) | 同上 |
| `daily` | R1 | 13.1 / 17.7 | 114.6 | 180.0 / 844.2 / 1535.2 | 1768.3 | 86.7% / 687.2 ms | 1805.7 (1611+195) | 0.46–2.34 MiB / 331–469 MiB |
| `daily` | R2 | 18.7 / 16.4 | 149.2 | 190.2 / 773.7 / 1591.2 | 1782.6 | 87.3% / 283.3 ms | 1794.3 (1570+225) | 同上 |
| **`weak`** | R1 | 12.7 / 14.5 | 66.5 | **186.3 / 395.2 / 981.6** | **981.6** | **88.7% / 246.4 ms** | 2247.2 (1537+710) | **0.54–0.56 MiB / 388–422 MiB** |
| **`weak`** | R2 | 11.1 / 12.6 | 127.2 | **187.1 / 424.9 / 3864.3** | **988.2** | **80.0% / 192.0 ms** | 2029.8 (1632+398) | 同上 |

- **核心结论**：
  - `weak` 将持续交互 P95 压低 **~60%–65%**（vs `plain`）和 **~50%**（vs `daily`），全交互 P95 降 **~44%**；`rss.tcp.weak.probeAckedBeforeTcp` 命中 `5/5`（R1）与 `5/6`（R2），普通 UDP P95 最低（`192–246 ms`，FEC 恢复 5–6 包）。
  - 暴露出待调优项：`weak` 热 512 KiB 下载在突发窗口回落前 `AdaptiveUdpFec` 产出 `fecParityBytes = 0`，触发 TCP 补传，导致单流大下载总流量高 `+20%–29%` 且吞吐略低于 `daily`/`plain`（已记入 [计划文档](roadmap-plan.md)）。
  - 整机资源稳定：Netty 堆外峰值 `<= 2.4 MiB`，`VmRSS <= 470 MiB`，修复 `AdaptiveTcpHandler.close` 半关闭排空后 `0 EOFException`。

---

## 5. 2026-11-28 · Review P1/P2 全量落地、双 JDK 回归与 `182.255.85.247` 四档/限速实测

### 5.1 双 JDK `PARANOID` 回归与新增验证（提交 `8054ec22`..`d0b7bf3b`）
- **基线环境**：Windows 11；JDK `21.0.12.1` + Temurin JDK `1.8.0_504`；Netty `4.2.21.Final`；统一参数 `-DskipTests=false "-DargLine=-Dio.netty.leakDetection.level=PARANOID"`。
- **全量核心回归（26 个测试类，覆盖带宽限速、Geo 增量与代际一致、Nameserver 鉴权 RPC、Transport Core 双向 HMAC、RPC 非幂等断线保护、DNS 非地址 RR 缓存/EDNS/连接池、动态 PMTU/`CHUNK`、`AddressDiscovery`、`NodeRegistry` H2 冷存、`AdaptiveTcpStream`、`RssDatagramHandler`、RRP 等）**：
  - **JDK 21**（`bd4e5119`）：`359` 用例运行、`0` 失败、`0` 错误、`5` 既有跳过（Windows / Linux-only），`PARANOID LEAK: 0`（注：`DnsOptimizationTest.concurrentInterceptorQueries_shareSingleResolveTask` 批次偶发 1 次 200ms 调度抖动，单跑 `24/24` 通过）。
  - **JDK 8**（`bd4e5119`）：`359` 用例运行、`0` 失败、`0` 错误、`6` 跳过。
  - **补丁复测（`d0b7bf3b`，修复 `TcpBandwidthPacer` 在 `pauseChannel` EOF 关闭后停止排空及跨 EventLoop 回调问题 + 补齐 `RrpIntegrationTest` `EmbeddedChannel` 回收）**：`BandwidthLimiterTest` + `SsUserBandwidthIntegrationTest`（含 `40 KiB/s` 160 KiB 下载/上传 + `useDedicatedCryptoGroup=true` 回归）+ `RrpIntegrationTest` = **`33/33` 通过，JDK 21 & JDK 8 均 `PARANOID LEAK: 0`**。

### 5.2 高丢包公网 VPS 实测（`182.255.85.247`，提交 `d0b7bf3b`）
- **环境与参数**：
  - **Server**：`182.255.85.247`（Debian 12 `6.1.0-31-amd64`，1 vCPU / `960 MiB` RAM，OpenJDK `21.0.13.1`，`-Xms64m -Xmx256m -XX:MaxDirectMemorySize=256m -Dapp.net.reactorThreadAmount=2 -Dapp.net.reusePortBindCount=2`）；实测确认 Linux Native **Epoll**（`epollEventLoopGroup`）+ **`SO_REUSEPORT=2`**（双监听 fd `138`/`139`）生效。
  - **Client**：Linux `6.8.0-124-generic`，OpenJDK `21.0.13.0.3`；隔离临时端口（不触碰线上 `6885`），实测前公网 ping 基线 **7.5% 丢包 / 172.5 ms 平均 RTT**（`168.1–185.1 ms`），测试后 **0% 丢包 / 171.3 ms 平均 RTT**（`167.3–186.1 ms`）。
  - **负载**：两轮交错 4-profile 矩阵（R1：`plain -> daily -> weak -> game`，R2：`game -> weak -> daily -> plain`），每轮 `512 KiB` 冷下载 + `512 KiB` 热下载 + `256 KiB` 上传 + `58 × 256 B` 交互 Echo + `150 × 256 B` UDP Echo；双向 IP 层字节由 VPS `nftables` `inet rxbench_acct` 精确计数。

| Profile | 轮次 | 冷/热下载 (KiB/s) | 上传 (KiB/s) | 持续交互 P50 / P95 / P99 (ms) | 交互错误 | 普通 UDP 送达 / P95 (ms) | 总流量 (TCP+UDP KiB) | Server CPU / VmRSS / 峰值直接内存 |
| --- | :---: | --- | ---: | --- | :---: | --- | --- | --- |
| `plain` | R1 | 187.2 / 559.9 | 97.9 | 179.3 / 198.6 / 905.5 | 0 | 80.0% / 2051.1 | 1470.2 (1395.6+74.6) | 23.9s / 311.7 MiB / 0.07% |
| `plain` | R2 | 264.1 / 120.1 | 147.9 | 183.8 / 199.0 / 918.5 | 0 | 100.0% / 177.6 | 1485.4 (1391.4+93.9) | 8.1s / 418.5 MiB / 0.12% |
| `daily` | R1 | 250.3 / 577.5 | 107.3 | 179.0 / 399.7 / 916.7 | 0 | 98.0% / 927.6 | 1613.0 (1371.8+241.2) | 17.5s / 318.6 MiB / 0.08% |
| `daily` | R2 | 257.4 / 526.3 | 158.4 | 197.4 / 206.3 / 922.3 | 0 | 94.7% / 188.3 | 1616.6 (1367.9+248.7) | 6.8s / 401.9 MiB / 0.12% |
| **`weak`** | R1 | 239.7 / **507.0** | **149.0** | **178.4 / 386.2 / 881.3** | **0** | 92.7% / **188.4** | **1614.6** (1360.4+254.2) | 13.9s / 352.1 MiB / 0.10% |
| **`weak`** | R2 | 264.5 / **517.4** | **153.0** | **184.0 / 188.8 / 875.5** | **0** | **100.0% / 186.5** | **1687.3** (1362.6+324.8) | 7.1s / 401.3 MiB / 0.12% |
| `game` | R1 | 245.7 / 428.1 | 75.7 | 185.1 / 190.4 / 923.3 | 0 | 98.0% / 189.9 | 2221.8 (1277.6+944.3) | 14.4s / 358.0 MiB / 0.11% |
| `game` | R2 | 275.7 / 398.4 | 103.2 | 180.6 / 366.7 / 1462.6 | 0 | 95.3% / 189.3 | 1833.3 (1259.8+573.4) | 8.9s / 398.7 MiB / 0.11% |

- **SS 用户共享双向带宽限速 + 热更新不重启监听实测（`ssPort=16900`，`160 KiB` 下载/上传 + 交互 + `40` UDP）**：
  - 监听 Socket inode 变更校验：`ino:300485317` / `ino:300485318`（`SO_REUSEPORT=2`）在 `conf.yml` 热更新前后完全一致（**`listener_unchanged = true`**）。
  - 限速 `40 KiB/s`（上/下行）：冷下载 `35.20 KiB/s`、热下载 `44.42 KiB/s`（含 `16 KiB` 初始突发）、上传 `42.37 KiB/s`、交互错误 `0`、UDP 送达 `100.0%`。
  - 热更新改为 `0/0`（不限速）后立即生效：冷下载 `103.85 KiB/s`、热下载 `307.55 KiB/s`、上传 `107.68 KiB/s`、交互错误 `0`、UDP 送达 `97.5%`。
- **核心结论**：
  - **`weak` 大流调优生效**：两轮平均总流量 `1651.0 KiB`（仅比 `plain` 均 `1477.8 KiB` 高 **`+11.7%`**，较 2026-11-27 调优前 `+24.8%` 减半，且远低于 `game` `+37.2%`）；Server 侧稳定触发 `fallbacks[reason=bulk] = 2`（`directTcpBytes ~918 KiB`），`deliveryStallMillis` 压低至 `0–31.6 ms`，同时保持四档最低的持续交互 P99/Max（`875.5–881.3 ms`）与最高平均上传吞吐（`151.0 KiB/s`）。
  - **资源与泄漏基线达标**：单核 960 MiB VPS 全程 `VmHWM = 418.5 MiB`（远低于 `768 MiB` 整机红线）、线程数 `53–55`、cgroup `nr_throttled = 0`、服务端/客户端日志 **`LEAK = 0`**。

---

## 6. 2026-11-28 · `NodeRegistry` + 统一 `EgressCodec` + `Transport Core v2` + 双 NAT / RRP RAW 中继实测

### 6.1 双 JDK `PARANOID` 全量回归（提交 `4dd85305`..`d4890e01`）
- **基线环境**：Windows 11；Temurin JDK `21.0.12.1` + Temurin JDK `1.8.0_504`；Netty `4.2.21.Final`；统一参数 `-DskipTests=false "-DargLine=-Dio.netty.leakDetection.level=PARANOID"`。
- **18 个核心测试类（`DnsRecordExchangeTest`、`UserRuleMatcherTest`、`V2RayGeoManagerTest`、`AddressDiscoveryTest`、`NodeRegistryTest`、`NameserverImplTest`、`EgressCodecTest`、`TransportCoreTest`、`RssTcpCodecSelectorTest`、`RssHopAesTest`、`RrpIntegrationTest`、`RrpRawRelayTest`、`RendezvousAndPathSelectorTest`、`AdaptiveTcpStreamTest`、`AdaptiveUdpPortTest`、`RemotingTest`、`RemotingTransportConfigTest`、`RssRuntimeNodeServiceIntegrationTest`）**：
  - **JDK 21**：`158/158` 通过，`0` 失败，`0` 错误，`PARANOID LEAK: 0`。
  - **JDK 8**：`158/158` 通过，`0` 失败，`0` 错误，`PARANOID LEAK: 0`。
  - 覆盖要点：DNS RR TTL 衰减/字节预算、Geo 缺失 `BLOCK` fail-closed 与非 EventLoop 编译、`NodeRegistry` 分片锁/单调代际/租户限额/子系统共享会话/立即吊销、`EgressCodec`（`NONE`/纯 RFC 1950 `ZLIB_STORED`/方案 A `HTTP` + Server `AUTO` 零拷贝与粘包分片边界）、`Transport Core v2` 每会话 AEAD+`zlib3`+nonce 防重放+`LocalChannel`、`RrpServer` RAW 中继 4 级预算与轮询防队头阻塞、`RendezvousService`+`UdpEndpointObserver`+`PeerUdpPuncher`（含 RFC 8445 触发检查与 2s 被动滞留）+直连优先 `PathSelector`、以及 `RssRuntime` 默认关闭零副作用与事务式热重载。

### 6.2 高丢包公网 VPS 实测：统一 `EgressCodec` 固定模式 vs Server `AUTO`（`182.255.85.247`）
- **环境**：公网 VPS `182.255.85.247`（Debian 12、1 vCPU / `960 MiB` RAM、OpenJDK `21.0.13.1`、`-Xmx256m -Dio.netty.leakDetection.level=PARANOID`，隔离测试端口 `18910`–`18913`，不触碰生产服务）；客户端本机 `Youfan-PC`（`-Xmx256m -Dio.netty.leakDetection.level=PARANOID`）；VPS `nftables` `inet rx_live_verify` 精确统计双向 IP 层字节。
- **负载**：每组 `6` 次独立建连+首包 RTT 探测 + `512 KiB` 双向加密（`Transport Core v2` AES-128-GCM）不可压缩随机字节流回显（`1,048,576 B` 双向有效业务字节），逐字节校验 `SHA-256`。

| 模式 | VPS 端口 | 建连+首包 P50 / P95 (ms) | 双向有效吞吐 (Mbps) | 耗时 (ms) | VPS `nft` 线字节 (In / Out / Total) | 线字节 / 有效字节 | SHA-256 | 客户端 / VPS `LEAK` |
| --- | :---: | ---: | ---: | ---: | ---: | ---: | :---: | :---: |
| `fixed-NONE` | `18910` | 589.48 / 1519.52 | 0.32 | 26,140 | 546,955 / 593,105 / 1,140,060 | 1.0872× | 一致 | `0 / 0` |
| `fixed-ZLIB_STORED` | `18911` | 691.91 / 1637.43 | 0.39 | 21,276 | 544,712 / 615,914 / 1,160,626 | 1.1069× | 一致 | `0 / 0` |
| `fixed-HTTP`（方案 A） | `18912` | 589.76 / 889.59 | 0.35 | 24,059 | 551,413 / 609,769 / 1,161,182 | 1.1074× | 一致 | `0 / 0` |
| `auto-NONE` | `18913` | 604.73 / 1278.86 | 0.43 | 19,517 | 545,487 / 590,390 / 1,135,877 | 1.0833× | 一致 | `0 / 0` |
| `auto-ZLIB_STORED` | `18913` | 665.59 / 2561.93 | 0.32 | 26,397 | 542,535 / 608,244 / 1,150,779 | 1.0975× | 一致 | `0 / 0` |
| `auto-HTTP`（方案 A） | `18913` | 591.81 / 1239.40 | 0.49 | 17,061 | 553,073 / 600,838 / 1,153,911 | 1.1005× | 一致 | `0 / 0` |

- **结论**：Server `AUTO` 单端口（`18913`）在高丢包公网链路上对 `NONE`、纯 RFC 1950 `ZLIB_STORED`（无 `RSZ` 头）与方案 A `HTTP` 三种编解码 **100% 准确识别、0 误判、0 泄漏**；`ZLIB_STORED` 与方案 A `HTTP` 相对 `NONE` 的公网 IP 层额外线开销仅 **`+1.31%`～`+1.85%`**；VPS `egress-server` 结束时堆内 `19.3 MiB`、堆外直接内存 `8.33 MiB`、活跃线程 `7`、整机已用内存 `336 / 960 MiB`。

### 6.3 真实多网卡与跨运营商双 NAT 实测（`182.255.85.247` + `AnZhi-PC` + `Xsy-PC` + `Youfan-PC`）
- **部署**：公网 VPS `182.255.85.247` 单进程托管共享 `NodeRegistry` + `RendezvousService`（`18920` TCP `AUTO` + `18921` UDP Observer）+ `RrpServer` RAW Relay（`18922` TCP `AUTO`）；测试节点为同办公网多网卡主机 `AnZhi-PC`（`172.23.36.239` / 公网出口 `61.169.146.210`）、`Xsy-PC`（`192.168.137.1`, `192.168.1.10`, `172.23.37.51` / 公网出口 `61.169.146.210`）与独立家庭宽带 NAT 主机 `Youfan-PC`（公网出口 `180.108.234.255`）。每组传输 `512 KiB` 双向加密随机字节流（`1,048,576 B` 有效载荷）。

| 拓扑与模式 | 选中 TCP 路径 | 选中 UDP 路径 / 升轨 | 双向吞吐 / 耗时 | VPS RAW 中继流 / 载荷字节 | VPS `nft` 线字节（控制 / 观测 / 中继） | 关键验证结果 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| **Topo 1a · 多网卡直连优先**<br>(`AnZhi-PC → Xsy-PC`) | `DIRECT`<br>(`172.23.37.51:61175`, `168 ms`) | `DIRECT_OR_PUNCH`<br>(`172.23.37.51:52185`, RTT `6.63 ms`, 升轨=`true`) | **17.43 Mbps**<br>(`481 ms`) | **`0` 流**<br>**`0 / 0 B`** | `5,696 B` / `173 B` / `1,673 B`（仅鉴权控制） | 跳过不可达网卡选通直连；UDP 升轨 + **中继断洞无损修复=`true`**；E2E AEAD + `SHA-256` 一致；**中继数据流省流 `100%`（公网总流量降 `99.68%`）** |
| **Topo 1b · 强制中继基线**<br>(`AnZhi-PC → VPS → Xsy-PC`) | `RELAY`<br>(`rrp-relay:xsy-pc/svc-xsy`, `1,499 ms`) | `NONE` | 0.31 Mbps<br>(`26,791 ms`) | `2` 流（含 RPC）<br>`1,051,982 / 1,051,982 B` | — / — / `2,339,113 B` | E2E AEAD + `SHA-256` 一致 + **中继上层 E2E AEAD RPC=`true`**；直连优先较强制中继吞吐提升 **`56.2×`** |
| **Topo 2a · 跨运营商双 NAT 直连优先**<br>(`Youfan-PC → VPS ↔ AnZhi-PC`) | `RELAY`（按需兜底）<br>(`rrp-relay:anzhi-pc/svc-anzhi`, `2,407 ms`) | `NONE`（企业 NAT 对称映射，受控探包 `2,448 B` 后平稳退出） | 0.31 Mbps<br>(`26,892 ms`) | `1` 流<br>`1,051,545 / 1,051,545 B` | `6,822 B` / `173 B` / `2,307,875 B` | 双端均真实观测到跨 ISP 公网映射（`180.108.234.255:62794` vs `61.169.146.210:28814`）；直连受阻后自动按需启用 E2E AEAD RAW Relay，`SHA-256` 一致 |
| **Topo 2b · 跨运营商双 NAT 禁 UDP**<br>(`Youfan-PC → VPS ↔ AnZhi-PC`) | `RELAY`（纯 TCP）<br>(`2,615 ms`) | `NONE`（0 探包） | 0.25 Mbps<br>(`33,710 ms`) | 复用中继链路 | — | 纯 TCP 按需中继 + **中继上层 E2E AEAD `Remoting` RPC=`true`** + `SHA-256` 一致 |

- **公网安全矩阵（`182.255.85.247` 实测）**：错误节点密钥认证拒绝=`true`；跨租户（`tenant-2` `outsider-c` → `tenant-1` `anzhi-pc`）Rendezvous `discoverPeer` 拒绝=`true`；跨租户 RRP RAW `openRawStream` 拒绝=`true`；伪造 UDP 观测包被静默丢弃（`forgedObsDropped=true`、`vpsObsRejectedDelta=1`、`0` 回包，无放大风险）。
- **VPS 资源与泄漏核验**：VPS `node-server` 运行结束时 `activeRawStreams=0`、`globalRelayPendingBytes=0`、堆内 `31.5 MiB`、堆外直接内存 `8.62 MiB`、线程 `24`、整机已用内存 `392 / 960 MiB`（可用 `567 MiB`）；全部 4 台机器在 `PARANOID` 模式下 **`LEAK = 0`**，测试完成后临时进程/目录/`nft` 表全部清空。

---

## 7. 2026-11-28 · 第二轮 Review（P1 §3–§5）、跨网打洞诊断、30 轮 HTTP 出口基准与 RSS `Transport Core v2` 真机实测

### 7.1 双 JDK `PARANOID` 28 类全量超集回归（提交 `29bd0e65`..`0c47859f`）
- **基线环境**：Windows 11；Temurin JDK `21.0.12.1` + Temurin JDK `1.8.0_504`；Netty `4.2.21.Final`；统一参数 `-DskipTests=false "-DargLine=-Dio.netty.leakDetection.level=PARANOID"`（并设置临时测试 `RSS_TCP_AES_KEY` 覆盖 PSK 与 `ZLIB_STORED` 场景）。
- **28 个测试类超集**（覆盖 §5 旧 26 类核心与 §6/本轮全部新增专项：含 `NameserverImplTest`、`NodeRegistryTest`、`RrpIntegrationTest`、`RrpRawRelayTest`、`RendezvousAndPathSelectorTest`、`EgressCodecTest`、`TransportCoreTest`、`TransportCoreCarrierTest`、`RssTest`、`RssRuntimeNodeServiceIntegrationTest`、`SsUserBandwidthIntegrationTest`、`AdaptiveTcpStreamTest`、`AdaptiveUdpPortTest`、`RssDatagramHandlerTest`、`DnsRecordExchangeTest`、`DnsOptimizationTest`、`UserRuleMatcherTest`、`V2RayGeoManagerTest`、`AddressDiscoveryTest`、`RemotingTest`、`RemotingTransportConfigTest`、`BandwidthLimiterTest` 等）：
  - **JDK 21 (`21.0.12.1`)**：`373` 用例运行、`0` 失败、`0` 错误、**`PARANOID LEAK: 0`**。
  - **JDK 8 (`1.8.0_504`)**：`373` 用例运行、`0` 失败、`0` 错误、**`PARANOID LEAK: 0`**。
  - **构建验证**：`mvn -pl rxlib package -DskipTests=true` 成功产出 `rxlib-2.22.8-SNAPSHOT.jar`。

### 7.2 跨局域网双 NAT 类型诊断与双向同时打洞实测（`YOUFAN-PC` ↔ `182.255.85.247` ↔ `AnZhi-PC`）
- **拓扑与环境**：两台处于**不同局域网与不同运营商出口**的主机——本地 `YOUFAN-PC`（公网出口 `180.108.234.255`，Windows 防火墙公用/专用关闭）与远端 `AnZhi-PC`（公网出口 `61.169.146.210`），由公网高丢包 VPS `182.255.85.247` 托管单进程 `NodeRegistry` + `RendezvousService`（`18920` TCP `AUTO` + `18921` UDP Observer）+ 双端口 RFC 5780 诊断（`18928`/`18929` 映射、`18930`/`18931` 过滤）+ `RrpServer` RAW Relay（`18922` TCP `AUTO`）。
- **RFC 5780 映射与过滤行为诊断结果**：

| 主机 | 本机 UDP 端口 | 观测端口 A1 (`18928`) | 观测端口 B (`18929`) | 观测端口 A2 (`18928`) | `portDelta` | 映射行为 | 同端口/异端口回包 | NAT 类型判定 |
| --- | :---: | --- | --- | --- | :---: | --- | :---: | --- |
| **`YOUFAN-PC`** | `63936` | `180.108.234.255:63936` | `180.108.234.255:63936` | `180.108.234.255:63936` | `0` | `ENDPOINT_INDEPENDENT_CONE` | `true / false` | **端口受限锥型 NAT（PRC）** |
| **`AnZhi-PC`** | `52645` | `61.169.146.210:31349` | `61.169.146.210:31353` | `61.169.146.210:31349` | `+4` | `PORT_DEPENDENT_SYMMETRIC` | `true / false` | **对称型 NAT（Symmetric）** |

- **双向同时 UDP 打洞与按需中继实测**（两端均通过 `RendezvousService` 下发打洞邀请并发射受控签名探包）：

| 方向 | 业务载荷（双向有效） | 候选/计划对数 | 发起端 / 应答端打洞探包 (`Tx / Rx`) | 最终 TCP 路径 / 建连耗时 | 双向有效吞吐 / 耗时 | VPS RAW 中继载荷 (`In / Out`) / `nft` 线字节 | E2E AEAD / `SHA-256` | 三端 `LEAK` |
| --- | ---: | :---: | :---: | --- | ---: | ---: | :---: | :---: |
| **Dir 1 · `YOUFAN-PC → AnZhi-PC`** | `1,048,576 B`<br>(`512 KiB`×2) | 3 远端 / 8 UDP 对 | `5,712 / 0 B`<br>`5,712 / 0 B` | `RELAY`（按需兜底）<br>`2,532 ms` | `0.25 Mbps`<br>`34,218 ms` | `1,051,562 / 1,051,562 B`<br>`2,366,452 B` | `true / true` | **`0 / 0 / 0`** |
| **Dir 2 · `AnZhi-PC → YOUFAN-PC`** | `524,288 B`<br>(`256 KiB`×2) | 7 远端 / 8 UDP 对 | `5,712 / 0 B`<br>`5,712 / 0 B` | `RELAY`（按需兜底）<br>`3,475 ms` | `0.27 Mbps`<br>`15,455 ms` | `525,881 / 525,881 B`<br>`1,182,494 B` | `true / true` | **`0 / 0 / 0`** |

- **结论**：经 RFC 5780 实证，`YOUFAN-PC`（PRC NAT）↔ `AnZhi-PC`（Symmetric NAT）属于物理上单端口直打必败的组合（对称 NAT 为新目的元组分配动态端口，PRC NAT 丢弃未知源端口入包；本实现严格遵守有界零放大设计、不采用盲扫端口池策略）。两方向均在受控 `5,712 B` 探包后平稳按需回退至 E2E AEAD RRP RAW Relay，全量 `SHA-256` 一致、三端 `PARANOID LEAK: 0`。两端均为锥型 NAT 的公网跨 ISP 打洞直连升轨验收留待合适测试主机补充（见 [roadmap-plan.md](roadmap-plan.md) §1）。

### 7.3 高丢包公网 VPS 30 轮 `AUTO` 出口基准：`NONE` / `ZLIB_STORED` / `HTTP_FIXED` / `HTTP_RANDOM`（`182.255.85.247:18913`）
- **环境与负载**：单端口 `18913`（`Transport Core v2` AES-128-GCM + Server `AUTO` 全白名单）；每种模式完整执行：① **`30` 次独立建连 + ping**（统计 P50/P95/P99）、② **`20 × 256 B` 小包交互 RTT**、③ **`4 × 64 KiB` 并发流 Echo**、④ **`256 KiB` 单流双向大包 Echo**（合计有效双向业务字节 `1,058,816 B`），VPS `nftables` 精确计量双向 IP 层总字节。

| 出口模式 | 30 轮建连 P50 / P95 / P99 (ms) | 小包交互 P50 / P95 (ms) | 4×64KiB 并发耗时 / 校验 | 256KiB 双向吞吐 / 耗时 / SHA-256 | VPS `nft` 双向线字节 (`In / Out / Total`) | 线字节 / 有效字节 | 相对 `NONE` 额外线开销 | 客户端 / VPS `LEAK` |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :---: |
| **`NONE`** | 600.74 / 2085.20 / 2593.55 | 203.14 / 602.04 | 2,722 ms / 全通过 | 0.73 Mbps / 5,784 ms / 一致 | 578,920 / 633,804 / **1,212,724** | 1.1454× | 基准 | `0 / 0` |
| **`ZLIB_STORED`** | 592.82 / 2167.48 / 2200.89 | 192.90 / 615.08 | 4,759 ms / 全通过 | 0.49 Mbps / 8,607 ms / 一致 | 571,719 / 644,614 / **1,216,333** | 1.1488× | **+0.30%** | `0 / 0` |
| **`HTTP_FIXED`** | 604.91 / 1655.58 / 1714.86 | 197.96 / 692.60 | 2,058 ms / 全通过 | 0.32 Mbps / 13,195 ms / 一致 | 621,707 / 666,285 / **1,287,992** | 1.2164× | +6.21% | `0 / 0` |
| **`HTTP_RANDOM`**（恢复旧随机模板） | 660.82 / 1808.39 / 2596.55 | 202.35 / 624.99 | 2,123 ms / 全通过 | 0.76 Mbps / 5,549 ms / 一致 | 624,227 / 631,641 / **1,255,868** | 1.1861× | **+3.56%** | `0 / 0` |

- **结论**：Server `AUTO` 单端口（`18913`）对 `NONE`、纯 RFC 1950 `ZLIB_STORED`、固定 `HTTP_FIXED` 与恢复后的 `HTTP_RANDOM`（80% `GET` / 20% `POST` + 随机 Host/Path/Query + Chrome 137 / `Accept` / `Connection` / UTC `Date` / `Server: Tengine`）在 **120 次独立建连 + 80 次小包交互 + 16 条并发流 + 4 轮大流** 下 **100% 识别准确、0 误判、0 泄漏**；`HTTP_RANDOM` 相对 `NONE` 额外线开销仅 **`+3.56%`**（高丢包线路上因单次大流 TCP 重传波动略低于 `HTTP_FIXED` `+6.21%`），小包交互 P50（`202.35 ms`）与 `NONE`（`203.14 ms`）基本一致。

### 7.4 RSS 私有增强链路统一 `Transport Core v2` 真机实测（`182.255.85.247:18915`）
- **环境与负载**：同一 VPS 进程托管 RSS `TransportCoreCarrier` 服务端（TCP `18915` 启用 `AUTO` 出口全白名单 + `udpHop` 双端口 `18940`/`18941` + `RSS_TCP_AES_KEY` PSK + `zlib 3`），客户端经公网向服务端本地回显后端传输 `32 KiB` 可压缩业务流（双向 `64 KiB`），验证 P1 §3.3（无加密业务 `zlib 3` 过 `AUTO` 无歧义）与 P1 §5 四档 profile 实机运行。

| 场景 | AEAD | Adaptive Profile | 实测 `usingUdp` | 业务 `zlib` | 建连耗时 (ms) | 32 KiB 回显 (ms) | VPS TCP / UDP 线字节 | `SHA-256` | 客户端 / VPS `LEAK` |
| --- | :---: | :---: | :---: | :---: | ---: | ---: | ---: | :---: | :---: |
| **`plain-zlib-NONE`**（§3.3） | `false` | — | `false` | `true` | 1,640 | 183 | `1,834 / 0 B` | 一致 | `0 / 0` |
| **`plain-zlib-ZLIB_STORED`**（§3.3） | `false` | — | `false` | `true` | 1,303 | 187 | `2,126 / 0 B` | 一致 | `0 / 0` |
| **`plain-zlib-HTTP_RANDOM`**（§3.3） | `false` | — | `false` | `true` | 1,437 | 231 | `4,790 / 0 B` | 一致 | `0 / 0` |
| **`daily-aead-HTTP_RANDOM`** | `true` | `daily (0)` | **`true`** | `true` | 1,647 | 204 | `7,874 / 1,364 B` | 一致 | `0 / 0` |
| **`weak-aead-ZLIB_STORED`** | `true` | `weak (2)` | **`true`** | `true` | 1,318 | 194 | `1,895 / 1,614 B` | 一致 | `0 / 0` |
| **`game-aead-NONE`** | `true` | `game (1)` | **`true`** | `true` | 1,387 | 454 | `2,132 / 753 B` | 一致 | `0 / 0` |

- **结论**：
  - **彻底消除 §3.3 歧义**：前 3 组无 AEAD `plain + zlib 3` 在单端口 `AUTO` 下横跨 `NONE`、`ZLIB_STORED` 与 `HTTP_RANDOM` 全部零误判通过，业务 `zlib 3` 将 `64 KiB` 双向明文压至 `1.8–4.8 KiB` 线字节。
  - **四档统一 Core v2 全通**：`daily`、`weak`、`game` 在公网高丢包环境下全部经 `RXTC` v2 完成双向认证、单层 AEAD、`zlib 3` 业务压缩与 `18940`/`18941` 自适应 UDP 升轨（`usingUdp = true`），全部 `SHA-256` 一致且双端 `PARANOID LEAK = 0`。

### 7.5 资源基线与远端清理核验
- **VPS JVM 与主机快照**（`egress-rss-server` 结束时）：`autoSessions = 0`、`rssActiveChannels = 0`、堆内已用 `33.17 MiB`、堆外直接内存 **`8.62 MiB`**（`9,037,313 B`）、活跃线程 `15`、整机已用内存 `374 / 960 MiB`（可用 `586 MiB`），服务端与全部客户端 **`PARANOID LEAK = 0`**（注：本次测试为短时功能/基准验收，1024 节点 / ≥24h `768 MiB` 整机稳态压测仍列于 [roadmap-plan.md](roadmap-plan.md) §3 遗留项）。
- **远端严格清理验证**：VPS `182.255.85.247` 核验 `PROC:clean` / `DIR:clean` / `NFT:clean`（未触碰线上 `/home/rss` 及生产端口）；`AnZhi-PC` 核验 `PROC=0` / `DIR=False`。

---

## 8. 2026-11-28 · 第三轮 Review（P1 §8–§12）：RSS 轻量握手、统一 `FAST` 套件、RPC 降 RTT 与按需资源池双 JDK 与公网真机 A/B 实测

### 8.1 双 JDK `PARANOID` 32 类全量超集回归（提交 `3044e7c5`..`927475a6`）
- **基线环境**：Windows 11；Temurin JDK `21.0.12.1` + Temurin JDK `1.8.0_504`；Netty `4.2.21.Final`；统一参数 `-DskipTests=false "-DargLine=-Dio.netty.leakDetection.level=PARANOID"`（临时配置 32 字节测试 `RSS_TCP_AES_KEY` / `RSS_UDP_AES_KEY`）。
- **32 个测试类超集**（覆盖 §7 既有核心 + 新增 `RssLightweightAndRpcOptimizationTest`、`RssRound3ConfigAndAuthTest` 以及 `SocksProxyServerIntegrationTest`、`DailyRelayGroupTest`、`Socks5SessionPoolTest`、`Socks5CommandRequestHandlerTest`、`SocksUdpRelayHandlerTest`、`SocksUdpUpstreamPortHoppingTest`、`RssSocksCarrierMtuTest`、`RssTest`、`RssAuthenticatorTest`、`RssReviewFixesTest`、`RssRuntimeNodeServiceIntegrationTest`、`SsUserBandwidthIntegrationTest`、`TransportCoreCarrierTest`、`TransportCoreTest`、`EgressCodecTest`、`AdaptiveTcpStreamTest`、`AdaptiveUdpPortTest`、`RssDatagramHandlerTest`、`RssDatagramCipherTest`、`RssDatagramCompressionTest`、`NameserverImplTest`、`NodeRegistryTest`、`RendezvousAndPathSelectorTest`、`RrpIntegrationTest`、`RrpRawRelayTest`、`RemotingTest`、`RemotingTransportConfigTest`、`DnsRecordExchangeTest`、`DnsOptimizationTest`、`BandwidthLimiterTest`）：
  - **JDK 21 (`21.0.12.1`)**：`389` 用例运行（`2` 既有环境跳过）、`0` 失败、`0` 错误、**`PARANOID LEAK: 0`**。
  - **JDK 8 (`1.8.0_504`)**：`389` 用例运行（`2` 既有环境跳过）、`0` 失败、`0` 错误、**`PARANOID LEAK: 0`**。
  - **构建验证**：`mvn -pl rxlib package -DskipTests=true` 成功产出 `rxlib-2.22.8-SNAPSHOT.jar`。

### 8.2 高丢包公网 VPS 同配置 A/B 基准：`LIGHTWEIGHT` vs `CORE`（`182.255.85.247:18960`）
- **环境与负载**：隔离单端口 `18960`（Server `AUTO` 全白名单 `none`/`zlib-stored`/`http` + `udpHop 18970-18979` + `RSS_TCP_AES_KEY` PSK + 单用户鉴权），客户端与 VPS 双端开启 `-Dio.netty.leakDetection.level=PARANOID`。每组同配置执行 10 轮冷建连 + 64 B Echo（记录无重传底线 `min` 与高丢包波动下 `P50`/`P95`）、客户端双向线字节计量、32 KiB 可压缩双向 Echo `SHA-256` 校验，以及 `plain-NONE` 5 轮 TCP Warm Pool 命中测试；线路基础 RTT 约 `185 ms` 且伴随突发性高丢包（TCP 1s RTO 引起单轮 P50 波动，以 `min` 与确定性线字节对照零重传净收益）。

| 场景（单端口 Server `AUTO`） | `HandshakeMode` | 成功 | 冷建连+64B `min` (ms) | `min` 净降幅 | `P50 / P95` (ms) | 单次冷建连+Echo 线字节 | 线字节净省 | 32 KiB 回显 (ms) / 线字节 / `SHA-256` | Warm 命中 `P50` (ms) |
| --- | --- | :---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **`plain-NONE`**（无 AEAD） | **`LIGHTWEIGHT`**（纯 SOCKS5） | `10/10` | **947.8** | **-137.2 ms** | 1947.1 / 3969.5 | **177.0 B** | **-117.0 B (-39.8%)** | 2075.6 / 65,585 B / 一致 | **428.3** |
| **`plain-NONE`**（无 AEAD） | `CORE`（`RXTC` v2） | `10/10` | 1085.0 | 基准 | 1261.2 / 2394.7 | 294.0 B | 基准 | 2068.1 / 65,702 B / 一致 | — |
| **`plain-HTTP_RANDOM`**（无 AEAD） | **`LIGHTWEIGHT`**（纯 SOCKS5） | `10/10` | **930.9** | **-174.1 ms** | **1048.4** / 3393.0 | **1,853.5 B** | **-541.6 B (-22.6%)** | 1798.3 / 68,102 B / 一致 | — |
| **`plain-HTTP_RANDOM`**（无 AEAD） | `CORE`（`RXTC` v2） | `10/10` | 1105.0 | 基准 | 1166.2 / 2337.5 | 2,395.1 B | 基准 | 2719.3 / 68,692 B / 一致 | — |
| **`plain-zlib3-NONE`**（`AUTO` 无 AEAD） | **`LIGHTWEIGHT`**（`0x8c` 捎带） | `10/10` | **919.9** | **-197.3 ms** | 1929.3 / 3149.9 | **289.0 B** | **-59.0 B (-17.0%)** | 1682.3 / **675 B** / 一致 | — |
| **`plain-zlib3-NONE`**（`AUTO` 无 AEAD） | `CORE`（`RXTC` v2） | `10/10` | 1117.2 | 基准 | 1642.1 / 3143.2 | 348.0 B | 基准 | 1630.8 / 734 B / 一致 | — |
| **`plain-zlib3-HTTP_RANDOM`**（`AUTO` 无 AEAD） | **`LIGHTWEIGHT`**（`0x8c` 捎带） | `10/10` | **986.5** | **-180.3 ms** | **1479.0** / 8723.6 | **2,392.7 B** | **-50.8 B (-2.1%)** | 1193.7 / **3,467 B** / 一致 | — |
| **`plain-zlib3-HTTP_RANDOM`**（`AUTO` 无 AEAD） | `CORE`（`RXTC` v2） | `10/10` | 1166.8 | 基准 | 1568.3 / 4478.2 | 2,443.5 B | 基准 | 1139.2 / 3,477 B / 一致 | — |
| **`daily-noAead-NONE`**（Adaptive UDP） | **`LIGHTWEIGHT`**（`0x8c` 捎带） | `10/10` | **1041.6** | **-136.5 ms** | 1656.7 / **3190.6** | — | — | 1398.6 / — / 一致 | — |
| **`daily-noAead-NONE`**（Adaptive UDP） | `CORE`（`RXTC` v2） | `10/10` | 1178.1 | 基准 | 1616.7 / 4644.5 | — | — | 1210.1 / — / 一致 | — |
| **`weak-FAST_AEAD-ZLIB_STORED`**（`SecurityMode.FAST`） | `LIGHTWEIGHT`（自动单次 `RXTC` AEAD） | `8/8` | 1169.8 | 单次 AEAD 握手 | 1323.4 / 1970.8 | — | — | 2758.2 / — / 一致 | — |

- **结论**：全部 5 组同配置 A/B 对照中，`LIGHTWEIGHT` 相对 `CORE` 稳定节省约 **1 个完整 RTT（`136.5–197.3 ms`）**，同时单连接线字节减少 `50.8–541.6 B`（其中 `plain-HTTP_RANDOM` 省去一整对独立 HTTP 请求/响应头达 `-22.6%`，`plain-NONE` 减少 `-39.8%`）；`plain+zlib 3` 经 `0x8c` 捎带在单端口 `AUTO` 下无任何首字节歧义（64 KiB 压缩至 `675 B`），受保护 `weak-FAST_AEAD-ZLIB_STORED` 自动走单次 `RXTC` `AES-128-GCM + HMAC-SHA256` 握手并全量通过。

### 8.3 高丢包公网 VPS `plain` UDP A/B：RSS RPC Relay Group vs 标准 SOCKS5 `UDP ASSOCIATE`（`182.255.85.247:18960/18961`）
- **环境与负载**：同一 VPS 托管 `SocksProxyServer`（`18960`）与 `RssRpcApp`（`18961`）及 2 个本地 UDP 回显目标（`18963`/`18964`），对比 10 次独立 association 在高丢包单发 UDP 下的首包耗时、同关联跨目标复用耗时、RPC 调用数与专用 SOCKS5 TCP 控制连接数。

| 控制路径 | 单发成功率（高丢包） | 冷能力首包 (ms) | 缓存能力首包 `P50 / P95` (ms) | 同关联跨目标复用 `P50` (ms) | `capabilities()` RPC 次数 | `openUdpRelayGroup()` 次数 | 专用 SOCKS5 TCP 控制连接数 |
| --- | :---: | ---: | ---: | ---: | :---: | :---: | :---: |
| **`RSS_RPC_GROUP`**（`AUTO` + `SocksRpcCapabilitiesCache`） | `7/10` | `1,790.4`（含首帧 Fury JIT） | **`782.2 / 1,445.4`**（**P50 `-23.0%` / P95 `-31.1%`**） | **`192.9`**（纯 1 RTT UDP，0 控制 RTT） | **`1`** | `10` | **`0`** |
| **`SOCKS5_UDP_ASSOCIATE`**（`SOCKS5_COMPAT`） | `8/10` | — | `1,015.9 / 2,098.5` | — | `0` | `0` | **`8`** |

### 8.4 VPS 资源快照、`nftables` 计量与远端清理核验
- **惰性状态验证**：服务端启动时 `hasCoreReplayCache() == false`，仅在收到首条 `0x8c`/`RXTC` 连接后惰性创建。
- **VPS 结束快照**：进程 RSS `210,260 KiB`（`~205.3 MiB`，37 OS LWPs），JVM 堆内 `39.77 MiB`、Netty `pooledDirect = 8.00 MiB`、JVM `BufferPoolMXBean("direct") = 8.67 MiB`、活跃线程 `26`；整机 `free -m` 峰值已用 `414 / 960 MiB`（可用 `546 MiB`，远低于 `768 MiB` 整机红线）。
- **VPS `nftables` IP 层总计量**：TCP（`18960,18961`）`1,691 pkts / 305,147 B` 入、`1,814 pkts / 309,726 B` 出；Adaptive UDP（`18970-18979`）`104 pkts / 9,673 B` 入、`97 pkts / 9,346 B` 出。
- **泄漏与清理**：客户端与 VPS **`PARANOID LEAK = 0`**；清理复核 **`CLEANUP_VERIFY PROC:0 DIR:clean NFT:0`**，整机可用内存回落至 `747 / 960 MiB`，生产服务零触碰。

---

## 9. 2026-12-01 · RSS UDP-first（内置 MIT KCP + UDPspeeder RS FEC + 五档互斥载体）双 JDK `PARANOID` 回归与本地模拟验证

> **验收范围说明**：本节记录 P0-0 至 P2 全部代码落地后的 **JDK 21 / JDK 8 双版本 `PARANOID` 回归**与**本地确定性模拟网络验证**；**真实公网 VPS（`182.255.85.247`）新旧版本 / Hysteria2 同条件 A/B、外部 `udp2raw` 实机抓包以及 `1 vCPU / 768 MiB` 24h 长稳压测尚未执行**（待用户确认远端执行窗口后补齐，不以本地模拟替代公网验收）。

### 9.1 分阶段提交与零新增运行依赖核验
- **分阶段提交（`master`）**：`06898b92`（P0-0 许可证审查与 `THIRD-PARTY-LICENSES.md`）→ `15edb03d`（P0-1 MIT KCP 内核与可靠流恢复引擎）→ `15b8a9c9`（P0-2 UDP-first v3 协议、互斥路径状态机与 `daily` XOR 适配）→ `425b98e8`（P1-1 Backblaze RS + UDPspeeder Mode-1 分组编解码与 `game-replication`）→ `51b2d65f`（P1-2 `SendBudget` 与 BDP delivery-rate pacing CC）→ `7eb3e506`（P1-3 五档契约、`udpHop`/`udp2raw` 互斥与默认 `false`、4-bit v3 wire、RS 原生 UDP 数据报）→ P2（`AdaptiveTcpStream`/`AdaptiveTcpHandler` 全量接入 UDP-first KCP+FEC、移除旧 TCP repair / bulk overflow / 尾包 TCP 探测、修复 `UdpRelayGroupManager` v2 协商与 `FlushBarrier` 有界关闭排空、双 JDK 回归与文档更新）。
- **零新增运行依赖**：`pom.xml` / `rxlib/pom.xml` 零变更，无 JNI、无外部 KCP/FEC JAR、无外部拉起守护进程。

### 9.2 双 JDK `PARANOID` 27 类全量回归
- **命令**：`mvn -pl rxlib test "-Dmaven.test.skip=false" "-DskipTests=false" "-Dtest=KcpCoreAndEngineTest,TransportPathManagerTest,ReedSolomonAndFecEngineTest,BdpPacingAndProfileTuningTest,FiveProfileAndCarrierMatrixTest,FiveProfileWireAndDatagramTest,RssDatagramRsFecTest,AdaptiveTcpStreamTest,AdaptiveUdpPortTest,AdaptiveUdpReplicationTest,RssDatagramHandlerTest,EgressCodecTest,TransportCoreTest,TransportCoreCarrierTest,DailyRelayGroupTest,Socks5SessionPoolTest,SocksProxyServerIntegrationTest,ShadowsocksServerIntegrationTest,Socks5ClientIntegrationTest,RrpIntegrationTest,RrpRawRelayTest,RendezvousAndPathSelectorTest,RemotingUdpEventRouteTest,RssLightweightAndRpcOptimizationTest,RssReviewFixesTest,RssRound3ConfigAndAuthTest,RssTest" "-DargLine=-Dio.netty.leakDetection.level=PARANOID"`
- **Temurin JDK 21（`21.0.12.1`）**：`287` 用例运行、`0` 失败、`0` 错误、`5` 既有平台/可选环境跳过、**`PARANOID LEAK: 0`**（总耗时 `04:57`）。
- **Temurin JDK 8（`1.8.0_504`）**：`287` 用例运行、`0` 失败、`0` 错误、`5` 既有平台/可选环境跳过、**`PARANOID LEAK: 0`**（总耗时 `05:17`）。
- **打包验证**：`mvn -pl rxlib package -DskipTests=true` 成功产出 `rxlib-2.22.8-SNAPSHOT.jar`（Strict `--release 8`）。

### 9.3 本地模拟网络与核心不变式验证覆盖
| 验证类 | 关键验证点与结论 |
| --- | --- |
| `KcpCoreAndEngineTest`（4 项） | MIT KCP 24 B 线格式 Golden Vector 逐字节核对、12% 丢包+乱序流式无损传输、FIN 半关闭、背压暂停/恢复与 `RecoveryMemoryBudget` 关闭归零 |
| `TransportPathManagerTest`（3 项） | 互斥路径状态机零双路径业务重叠（`overlapSendViolations == 0`）、持续 UDP 黑洞经 `udpDeadTimeoutMillis` 切入 `TCP_ACTIVE` 无损续传、2 次独立认证探针恢复回 `UDP_ACTIVE`、防重放与过期 epoch 丢弃、原生 UDP 走 TCP 兜底时保留长度边界与 TTL |
| `ReedSolomonAndFecEngineTest`（4 项） | Backblaze GF(2^8) RS 矩阵奇偶恢复（含 `weak` 20:10 / 10:5 突发连续丢包 10 包全恢复、`game-fec` 2:4 单组丢 4 包恢复）、`game-replication` 1–3× 复制收敛、恶意 header 认证前置拦截与 `RecoveryMemoryBudget` 硬顶不越界 |
| `BdpPacingAndProfileTuningTest`（4 项） | `BdpPacingCongestionControl` + `SendBudget` 在高损/高 RTT 下的 delivery-rate pacing 收敛与 `wireOverheadMultiplier` 防 RS 冗余反馈螺旋、`weak` 20:10/10:5 参数节流、`game-fec` vs `game-replication` 低尾延迟对比 |
| `FiveProfileAndCarrierMatrixTest` / `FiveProfileWireAndDatagramTest` / `RssDatagramRsFecTest`（7 项） | 五档（`plain`/`daily`/`weak`/`game-fec`/`game-replication`）与三载体（普通 UDP / `udpHop` / `udp2raw`）全 13 种合法组合通过、旧 `"game"` 显式报错迁移提示、`plain` 拒载增强载体、`udpHop`+`udp2raw` 互斥拒绝、缓存/池键隔离、4-bit v3 wire、`RssDatagramHandler` 真实 RS 数据报恢复 |
| `AdaptiveTcpStreamTest`（5 项） | 四增强档 12% 丢包下纯 UDP 100% SHA-256 无损交付且 `tcpBusinessBytes == 0`；1.5 MiB 大流通过背压留在 UDP（绝不回退 TCP）；20% 丢包 + 120ms RTT 持续超过 `udpDeadTimeoutMillis` 仍保持 UDP 零回退；UDP 黑洞切 TCP 再双探针恢复 UDP 零丢零重；延迟 UDP 升轨、优雅关闭排空与 `RecoveryMemoryBudget.GLOBAL.usedBytes() == 0` |
| `RssTest` / `ShadowsocksServerIntegrationTest` / `SocksProxyServerIntegrationTest` / `RendezvousAndPathSelectorTest` 等（260 项） | 四增强档跨直连/嵌套 SOCKS/固定 UDP 上游矩阵 E2E、4 组半关闭（含 `PRE_CONNECT_FIN` 有序 `FlushBarrier`）、双向同时打洞升轨与断洞无缝切回 Relay TCP、认证 fail-closed 与轻量 `0x8c` / `RXTC` v3 全通 |

### 9.4 尚未执行的公网真机与长稳验收项
- [x] VPS `182.255.85.247` 同条件公网对比（已于 §10 完成 `rssClient ↔ vps247` Direct WAN / Hysteria2 / 旧版 Dec 1 RSS / 新版 R1–R5 RSS 对标、零 TCP 证明、普通 UDP 100 PPS 及冷黑洞 TCP+UDP 兜底与恢复验证；多随机种子 100 MiB 长流仍保留于 §10.4）。
- [ ] 外部独立部署 `udp2raw` 进程与 `udpHop` 实机抓包（核对 `udp2raw` 外层字节/CPU 单列且无跳端口流量）。
- [ ] Linux `1 vCPU / 768 MiB` 整机 24h 长稳压测（验证 32 MiB `RecoveryMemoryBudget`、堆外直接内存与 FD 回收不 OOM）。

---

## 10. 2026-12-02 · RSS UDP-first 第二轮 Review 加固（R1–R5）双 JDK `PARANOID` 回归与 `rssClient ↔ vps247` 真实公网对比实测

> 承接 [20261202 Review 加固计划](plan/20261202-rss-udp-first-review-hardening.md)（16 项审查缺陷，独立提交 R1–R5 + 真实 WAN 冷黑洞超时与 `authSecret` 脱敏补丁）。所有公网测试均在隔离临时端口与 `/tmp/rss-bench-20261202` 下执行，完成后彻底清理并核验生产进程零受影响。

### 10.1 分阶段提交与双 JDK `PARANOID` 回归基线

| 阶段 | `master` 提交 | 覆盖审查项 | Temurin JDK 8 (`1.8.0_504`) `PARANOID` | OpenJDK 21 (`21.0.12.1`) `PARANOID` |
| --- | :---: | --- | --- | --- |
| **R1** | `b46521a06` | `03` KCP 接收背压、`05` 原子 `RecoveryMemoryBudget`、`12` probe RTT 采样顺序 | `29/29` 通过，`LEAK=0` | 含入统一回归 |
| **R2** | `d4fab500b` | `01` 独立零 TCP 锚点 UDP-first 会话、`02` 4 阶段切换屏障、`09` 双向探测、`10` FIN/RESET/fatal、`11` 瞬态 UDP 重建 | `54/54` 通过，`LEAK=0` | 含入统一回归 |
| **R3** | `730da5505` | `04` 增强普通 UDP 路径管理与 UDP-over-TCP 兜底、`06`+`15` 统一 `FecEngineFactory` 与 `weak` 自适应 RS | `45` 通过 / `1` 跳过，`LEAK=0` | 含入统一回归 |
| **R4** | `ebceb558a` | `07` 统一 carrier `UdpPacingScheduler` + `SendBudget` 双桶线速、`08` 动态 BDP 窗口 `512 -> 2048`、KCP SACK/Karn RTT/busy-spin 修复 | `34/34` 通过，`LEAK=0` | 含入统一回归 |
| **R5** | `cf2dc538b` | `13` 删除 `TransportFlags.GFW`（`0x4000` 退役拒绝）、`14` 统一 `EgressConfig`、`16` `FAST` fail-closed RPC 安全 + `AdaptiveTcpHandler.isPhysicalTcpWritable()` 写水位死锁修复 | 14 类全通（含 `R5` 8/8、`RssTest` 81/81、`TransportCoreTest` 11/11、`RemotingTest` 22/22、`EgressCodecTest` 11/11、`SocksProxyServerIntegrationTest` 21/21 等），`LEAK=0` | 合并至 `rss-21`（`d7f2b825e`）：12 类 **`85/85`（1 跳过），`LEAK=0`**，Fat JAR 打包通过 |
| **补丁** | `b4939c8c5` | 真实 WAN 发现并修复：`ShadowsocksServer -> inServer` 本地跳超时扩展以覆盖 20s 冷 UDP 黑洞判定 + `TransportConfig.authSecret` `@JSONField(serialize=false)` 日志脱敏 | `26/26` 通过（`R5`、`R2`、`TransportCoreTest`），`LEAK=0` | 合并至 `rss-21`（`bffe98c4e`）：`15/15` 通过，`LEAK=0`，Fat JAR 重打包通过 |

### 10.2 真实公网高丢包对比实测：`rssClient ↔ vps247 (182.255.85.247)`

- **拓扑与环境**：
  - **Client (`rssClient`, `192.168.31.4`)**：Ubuntu 24、6 vCPU / 14 GiB、OpenJDK `21.0.13`；隔离端口 `inServer=16885`、各 profile 独立 Shadowsocks AEAD (`aes-256-gcm`) 入站 `16890–16897`（与生产完全一致的端到端入站路径）。
  - **Server (`vps247`, `182.255.85.247`)**：Debian 12、**1 vCPU / 960 MiB**、OpenJDK `21.0.13`、`-Xms128m -Xmx160m -XX:MaxDirectMemorySize=160m -Dapp.net.reactorThreadAmount=1 -udpHop=1 -udpHopPorts=21000-21019 -tcpEgressCodec=auto`（隔离端口 `19900`/`19901`/`19910`，不触碰线上 `9900`/`445`）。
  - **实时公网基线（Phase 0，同测窗实测）**：IPv4 ICMP 15 包平均 RTT **`181.3 ms`**（`180.0–182.9 ms`）、丢包 **`6.7%`**（同日不同测窗波动 `6.7%–20%`）；直连原始 UDP 100 PPS（200 包 × 256 B）送达 **`89.5%`**（`179/200`，即 **10.5% 真实公网 UDP 丢包**）、P50 `190.4 ms`、P99 `196.6 ms`、抖动 `0.94 ms`。
  - **数据负载**：确定性不可压缩 SHA-256 链随机载荷，所有完整下载/上传均逐字节校验 `SHA-256`；纯 TCP 档位在 10%+ 高丢包下受 Mathis 物理上限约束使用 1 MiB + 50s 时间上限避免阻塞整套基准。

#### A. TCP 建连延迟与吞吐对比（Hysteria2 vs 旧版 Dec 1 RSS vs 新版 R1–R5 RSS）

| 实现与 Profile | 冷 `GET /ping` P50 (ms) | 单流 4 MiB 下载 (KiB/s / SHA) | 单流 10 MiB 下载 (KiB/s / SHA) | 4×4 MiB 并发聚合 (KiB/s / SHA) | 4 MiB 上传 (KiB/s / SHA) | 说明 |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| **Hysteria2** (`:1081 → :445`, 同测窗) | `187.3` | `227.3` (`18.0s`, OK) | `902.4` (`11.35s`, OK) | **`1948.5`** (`8.41s`, OK) | **`3607.3`** (`1.14s`, OK) | 热测窗曾达 `3810 / 5094 KiB/s` |
| 旧 Dec 1 RSS · `plain` | 超时 | `17.9` *(1M 50s 截断)* | — | `79.0` *(4×1M 截断)* | `263.4` *(1M OK)* | 纯 TCP 受 10.5% 丢包物理限速 |
| 旧 Dec 1 RSS · `daily` | `917.7` | `25.6` *(50s 截断 1.25M)* | `21.0` *(50s 截断 1.03M)* | `90.8` *(截断)* | `1487.5` (OK) | 旧 TCP 锚点 + 5 RTT 建连 |
| 旧 Dec 1 RSS · `weak` | `967.4` | `34.5` *(50s 截断 1.70M)* | `29.4` *(50s 截断 1.44M)* | `99.3` *(截断)* | `1028.7` (OK) | 旧小窗 + TCP 锚点下行极慢 |
| 旧 Dec 1 RSS · `weak-hop` | `947.0` | `26.7` *(50s 截断 1.31M)* | — | — | — | 同上 |
| 旧 Dec 1 RSS · `game` | `988.5` | `26.7` *(50s 截断 1.31M)* | — | — | — | 旧版单一 `game` 档 |
| 新 R1–R5 RSS · `plain` | `1001.2` | `35.7` *(1M `28.7s`, OK)* | — | `75.6` *(4×1M 截断)* | `436.0` *(1M OK)* | 保持原生 TCP 零增强 |
| 新 R1–R5 RSS · `plain+zlib-stored` | `989.3` | `22.1` *(1M `46.3s`, OK)* | — | — | — | Server `AUTO` 识别 RFC1950 |
| 新 R1–R5 RSS · `plain+http` | `1542.5` | `16.8` *(1M 50s 截断)* | — | — | — | Server `AUTO` 识别 HTTP 模板 |
| 新 R1–R5 RSS · `daily` | `704.6` | `20.4` *(50s 截断 1.00M)* | `19.1` *(50s 截断 0.94M)* | `77.9` *(截断)* | 超时 | 无 FEC + AIMD `nc=false` 在 10.5% 丢包按预期受限（定位低丢包链路） |
| **新 R1–R5 RSS · `weak`** | **`650.3`** | **`281.9`** (`14.53s`, OK) | **`1301.9`** (`7.87s`, OK)<br>复测 **`1445.0`** (`7.09s`, OK) | **`759.4`** (`21.58s`, OK) | `614.3` (`6.67s`, OK) | **较旧 `weak` 10M 提速 `44×–49×`，单流 10M 超同窗 Hysteria2 `+44%`** |
| **新 R1–R5 RSS · `weak-hop`** (`21000-21019`) | **`551.8`** | **`334.1`** (`12.26s`, OK) | **`740.7`** (`13.83s`, OK) | **`709.4`** (`23.10s`, OK) | `722.2` (`5.67s`, OK) | 真实 `nft` 跳端口全通，建连降 **-395 ms** |
| **新 R1–R5 RSS · `game-fec`** | **`544.4`** | **`554.6`** (`7.39s`, OK) | — | — | — | **建连最低（-444 ms），4M 较旧 `game` 提速 `20.8×`、超 Hysteria2 `2.4×`** |
| 新 R1–R5 RSS · `game-replication` | `670.4` | `166.8` (`24.56s`, OK) | — | — | — | 低延迟复制档（非大流定位），SHA 完整 |

#### B. 普通 UDP 100 PPS 对比（200 包 × 256 B，10 ms 间隔，截止线 350 ms，实时 10.5% 原始丢包）

| 实现与 Profile | 送达率 (`rx/200`) | 截止内 (`<=350ms`) | 重复包 | P50 (ms) | P95 (ms) | P99 (ms) | Max (ms) | 抖动 (ms) |
| --- | ---: | ---: | :---: | ---: | ---: | ---: | ---: | ---: |
| **直连原始 WAN UDP** (`:18081`) | `89.5%` (`179`) | `89.5%` | `0` | `190.4` | `192.6` | `196.6` | `197.3` | `0.94` |
| 旧 Dec 1 RSS · `plain` | `86.0%` (`172`) | `16.5%` | `0` | `656.1` | `962.1` | `985.9` | `994.1` | `7.44` |
| 旧 Dec 1 RSS · `daily` | `91.0%` (`182`) | `68.5%` | `0` | `188.8` | `633.2` | `691.3` | `693.1` | `6.83` |
| 旧 Dec 1 RSS · `weak` | `88.0%` (`176`) | `88.0%` | `0` | `188.3` | `201.5` | `222.0` | `226.8` | `4.06` |
| 旧 Dec 1 RSS · `game` | `96.5%` (`193`) | `96.5%` | `0` | `177.2` | `204.5` | `252.5` | `258.3` | `3.40` |
| 新 R1–R5 RSS · `plain` | `92.0%` (`184`) | `42.0%` | `0` | `440.2` | `927.6` | `993.7` | `1002.6` | `5.97` |
| 新 R1–R5 RSS · `daily`（R3 XOR） | `92.0%` (`184`) | `92.0%` | `0` | `195.2` | `206.8` | `257.2` | `279.3` | `4.98` |
| **新 R1–R5 RSS · `weak`（R3 自适应 RS）** | **`99.5%` (`199`)** | **`99.5%`** | **`0`** | **`174.6`** | **`181.9`** | **`192.6`** | **`198.0`** | `2.74` |
| **新 R1–R5 RSS · `game-fec`（R3 RS 2:4）** | **`99.5%` (`199`)** | **`99.5%`** | **`0`** | `185.4` | `196.6` | `204.4` | `208.0` | `3.00` |
| **新 R1–R5 RSS · `game-replication`（R3 复制）** | **`97.5%` (`195`)** | **`97.5%`** | **`0`** | `185.2` | `189.7` | `195.9` | `202.6` | **`1.38`** |

#### C. 零 TCP 锚点实证、真实 WAN 冷黑洞回退与恢复、安全脱敏与 VPS 资源

- **健康路径零业务 TCP socket 实证（Phase 3b）**：客户端通过 `u-weak` 下载 10 MiB 期间（`7.086s`、`1445.0 KiB/s`、`sha_ok=true`），每 0.5 s 采样 `vps247` `ss -tnp state established '( sport = :19900 )'`，7 次连续采样结果全为 **`[0, 0, 0, 0, 0, 0, 0]`（`max = 0`）**，证明 R2 独立 UDP-first 会话在健康路径下真正实现零业务 TCP 连接。
- **真实公网冷 UDP 黑洞 → TCP 双路兜底 → 解除黑洞恢复（`b4939c8c5` 复测）**：
  - 在 `vps247` 插入 `nft` 规则 `drop udp dport { 19900, 21000-21019 }` 制造 100% UDP 黑洞：
    - **TCP 业务流（`u-weak` 1 MiB 下载）**：在等待 20 s UDP 死亡门槛后自动 dial `:19900` TCP fallback，`ttfb = 21.85 s`，完整下载 `1,048,576 B`（**`sha_ok = true`**）。
    - **普通 UDP 业务（`u-weak` 50 包回显）**：经 `21.99 s` 触发 UDP-over-TCP 兜底（`ss :19900 = 1`），送达 **`50/50 = 100.0%`**、`0` 重复、P50 `226.6 ms`、出口至 `:18081` 仍为原生 UDP。
  - 删除 `nft` 黑洞表后：新建 `u-weak` 4 MiB 下载立即恢复纯 UDP（`420.0 KiB/s`、`ttfb = 584.0 ms`、`sha_ok = true`、**`ss :19900 = 0`**）。
- **密钥脱敏与 1 vCPU / 960 MiB 资源快照**：
  - 复测 `rssClient` 全量日志（`rss-a_info.log` / `rss-a_error.log` / `cli.log`）：`grep -c authSecret` 全部为 **`0`**。
  - `vps247` 全程运行结束快照：PID `109402` 平均 CPU `24.0%–28.1%`、**`VmRSS = 322,852 kB`（~315 MiB）**、`VmSwap = 2,648 kB`、`Threads = 34`（同时线上 6 个生产进程零中断、清理后 `/tmp/rss-bench-20261202` 与临时 `nft` 表均归零）。

### 10.3 实测结论与发现
1. **R1–R5 硬性收益在真实高丢包公网全部兑现**：相比旧版 Dec 1 RSS，新版 `weak` 10 MiB 单流下载提速 **`44×–49×`**（`29.4 → 1301.9–1445.0 KiB/s`，超过同测窗 Hysteria2 `902.4 KiB/s`），`weak`/`weak-hop`/`game-fec` 冷建连延迟降低 **317–444 ms**，普通 UDP 100 PPS 送达率由原始 `89.5%` / 旧 `weak` `88.0%` 提升至 **`99.5%`** 且保持 `0` 重复包与 `<200 ms` P99。
2. **`daily` 定位清晰**：`daily` 使用统一 `FecEngineFactory` 下的自适应 XOR FEC（`XorFecEngine` / `AdaptiveUdpFec`）并开启 AIMD 拥塞控制（`nc=false`），在 10.5% 真实丢包下与 `plain` 同处 Mathis 吞吐天花板（`~20 KiB/s`，低丢包省流定位；其高损下自适应 XOR 触发细节归口 Z7 专项验证），证明高丢包公网应使用 `weak`（RS + BDP pacing）。
3. **4 并发聚合吞吐仍弱于 Hysteria2**（`weak` 4×4 MiB `759.4 KiB/s` vs Hysteria2 `1948.5 KiB/s`）：实测反映单核 `vps247`（`-Dapp.net.reactorThreadAmount=1`）上 4 路并发 RS 编解码与 pacing 竞争仍有优化空间，可作为后续针对性调优基线。

### 10.4 尚未执行的验收项
- [ ] Linux `1 vCPU / 768 MiB` 整机 **24h 长稳压测**（验证 32 MiB `RecoveryMemoryBudget`、Netty 堆外 direct memory 与 FD 长期无漂移，归口 Z7）。
- [x] 外置独立部署 **`udp2raw` 进程**（`--cipher-mode none`）主对照（C/D）及双向 `nftables` 精确 IP 字节 / CPU s/GiB 实测（已于 §11 执行并归档；`udpHop` 抓包与周期调优归口 Z7）。
- [ ] 公网 3–5 固定随机种子 **100 MiB 持续大流**多轮交错压测（归口 Z7）。

---

## 11. 2026-12-03 · Unified Plan V3（Z1–Z6）：Native v4 0-RTT / Scheme B 多路复用 / T05 / C1–C5 自动载体 / 统一 DNS Core / Z5 调优与 `rssClient ↔ vps247` C/D + A/B 真实公网实测

> 承接 [20261202 统一演进总计划 V3](plan/20261202-rss-native-0rtt-transport-dns-core-unified-plan.md)（Z1–Z6 已完成编码与双 JDK `PARANOID` 回归，Z7 按计划延期）。公网基准使用独立可复用脚本 `d:\projs\rss-env\rss\tools\bench-rss-vps247.py` 在隔离临时端口与 `/tmp/rss-bench-reusable` 下执行，通过独立 `nftables inet rxbench_acct`（排除 `lo`）精确计量双向 IP 层流量，并在结束时自动清理且逐一核验生产进程零受影响。

### 11.1 Z1–Z6 分阶段提交与双 JDK `PARANOID` 回归基线

| 阶段 | `master` 提交 | 核心交付范围 | Temurin JDK 8 (`1.8.0_504`) `PARANOID` | OpenJDK 21 (`21.0.12.1`) `PARANOID` |
| --- | :---: | --- | --- | --- |
| **Z1** | `3258d3a8e` | T01–T04/T06 传输内核加固（`TransportPipeline` 单一工厂、有效 `TransportConfig`、`UdpPacingScheduler` 预算基础）+ Native v4（`"RXU4"`）线协议与安全原语（`NativeProtocol`、`OpenClaimTable`） | `26/26` 通过，`LEAK=0` | 含入统一回归 |
| **Z2** | `3c7208cbd` | Native v4 0-RTT（冷 1-RTT / Warm Grant 0-RTT / 活会话热 OPEN）、Scheme B 多路复用（`MultiplexTransportSession` / `MultiplexStreamChannel` / `MultiplexSessionPool`）、`RssNativeHub` 与 RSS `protocol=auto|native|socks5` / `zeroRtt` 适配 | `17/17` 通过，`LEAK=0` | 含入统一回归 |
| **Z3** | `9f61adb31` | T05 Core 数据报 LZ4 编解码与预算有界分片器（`CoreDatagramCodec` / `CoreDatagramFragmenter` / `CoreDatagramWireAdapter`）+ C1–C5 自动共享 `udp2raw` 载体管理（`TransportCarrierManager` / `ManagedUdp2rawConfig` 强制 `--cipher-mode none` / `ShellCommand` 安全 argv + stdin-EOF 守护 / 512 端口 `20000-20511` hop 池 / 4 个 carrier lease RPC） | `16/16` 通过，`LEAK=0` | 含入统一回归 |
| **Z4** | `8d331b670` | 统一 DNS Core 缓存与单 1000ms 周期热 L1 后台刷新（`serveExpiredReplyTtlSeconds=60`、每实例 `DnsCacheConfig`、跳过 `ttl=0` EDNS0 OPT 同时保持 RFC 7871 ECS 拒绝、RSS 5s 负缓存上限且不进入 24h stale、`MemoryCache`/`H2StoreCache.forEachInMemory`、移除 `RssDnsInterceptor` 重复 `Answers` 缓存） | `55/55` 通过，`LEAK=0` | 含入统一回归 |
| **Z5** | `177eb6456` | `weak` 性能调优：T07 EventLoop 动态 one-shot deadline 调度（`RssUdpFirstSession` + `MultiplexTransportSession`，零空闲唤醒）、T08 共享 peer/session BDP pacing（`SharedSessionCongestionControl`）+ 有界 DRR 公平调度、T09 pacing 队列驻留上限（`<=40ms`）+ 批量 ACK flush + 零分配 scratch-buffer AEAD/HMAC | `12/12` + `24/24` 通过，`LEAK=0` | 合并至 `rss-21`（`ddfcd9549`）：14 类 **`79/79` 通过，`LEAK=0`** |
| **Z6 实网加固 1** | `a6341bae0` | 公网首跑暴露并修复 5 项实网缺陷：`SocksProxyServer` `!udpHop` 绑定 `listen` 避免 `20000` 端口冲突、移除 `RssUdpFirstHub` 过时 pre-T05 `FLAG_DATAGRAM_ONLY\|FLAG_COMPRESS` 拦截、`RssNativeHub` 安装 `TcpBackpressureHandler.installPair` 与 `allowHalfClosure`、`MultiplexStreamChannel` 延迟 FIN 与进展感知排空看门狗、`MultiplexTransportSession` 统一 `drainPacingAndNotify` 写水位唤醒与 `awaitingPeerActivity` 下载黑洞探测 | `28/28` 通过，`LEAK=0` | 合并至 `rss-21`（`c528a2865`）：7 类 **`32/32` 通过，`LEAK=0`** |
| **Z6 实网加固 2** | `551701390` | 公网二跑暴露并修复 2 项实网缺陷：服务端先发 `PKT_SWITCH_COMMIT_ACK` 再经 TCP 回放未确认流数据（避免客户端丢弃 `epoch+1` 回放数据+FIN）、`SharedSessionCongestionControl` 增加每 RTT 退避冷却、共享 EWMA SRTT、`256 KiB/s` pacing 下限与单流 `2 MiB` inflight 预算唤醒 | 定向全通，`LEAK=0` | 合并至 `rss-21`（`9ccd20f3a`）：回归全通，`LEAK=0`，Fat JAR `rxlib-3.1.1-SNAPSHOT.jar`（SHA-256 `721134be...`） |

### 11.2 真实公网两轮交错实测：`rssClient ↔ vps247 (182.255.85.247)`（C/D 主对照 + A/B 诊断对照）

- **复测工具与命令**：`python d:\projs\rss-env\rss\tools\bench-rss-vps247.py --groups C,D,A,B --rss-protocol native --rss-zero-rtt true --rounds 2 --dl-mb 12 --ul-mb 6 --conc 4 --conc-mb 3 --with-udp --with-failover`（执行记录 `z6-wan-bench-004`，总耗时 `1227s`，退出码 `0`，两轮交错顺序 `R1: C,D,A,B` → `R2: B,A,D,C`）。
- **实时公网基线**：
  - **R1**：ICMP 15 包平均 RTT **`181.9 ms`**（丢包 **`6.7%`**）；原始直连 UDP 100 PPS（200×256 B）送达 **`86.0%`**（P50 `191.9 ms`、P99 `196.2 ms`、抖动 `0.91 ms`）。
  - **R2**：ICMP 15 包平均 RTT **`181.5 ms`**（丢包 **`13.3%`**）；原始直连 UDP 100 PPS 送达 **`88.5%`**（P50 `173.6 ms`、P99 `179.4 ms`、抖动 `1.01 ms`）。
- **对比分组**：
  - **Group C（主对照）**：RSS Native v4 `weak` + `udp2raw`（`faketcp`，`--cipher-mode none`，`udpHop=false`）
  - **Group D（主基线）**：Hysteria2（BBR）+ `udp2raw`（`faketcp`，`--cipher-mode none`，固定端口 `:18445`）
  - **Group A（诊断）**：RSS Native v4 `weak` 裸直连 UDP（`udpHop=false`, `udp2raw=false`）
  - **Group B（诊断）**：Hysteria2（BBR）裸直连 UDP（固定端口 `:18445`）

#### A. TCP 延迟、吞吐、双向 IP 层流量消耗（`nftables`）与 CPU s/GiB 汇总（全 24 次大流传输 `sha_ok=True`，RSS 健康路径 `tcp_fallback_bytes=0 B`）

| 分组 & 轮次 | 冷 `GET /ping` P50 (ms) | 单流 12 MiB 下载<br>吞吐 / IP 总流 (放大比) / VPS CPU | 单流 6 MiB 上传<br>吞吐 / IP 总流 (放大比) / VPS CPU | 4×3 MiB 并发下载<br>聚合吞吐 (4流分布) / IP 总流 (放大比) / VPS CPU | VPS 末态资源<br>(`VmRSS` / 线程 / FD) |
| --- | ---: | --- | --- | --- | --- |
| **C (R1)**<br>RSS Native+u2r | `742.1`<br>(`65.3 KiB`) | `314.1 KiB/s` (`39.1s`)<br>`36.75 MiB` (**`3.06x`**) · `34.0s` (`2901 s/GiB`) | `507.3 KiB/s` (`12.1s`)<br>`10.79 MiB` (**`1.80x`**) · `10.96s` (`1871 s/GiB`) | `489.5 KiB/s` (`148/133/122/127`)<br>`56.39 MiB` (**`4.70x`**) · `22.88s` (`1952 s/GiB`) | JVM `289.5 MiB` / `31` / `43`<br>u2r `1.0 MiB` / `1` / `13` |
| **C (R2)**<br>RSS Native+u2r | `721.0`<br>(`52.0 KiB`) | `314.9 KiB/s` (`39.0s`)<br>`37.57 MiB` (**`3.13x`**) · `37.04s` (`3161 s/GiB`) | `659.2 KiB/s` (`9.3s`)<br>`13.22 MiB` (**`2.20x`**) · `9.12s` (`1557 s/GiB`) | `543.3 KiB/s` (`142/154/136/141`)<br>`49.02 MiB` (**`4.08x`**) · `22.81s` (`1947 s/GiB`) | JVM `284.1 MiB` / `33` / `43`<br>u2r `1.0 MiB` / `1` / `13` |
| **D (R1)**<br>Hy2 BBR+u2r | `193.1`<br>(`26.0 KiB`) | `1516.1 KiB/s` (`8.1s`)<br>`16.03 MiB` (`1.34x`) · `6.49s` (`554 s/GiB`) | `1471.7 KiB/s` (`4.2s`)<br>`8.48 MiB` (`1.41x`) · `2.73s` (`466 s/GiB`) | `1763.9 KiB/s` (`467/464/441/466`)<br>`16.07 MiB` (`1.34x`) · `5.78s` (`493 s/GiB`) | Hy2 `33.2 MiB` / `7` / `10`<br>u2r `1.0 MiB` / `1` / `11` |
| **D (R2)**<br>Hy2 BBR+u2r | `186.6`<br>(`33.9 KiB`) | `1681.6 KiB/s` (`7.3s`)<br>`16.06 MiB` (`1.34x`) · `5.54s` (`473 s/GiB`) | `2887.3 KiB/s` (`2.1s`)<br>`7.31 MiB` (`1.22x`) · `0.64s` (`109 s/GiB`) | `2674.8 KiB/s` (`669/692/682/699`)<br>`15.71 MiB` (`1.31x`) · `1.66s` (`142 s/GiB`) | Hy2 `35.4 MiB` / `7` / `10`<br>u2r `1.0 MiB` / `1` / `11` |
| **A (R1)**<br>RSS Native 裸UDP | *首包丢包* | `496.2 KiB/s` (`24.8s`)<br>`28.04 MiB` (`2.34x`) · `23.61s` (`2015 s/GiB`) | `420.7 KiB/s` (`14.6s`)<br>`8.30 MiB` (`1.38x`) · `9.83s` (`1678 s/GiB`) | `812.2 KiB/s` (`252/213/211/203`)<br>`31.69 MiB` (`2.64x`) · `14.39s` (`1228 s/GiB`) | JVM `311.6 MiB` / `32` / `38` |
| **A (R2)**<br>RSS Native 裸UDP | `455.8`<br>(`16.7 KiB`) | `369.8 KiB/s` (`33.2s`)<br>`45.77 MiB` (`3.81x`) · `30.00s` (`2560 s/GiB`) | `661.9 KiB/s` (`9.3s`)<br>`7.46 MiB` (`1.24x`) · `5.12s` (`874 s/GiB`) | `607.4 KiB/s` (`152/168/158/156`)<br>`26.10 MiB` (`2.17x`) · `14.80s` (`1263 s/GiB`) | JVM `279.4 MiB` / `32` / `44` |
| **B (R1)**<br>Hy2 BBR 裸UDP | `191.9`<br>(`19.2 KiB`) | `3249.6 KiB/s` (`3.8s`)<br>`14.68 MiB` (`1.22x`) · `1.46s` (`125 s/GiB`) | `3167.7 KiB/s` (`1.9s`)<br>`6.29 MiB` (`1.05x`) · `0.73s` (`125 s/GiB`) | `5856.3 KiB/s` (`1791/2050/1466/2036`)<br>`14.66 MiB` (`1.22x`) · `0.85s` (`73 s/GiB`) | Hy2 `37.0 MiB` / `8` / `10` |
| **B (R2)**<br>Hy2 BBR 裸UDP | `200.4`<br>(`15.0 KiB`) | `3509.8 KiB/s` (`3.5s`)<br>`14.47 MiB` (`1.21x`) · `1.51s` (`129 s/GiB`) | `2392.7 KiB/s` (`2.6s`)<br>`6.31 MiB` (`1.05x`) · `0.68s` (`116 s/GiB`) | `5233.8 KiB/s` (`1310/1582/1634/1662`)<br>`14.48 MiB` (`1.21x`) · `0.92s` (`79 s/GiB`) | Hy2 `35.0 MiB` / `9` / `10` |

> 注：表中 `IP 总流` 为 `nftables prerouting + postrouting` 精确双向 IP 字节（例如 C R1 下载 `36.75 MiB` = 入 `1.28 MiB` + 出 `35.46 MiB`；RPC 控制流量仅 `218–4,383 B`）；客户端 CPU 同期实测为 C 下载 `1010–1245 s/GiB`、上传 `515–652 s/GiB`、4 并发 `707–796 s/GiB`（对比 D 下载 `250–253 s/GiB`、上传 `138–215 s/GiB`、4 并发 `214–248 s/GiB`）。

#### B. 普通 UDP（256 B 100 PPS & 8 KiB 大数据报）与活同会话 UDP→TCP→UDP 黑洞无缝恢复

| 分组 & 轮次 | 普通 UDP 256 B (200包)<br>送达率 / 重复 / P50 / P99 / IP 流量 | 大数据报 UDP 8 KiB (30包)<br>送达率 / 重复 / P50 / P99 / IP 流量 | 活同会话 24s 双向黑洞恢复 (`320 KiB` 慢流)<br>`SHA-256` / 耗时 / `:19900` TCP 连接生命周期 |
| --- | --- | --- | --- |
| **C (R1)** | **`96.0%`** (`192/200`) · `0` · `187.7 / 377.1 ms` · `330.9 KiB` | **`96.67%`** (`29/30`) · `0` · `190.6 / 209.2 ms` · `73.4 KiB` | **`sha_ok=True`** · `31.44s` · **`tcp 0 -> 1 -> 0`**（`SIGSTOP`/`SIGCONT` `u2r_vps`） |
| **C (R2)** | `0.0%` (`0/200`, `29.7 KiB`) *(13.3% 丢包下冷 init 丢包)* | `0.0%` (`0/30`, `17.4 KiB`) *(冷 init 丢包)* | **`sha_ok=True`** · `36.53s` · `tcp 0 -> 1 -> 1`（数据已由 TCP 无损交付；+8s 时 UDP 恢复探针仍在途） |
| **D (R1 / R2)** | `84.5% / 86.0%` · `0` · `184.3/181.6` · `194.9/184.4 ms` | **`0.0% / 0.0%`** *(Hysteria2 不支持 >MTU UDP 分片)* | — |
| **A (R1)** | **`97.5%`** (`195/200`) · `0` · `185.3 / 338.2 ms` · `264.6 KiB` | **`96.67%`** (`29/30`) · `0` · `182.1 / 223.8 ms` · `48.1 KiB` | **`sha_ok=True`** · `33.23s` · **`tcp 0 -> 1 -> 0`**（双向 `nft` UDP 丢包） |
| **A (R2)** | **`97.5%`** (`195/200`) · `0` · `195.6 / 367.8 ms` · `261.2 KiB` | `0.0%` (`0/30`, `0.4 KiB`) *(13.3% 丢包下冷 init 丢包)* | **`sha_ok=True`** · `32.26s` · **`tcp 0 -> 1 -> 0`** |
| **B (R1 / R2)** | `90.0% / 88.0%` · `0` · `175.0/183.4` · `185.3/201.4 ms` | **`0.0% / 0.0%`** *(Hysteria2 不支持 >MTU UDP 分片)* | — |

- **远端清理核验**：`vps247_live_intact: true`、`rssClient_live_intact: true`，临时进程、`/tmp/rss-bench-reusable` 与临时 `nft` 表全部归零。

### 11.3 实测结论、未达标项诚实归因与 Z7 优化方向

1. **已实证达成项**：
   - **Native v4 Scheme B 多路复用与完整性**：全部 24 次大流传输 `100%` `sha_ok=True`，4 并发流在 `SharedSessionCongestionControl` + 有界 DRR 下公平均衡（无饥饿，Group C `122–154 KiB/s`/流，Group A `152–252 KiB/s`/流），所有健康 UDP 传输 `tcp_fallback_bytes = 0 B`、RPC 控制字节极低（`0.2–4.4 KiB`）。
   - **活同会话黑洞切换**：`4/4` 次 24s 双向黑洞切换 `sha_ok=True`（完整交付 `327,680 B`），3/4 次在 +8s 窗口内完成完整 `tcp 0 -> 1 -> 0` 往返闭环。
   - **T05 大数据报与普通 UDP 优势**：RSS `weak`（LZ4 + 认证分片 + RS FEC）在 256 B UDP 取得 `96.0%–97.5%` 送达率（高于原始 WAN `86.0%–88.5%` 与 Hysteria2 `84.5%–90.0%`），在 8 KiB 大数据报取得 `96.67%`（P99 `209–224 ms`），而 Hysteria2 4 轮均 `0.0%`。
   - **低配内存与零泄漏**：`vps247`（1 vCPU）RSS Server 稳态 `VmRSS = 279–312 MiB`（`udp2raw 1.0 MiB`），远低于 `768 MiB` 红线；双 JDK 全部回归 `PARANOID LEAK=0`。
2. **未达标项诚实披露（Group C vs Group D 尚未达到 T3.3 80% 吞吐候选门槛）**：
   - 两轮均值对比：Group C 下载 `314.5 vs 1598.9 KiB/s`（**`19.7%`**）、上传 `583.3 vs 2179.5 KiB/s`（**`26.8%`**）、4×3M 并发 `516.4 vs 2219.4 KiB/s`（**`23.3%`**）。
   - **实测证据锁定的根因**：
     - 在 `vps247` 单核（1 vCPU）上，Group C 12 MiB 下载耗用 **`34.0–37.0 s` VPS CPU / `39.0 s` 挂钟时间（约 87%–95% 单核打满，`2901–3161 s/GiB`）**，其中 JVM 占 `~29–31 s`、`udp2raw` 占 `~5.4 s`；对比 Group D 仅 **`473–554 s/GiB`**（低 **`5.9×`**）。
     - 当前 `weak` 可靠流默认叠用 `RS 20:10`（1.5× 校验包），在单核 reactor 线程上 RS GF(2^8) 编码直接打满 CPU → 拉高 KCP 定时抖动 → 触发额外 KCP RTO 重传 → 重传数据再次叠加 1.5× RS 奇偶校验 → 形成 **`3.06x–4.70x` IP 层流量放大**（下载 12 MiB 消耗 `36.8–56.4 MiB` IP 流量，对比 Hysteria2 `1.31x–1.34x`）。
   - **次要问题（UDP 冷启动 `HELLO` 重试）**：在 R2 `13.3%` ICMP 丢包窗口下，普通 UDP/8 KiB 测试共出现 `2/6` 次冷启动初始握手丢包（与 R1 Group A `ping` 首包丢包同类），需在 Z7 增强 UDP `HELLO`/首个 datagram 重试预算与快速重传。
3. **Z7 明确收敛与待办项**：
   - [x] **单核 `weak` CPU/流量重构（主优先级）**：已于 §12 完成 R0–R4.16 调优，VPS CPU 由 `2901–3161 s/GiB` 降至 `300–457 s/GiB`，下载/4 并发 IP 放大比降至 `1.28x–1.35x`，下载与 4 并发稳定达标 `>= 80%` Hysteria2（Part A 单流上传因 `vps247` 默认 `net.core.rmem_max=212992` `UdpRcvbufErrors` 尚未达标 80%，详述见 §12）。
   - [x] **高丢包下 UDP 冷启动 `HELLO` 重试加固**：已于 §12 R1/S01 收口，R6 v7 与 60 分钟压测 242/242 轮 0 次冷启动整组 0%。
   - [x] **受管 `udp2raw`（`--managed-udp2raw`）真机 root 权限实测与 512 池按需管理**：已于 §12 R5/R6 Part D1–D2 及 60 分钟真机压测验收（`daily`/`game`/hop 周期专项调优仍归后续）。
   - [x] **60 分钟真机混载稳定性验收**（按 2026-12-03 用户决策替代本轮 24h soak）：已于 §12.4 完成 `242/242` 轮零故障验收（100 MiB 多随机种子长流及独立 768 MiB cgroup 隔离留待后续）。

---

## 12. 2026-12-03 ~ 2026-12-04 · RSS Native `weak` 性能回归修复（R0–R6 / `P00–P06` / `S01–S05`）与 60 分钟真机混载稳定性验收

> 承接 [20261203 RSS Native `weak` 性能回归与稳定性修复专项计划](plan/20261203-rss-native-weak-performance-regression-and-stability-plan.md)（基线 `master@7f48ad29f` / `734c15c8f`，共 22 个单因素功能/性能/稳定性提交落地至 `master@3145aecd8` 并通过 `git merge master` 合入 `rss-21@e2e7630d2`，`git merge-base --is-ancestor master rss-21 == 0`）。所有公网实验均在隔离临时端口与 `/tmp/rss-bench-reusable` 下执行，全程不触碰 `/home/rss-svr` 及生产端口，并在每轮结束后自动校验 `vps_intact=true`、`cli_intact=true`。

### 12.1 R0 归因基线（`L0/L1/N1/H1`）与 P03 A/B 证据

#### A. R0 四版本/协议同窗基线（`run2/r0_matrix.json`，2026-12-03 18:04+0800）
- **环境与实时线路**：`L0` 冻结 R1–R5 JAR（`bffe98c4e`，SHA-256 `f020f87e6d76...`）vs `L1`/`N1` Z6 最新 JAR（`9ccd20f3a`，SHA-256 `721134bef6a2...`）vs `H1` Hysteria2 BBR；实时 ICMP RTT `181.7 ms`（`6.7%` 丢包），原始直连 UDP 200×256B 送达 `88.0%`（P50 `173.6 ms`、P99 `179.9 ms`）。
- **结论定位**：`L0-A (576.8) > L1-A (485.6) > N1-A (323.3 KiB/s)`、`L0-C (384.7) ≈ L1-C (367.7) > N1-C (299.3 KiB/s)`，证明 Z6 的退化由 **公共 Core 瓶颈（`RS 20:10` CPU + KCP 重传入 FEC 形成 `2.78x–3.74x` 放大）** 与 **Native 独有热路径缺陷（P01 准入后静默丢包 + P02 每包 `30×` `drain/rescheduleTick` + P04 `onAppLimited` 空实现塌陷）** 共同导致。

| 组别 | 冷 `ping` P50 | 单流 12 MiB 下载<br>吞吐 / IP 放大 / VPS CPU | 单流 6 MiB 上传<br>吞吐 / IP 放大 / VPS CPU | 4×3 MiB 并发<br>聚合吞吐 / IP 放大 / VPS CPU | 普通 UDP 256B / 8KiB |
| --- | ---: | --- | --- | --- | :---: |
| **L0-A** (冻结 R1–R5 裸UDP) | `718.5 ms` | `576.8 KiB/s` · `1.81x` · `1478.0 s/GiB` | `456.2 KiB/s` · `1.47x` · `1392.6 s/GiB` | `603.3 KiB/s` · `1.80x` · `998.4 s/GiB` | `97.5%` / `0.0%` *(旧无T05)* |
| **L1-A** (Z6 `socks5` 裸UDP) | `682.1 ms` | `485.6 KiB/s` · `2.35x` · `2052.3 s/GiB` | `596.4 KiB/s` · `1.48x` · `1525.8 s/GiB` | `767.0 KiB/s` · `2.76x` · `1129.0 s/GiB` | `99.5%` / `100.0%` |
| **N1-A** (Z6 `native` 裸UDP) | `489.7 ms` | `323.3 KiB/s` · `3.71x` · `2923.5 s/GiB` | `393.0 KiB/s` · `1.72x` · `1844.9 s/GiB` | `588.4 KiB/s` · `2.19x` · `1396.9 s/GiB` | `99.0%` / `100.0%` |
| **H1-B** (Hy2 BBR 裸UDP) | `188.8 ms` | `3869.2 KiB/s` · `1.14x` · `106.7 s/GiB` | `2804.1 KiB/s` · `1.05x` · `134.8 s/GiB` | `8107.4 KiB/s` · `1.13x` · `54.6 s/GiB` | — |
| **L0-C** (冻结 R1–R5+u2r) | `605.1 ms` | `384.7 KiB/s` · `3.42x` · `2743.5 s/GiB` | `417.4 KiB/s` · `1.65x` · `1943.9 s/GiB` | `532.6 KiB/s` · `2.04x` · `1450.7 s/GiB` | `99.5%` / `0.0%` |
| **L1-C** (Z6 `socks5`+u2r) | `666.2 ms` | `367.7 KiB/s` · `2.78x` · `2793.8 s/GiB` | `484.6 KiB/s` · `1.94x` · `2051.4 s/GiB` | `179.2 KiB/s` (`ok=False`) · `2.93x` · `1979.6 s/GiB` | `98.5%` / `100.0%` |
| **N1-C** (Z6 `native`+u2r) | `510.1 ms` | `299.3 KiB/s` · `3.74x` · `3485.0 s/GiB` | `334.0 KiB/s` · `2.05x` · `2674.3 s/GiB` | `522.9 KiB/s` · `2.97x` · `1914.9 s/GiB` | `96.0%` / `0.0%` *(冷init丢包)* |
| **H1-D** (Hy2 BBR+u2r) | `189.3 ms` | `2125.4 KiB/s` · `1.20x` · `260.3 s/GiB` | `1525.8 KiB/s` · `1.36x` · `436.9 s/GiB` | `2018.2 KiB/s` · `1.21x` · `401.9 s/GiB` | — |

#### B. R3/P03 单因素 FEC 策略公网 A/B（`p03_ab/p03_ab.json`，ICMP RTT `181.7 ms` / `13.3%` 丢包）
- 在落地 R1 (`1a17df319`) + R2 (`9b4be3f5a`) + R3 (`744517232`) 后，同窗对比 `N1-C` 可靠流内部诊断模式与 `H1-D`：
  - **`auto`（轻起步自适应 RS + KCP 重传旁路 FEC）**：下载 **`1435.2 KiB/s`**（`1.71x`，`423.3 s/GiB`）vs `H1-D` `787.0 KiB/s`（`850.8 s/GiB`），单核 CPU 由 R0 的 `3485.0 s/GiB` 暴降 **`8.2×`**；
  - `kcp-only`：下载 `1214.2 KiB/s`（`1.58x`，`493.2 s/GiB`）、4×3M `1515.3 KiB/s`（`547.0 s/GiB`）；
  - `20:1`：下载 `1011.2 KiB/s`（`1.90x`，`736.4 s/GiB`）、4×3M `1641.3 KiB/s`（`508.6 s/GiB`）；
  - `20:2`：下载 `1052.4 KiB/s`（`1.77x`，`631.5 s/GiB`）、4×3M `1989.8 KiB/s`（`429.2 s/GiB`）；
  - 普通 UDP 仍保持独立自适应 RS 反馈通道，不受可靠流轻起步策略降级影响。

### 12.2 R1–R5 及压测修复提交演进（`master` 严格 Java 8 → `git merge master` 至 `rss-21`）

| 阶段 | `master` 提交 | 核心单因素改动 |
| --- | :---: | --- |
| **R1 (P01/S01)** | `1a17df319` | `UdpPacingScheduler` 可靠帧原子预留/提交、`antiAmp` 发送前预留、`RssNativeHub` 幂等 `OpenClaimTable` 重发完整初始 `OPEN_RESULT`、热 `OPEN` 重试保留 `earlyData` 与首包有界等待 |
| **R2 (P02)** | `9b4be3f5a` | EventLoop 批处理 `drain`/`flush`、O(1) `rescheduleTick` 快路径与合并 UDP `flush` |
| **R3 (P03)** | `744517232` | KCP 重传包旁路 FEC、可靠流轻起步自适应 RS、剔除本地 shed/内存预算耗尽对丢包率反馈的污染、优化 RS 编码循环 |
| **R4 (P04–P06)** | `baa1607ec`..`a2a132b5f` *(12 项单因素迭代)* | 补齐 `SharedSessionCongestionControl.onAppLimited()`、剔除反向 `DELIVERY_ACK` 细流污染 BDP、O(1) DRR 公平调度、零拷贝 `sealTagged`、`udp2raw` MTU 守卫、O(1) `KcpCore.check`、SACK 感知 `nsndBuf < cwnd` 在途控制、Schur 补 RS 快速解码与零拷贝 FEC 交付、近期 minRTT 队列过滤与弱网 2× ACK 冗余、按会话 SRTT/probe 预置新流初始 RTO（消除 200ms 初始 RTO 风暴）、`6ms / 16KiB` 微突发平滑与亚 10ms `tsFlush` |
| **R5 (S02–S05)** | `e25048ebc`、`c05c62aeb`、`ff597ab3f`、`a39c2194e` | `plain` TCP 与 RPC 健康解耦（RPC 失败不归零 `plain` 权重）；受管 `udp2raw` 实例代际/密钥指纹复用键、租约拥有者校验、异常恢复与 shutdown hook 清理；`RssServer` 512 端口 hop 池按需启停（`ip_local_reserved_ports` 合并 + owner/generation nft 表 + 失败不关 `adaptiveTcp`）；安全交叉修复（`openUdpRelayGroup` 鉴权、`MultiplexSessionConfig.poolKey()` 完整隔离、grant TTL 匹配 replay cache、`onOpenDatagramFlow` 路由/计费）；DNS single-flight 保留不可缓存响应扇出；`managedUdp2raw` YAML 读取注册与 POSIX stdin-EOF 守护重定向修复 |
| **长稳压测修复 1 (S1–S4)** | `8e6b25074` | 60 分钟压测首跑暴露并修复 4 项长稳缺陷：**S1** `ClientCarrierHandle.adoptLeaseId()` + 单调半 TTL 续租与过期兜底重建；**S2** `MultiplexStreamChannel`/`RssUdpFirstChannel` 半关闭排空与 `PKT_SESSION_CLOSE` + `RssNativeHub` 单定时惰性空闲会话/数据报流回收（保持空闲零 timer 不变量）；**S3** 热 `OPEN` 超时与 `isDeadCarrier()` 僵尸会话驱逐；**S4** 关闭期 `Sockets.disableAutoRead` Epoll `ENOENT` 防护与 `notifyAllStreamsWritability` CME 隔离 |
| **长稳压测修复 2 (S1/S4b)** | `3145aecd8` | 修复 `ResourceWatchman.JvmMetricsProvider.physicalFreeBytes()` 在 Linux 读取 `/proc/meminfo` `MemAvailable:`（而非裸 `MemFree`），根除健康 Linux 页缓存触发 `Level.CRITICAL` 导致 `RpcTransportClientPool` 缩容至 `0` 饿死租约续租与 DNS RPC；补齐 `Sockets.enableAutoRead` 半关闭（`isInputShutdown()`）防护及 `GlobalChannelHandler` 关闭期 `epoll_ctl ENOENT` 降级 |

### 12.3 R6 正式真实公网验收（`r6_acceptance_v7/r6_acceptance.json`，2026-12-04 01:46–02:02+0800）

- **测试基线**：`latest` JAR (`a2a132b5f`, SHA-256 `40446500...`) vs `L0` 冻结 JAR (`f020f87e6d76...`) vs `H1` Hysteria2 BBR；实时基线 ICMP RTT `176.8 ms`（0% 丢包），原始直连 UDP 200×256B 送达 `100.0%`（P50 `169.9 ms`、P99 `175.0 ms`）。所有大流传输均 `100%` `sha_ok=True`、`tcp_fallback_bytes=0 B`；清理核验 `vps_intact=true`、`cli_intact=true`。

#### A. Part A · C/D 主对照（`N1-C` vs `H1-D`，双方外置 `udp2raw --cipher-mode none`，`hop off`，3 轮交错）

| 指标 | `N1-C` 中位数 [min .. max]<br>(3 轮原值) | `H1-D` 中位数 [min .. max]<br>(3 轮原值) | `N1 / H1` 占比 | 80% 门槛 | `N1-C` IP 放大比<br>(中位 / 3 轮) | VPS CPU (`s/GiB`)<br>`N1-C` vs `H1-D` |
| --- | --- | --- | ---: | :---: | :---: | :---: |
| **单流 12 MiB 下载** | **`1861.0`** `[1745.7 .. 1886.4]`<br>(`1745.7 / 1886.4 / 1861.0`) | `2044.7` `[1701.6 .. 2067.1]`<br>(`2067.1 / 1701.6 / 2044.7`) | **`91.0%`** | **PASS** | **`1.30x`**<br>(`1.34 / 1.30 / 1.28`) | **`456.5`** vs `428.4` *(达 <800)* |
| **4×3 MiB 并发下载** | **`2132.8`** `[1564.6 .. 2195.8]`<br>(`1564.6 / 2195.8 / 2132.8`) | `2034.6` `[1988.5 .. 2410.8]`<br>(`1988.5 / 2034.6 / 2410.8`) | **`104.8%`** | **PASS** | **`1.33x`**<br>(`1.35 / 1.32 / 1.33`) | **`428.4`** vs `434.3` *(达 <800)* |
| **单流 6 MiB 上传** | `987.9` `[645.5 .. 1093.9]`<br>(`987.9 / 1093.9 / 645.5`) | `1982.6` `[1789.3 .. 2171.8]`<br>(`1982.6 / 2171.8 / 1789.3`) | **`49.8%`** | **未达标** | `1.77x`<br>(`2.59 / 1.37 / 1.77`) | `747.5` vs `308.9` *(达 <800)* |

> **Part A 上传未达标诚实归因（不降门槛、不掩盖）**：
> - 跨版本复测中（v5 `75.0%`、v6 `59.8%`、v7 `49.8%`），`N1-C` 下载与 4 并发已持续稳定达标 **`91.0%–180.3%`** Hysteria2 且 VPS CPU 仅 `415–457 s/GiB`、IP 放大比降至 **`1.30x–1.33x`**（较 R0 的 `299.3 KiB/s` / `3485 s/GiB` / `3.74x` 分别提升 **`6.2×`** 吞吐、降 **`7.6×`** CPU、降 **`2.9×`** 线流量）。
> - 单流 6 MiB 上传未能稳定跨越 80% 门槛的已实证瓶颈位于 **服务端内核接收缓冲**：`vps247` 默认未调优 `net.core.rmem_max = 212,992 B`（约 208 KiB，无法被非 sysctl 调优的用户态 `SO_RCVBUF` 突破），客户端经 `udp2raw` 上行高速写入时在 `vps247` 本地 `/proc/net/snmp` 产生 **`1,341–3,085` 次 `UdpRcvbufErrors`** 丢包，引发 KCP 上行重传与 `1.77x–2.59x` 线放大。对照下表 Part B 同窗测试中 `N1-C` 单流 6 MiB 上传达到 **`2037.6 KiB/s`**（`372.1 s/GiB`），60 分钟压测中 242 轮 2 MiB 上传中位数 **`1528.3 KiB/s`**（max `2479.8 KiB/s`），但按 Plan §14 严格判定，**Part A `ul_6M` vs `H1-D` 仍如实保留“未达标（49.8%）”状态**。

#### B. Part B · 同窗回归对比（`L0-C` vs `L1-C` vs `N1-C`，`udp2raw --cipher-mode none`，`hop off`）

| 组别 | 冷 `ping` P50 (`3` 次) | 热 `ping` P50 (`5` 次) | 单流 12 MiB 下载<br>吞吐 / 放大 / VPS CPU / FB | 单流 6 MiB 上传<br>吞吐 / 放大 / VPS CPU | 4×3 MiB 并发<br>聚合吞吐 / 放大 / VPS CPU |
| --- | ---: | ---: | --- | --- | --- |
| **L0-C** (冻结 R1–R5) | `715.5 ms` (`664.5..1733.0`) | `588.9 ms` (`581.2..2084.3`) | `617.9 KiB/s` · `1.63x` · `932.7 s/GiB` · `fb=4694 B` | `408.7 KiB/s` · `1.62x` · `1000.1 s/GiB` | `897.9 KiB/s` · `1.99x` · `1018.0 s/GiB` |
| **L1-C** (最新 `socks5`) | `695.6 ms` (`630.4..2983.8`) | `556.7 ms` (`539.7..581.2`) | `1023.6 KiB/s` · `1.69x` · `983.0 s/GiB` · `fb=509 B` | `716.0 KiB/s` · `2.50x` · `1182.7 s/GiB` | `1756.9 KiB/s` · `1.64x` · `497.5 s/GiB` |
| **N1-C** (最新 `native`) | **`486.2 ms`** (`479.9..1443.2`) | **`385.4 ms`** (`379.7..389.5`) | **`3138.1 KiB/s`** · **`1.30x`** · **`300.4 s/GiB`** · **`fb=0 B`** | **`2037.6 KiB/s`** · `2.14x` · **`372.1 s/GiB`** | **`3632.9 KiB/s`** · **`1.32x`** · **`216.7 s/GiB`** |
| **N1 vs L0 / L1 占比** | `-32.0%` / `-30.1%` | `-34.6%` / `-30.8%` | **`507.9%`** / **`306.6%`** (**PASS**) | **`498.6%`** / **`284.6%`** (**PASS**) | **`404.6%`** / **`206.8%`** (**PASS**) |

- **架构收益实证**：`N1-C` 全部三项吞吐大幅超越 `>=90% L0` 与 `>=90% L1` 门槛（达到 `L0` 的 `4.05×–5.08×`、`L1` 的 `2.07×–3.07×`），冷/热 `ping` TTFB 较 `L0`/`L1` 降低 **`30.1%–34.6%`**（且 5 次热 `ping` 稳定在 `379.7–389.5 ms`，会话复用仅 `270 B` RPC、下载期间 `rpc_ctrl_bytes=0 B`、`tcp_fallback_bytes=0 B`）。

#### C. Part C（普通 UDP 独立验收 + 活会话黑洞切换）与 Part D（Linux 真机 Root 受管载体与 512 端口池）
- **普通 UDP 256 B（150 包）**：送达 **`100.0%` (`150/150`)**、`0` 重复、P50 `181.3 ms`、P95 `271.5 ms`、P99 `314.4 ms`、`tcp_fallback_bytes=0 B`（验证可靠流 RS 调优未损害普通 UDP 独立 RS 保护）。
- **大数据报 UDP 8 KiB（60 包）**：送达 **`100.0%` (`60/60`)**、`0` 重复、P50 `185.7 ms`、P95 `198.5 ms`、P99 `214.1 ms`、`tcp_fallback_bytes=0 B`。
- **活同会话 24s 双向黑洞切换（`320 KiB` 慢流）**：`SIGSTOP`/`SIGCONT` VPS `udp2raw` → **`tcp 0 -> 1 -> 0`**、完整交付 `327,680 / 327,680 B`（**`sha_ok=True`**、`25.919 s`）。
- **Part D1 · 512 端口 hop 全局池真机 Root 验收（`24000-24511`）**：启动期零主动 nft 表（`nft_at_boot_empty=true`）；首个 hop 请求按需建立属主/代际隔离表 `table inet rxrss_hop_24000_24511_pid_302847_inst6e1e3dbc_g1`；合并 `ip_local_reserved_ports=true` 且不修改 `ip_local_port_range`（`ephemeral_range_untouched=true`）；停服后表自动清空（`nft_after_stop_empty=true`）。
- **Part D2 · 受管 `udp2raw` 真机 Root 验收**：自动拉起服务端与客户端单实例进程，命令含 `--cipher-mode none --auth-mode hmac_sha1 --conf-file /tmp/rx-udp2raw-*.conf`；`no_secret_k_in_ps=true`（`-k` 密钥不入 `ps`/日志）、临时密钥文件权限 **`-rw------- (0600)`**；4 MiB 下载 **`sha_ok=True`**；正常停服后 `clean_stop_vps_u2r=true`、`clean_stop_cli_u2r=true`、`clean_stop_tmp_confs=true`。

### 12.4 60 分钟连续混载真机稳定性压测（`r6_soak_60m/soak_60m.json`，2026-12-04 04:25–05:28+0800）

> 在 `master@3145aecd8` 合并至 `rss-21@e2e7630d2`（Fat JAR SHA-256 `1e294e4949ff...`）上执行：先以 6 分钟预演 v2（`soak_preflight_6m_v2.json`，19/19 轮全通、4 次续租、`epoll_ctl=0`、`fds 33->50->40`）验证修复闭环，随后运行完整 **60 分钟连续混载压测**（`duration=3600s` + `T+1800s` 受控 25s 路径黑洞窗口 + `60s` 停载恢复观察窗，全程启用受管 `udp2raw`）。
> - **硬件边界说明**：`vps247` 为真实 1 vCPU / `960 MiB`（`MemTotal=983,724 kB`，含既有线上生产服务共享主机），本轮以 `VmRSS`、`MemAvailable`、`SwapUsed`、`fds`、`Threads`、conntrack 及零增长趋势核验 `1 vCPU / 768 MiB` 预算；独立 `768 MiB` cgroup/VM 硬限隔离未另设容器，如实标注。按 2026-12-03 计划约定，1h 稳定不代表 24h 或无限期无泄漏。

#### A. 业务负载汇总（连续 242 轮、累计校验 `2.364 GiB` TCP 有效载荷 + 242 轮双档 UDP + 726 次短连接 + 242 次 DNS）

| 业务负载项 | 完成 / 失败 | 完整性 / 零送达统计 | 吞吐或延迟分布（`min / P50 / P95 / P99 / max`） |
| --- | :---: | --- | --- |
| **TCP 单流下载（4 MiB）** | **`242 / 0`** | `1,015,021,568 B`，100% SHA-256 | `499.1 / 2597.1 / 2922.2 / 3070.0 / 3106.9 KiB/s`（均值 `2526.4`） |
| **TCP 单流上传（2 MiB）** | **`242 / 0`** | `507,510,784 B`，100% SHA-256 | `493.5 / 1528.3 / 2176.3 / 2365.1 / 2479.8 KiB/s`（均值 `1555.5`） |
| **TCP 并发下载（2×2 MiB）** | **`242 / 0`** | `1,015,021,568 B`，100% SHA-256 | `807.5 / 2575.3 / 3040.0 / 3149.6 / 3261.9 KiB/s`（均值 `2551.4`） |
| **短连接 HTTP Ping（3 次/轮）** | **`242 / 0`** | `726/726` 成功 | `296.9 / 304.3 / 315.3 / 328.9 / 477.2 ms` |
| **普通 UDP 256 B** | **`242 / 0`** | 0 次整组 0%；均值 **`99.97%`**（min `98.0%`） | P99 延迟：`148.4 / 153.3 / 162.3 / 176.2 / 211.5 ms` |
| **大数据报 UDP 8 KiB** | **`242 / 0`** | 0 次整组 0%；均值 **`99.92%`**（min `93.33%`） | P99 延迟：`148.6 / 151.5 / 160.3 / 182.3 / 225.6 ms` |
| **统一 DNS Core 查询** | **`242 / 0`** | 0 失败（热 L1 + 1s 后台刷新命中） | `0.63 / 0.88 / 1.48 / 421.82 / 1058.22 ms` |
| **受控中段路径黑洞（`T+1806.4s` 单列）** | **PASS** | `SIGSTOP` VPS `u2r PID 525535` 25s；`327,680 B` **`sha_ok=True`** | **`tcp 0 -> 1 -> 0`**（`24.993 s`），立即恢复纯 UDP 并继续无故障运行 30 分钟 |

#### B. 60 分钟资源轨迹、GC、受管载体续租与日志审计（65 次 ~60s 周期采样 + 60s Grace 回收）

| 采样节点 | VPS JVM `VmRSS` | VPS `fds` / `Threads` | VPS 累计 CPU (`JVM` / `u2r`) | `tcp_fb` | CLI JVM `VmRSS` / `fds` | 受管 `udp2raw` PID (`vps` / `cli`) |
| --- | ---: | :---: | :---: | :---: | :---: | :---: |
| **`T+0s`（启动基线）** | `238,392 kB` (`232.8 MiB`) | `33` / `34` | `34.97 s` / `0.02 s` | `0` | `442,416 kB` / `72` | `[525535]` / `[1181687]` |
| **`T+257s`（4 分钟）** | `304,656 kB` (`297.5 MiB`) | `50` / `35` | `118.33 s` / — | `0` | `530,336 kB` / `154` | `[525535]` / `[1181687]` |
| **`T+627s`（峰值 RSS）** | `307,660 kB` (`300.4 MiB`) | `50` / `35` | `231.72 s` / — | `0` | `541,996 kB` / `154` | `[525535]` / `[1181687]` |
| **`T+1213s`（20 分钟）** | `301,544 kB` (`294.5 MiB`) | `50` / `33` | `390.25 s` / — | `0` | `546,864 kB` / `154` | `[525535]` / `[1181687]` |
| **`T+1791s`（故障前）** | `301,300 kB` (`294.2 MiB`) | `52` / `35` | `525.62 s` / — | `0` | `422,640 kB` / `160` | `[525535]` / `[1181687]` |
| **`T+1862s`（故障恢复后）** | `301,576 kB` (`294.5 MiB`) | `48` / `36` | `534.12 s` / — | `0` | `422,660 kB` / `135` | `[525535]` / `[1181687]` |
| **`T+2963s`（49 分钟）** | `302,672 kB` (`295.6 MiB`) | `51` / `37` | `819.75 s` / — | `0` | `442,328 kB` / `159` | `[525535]` / `[1181687]` |
| **`T+3610s`（停载末态）** | `302,532 kB` (`295.4 MiB`) | `51` / `35` | `961.66 s` / `313.78 s` | `0` | `448,352 kB` / `159` | `[525535]` / `[1181687]` |
| **`T+3671s`（+60s Grace）** | **`302,472 kB` (`295.4 MiB`)** | **`42` / `33`** | `965.92 s` / — | **`0`** | **`448,300 kB` / `113`** | `[525535]` / `[1181687]` |

- **关键稳定性结论**：
  - **零漂移与清晰回落**：VPS JVM `VmRSS` 在 `T+257s..T+3671s` 持续平稳于 `294.2–300.4 MiB`（零爬升），`fds` 稳态 `50–53` 并在 60s grace 回落至 `42`（CLI `fds` 由 `159` 回落至 `113`），`Threads` 稳态 `33–37` 回落至 `33`，VPS `conntrack` `191 -> 145..282 -> 196`，VPS `SwapUsed` `201,696 -> 188,388 kB`；客户端 `jstat` 60 分钟 `YGC 12 -> 169`（`0.65 s`）、**`FGC = 0` (`0.000 s`)**、Old Gen `29.2 -> 33.1 MiB`。
  - **1 vCPU 平均负载**：60 分钟混载总计消耗 VPS JVM `926.69 s`（`25.7%` 单核）+ 受管 `udp2raw` `313.76 s`（`8.7%` 单核，RSS `704 kB`）= **`1240.45 s`（平均 `34.4%` 1 vCPU，含 UDP/DNS/空闲折合 `524.8 s/GiB`）**。
  - **受管载体续租与错误扫描**：全程同一对受管 `udp2raw` 实例（`525535` / `1181687`）存活 60 分钟，**`cli_u2r_lease_renewals = 40`**（严格 90s 半 TTL 续租同一租约）、**`vps_u2r_idle_stops = 0`**；日志全量扫描 **`vps_oom_or_leak_lines = 0`**、**`cli_oom_or_leak_lines = 0`**、**`vps_epoll_ctl_errors = 0`**、**`cli_pool_capacity_errors = 0`**；停服后 `vps_u2r_clean = true`、`cli_u2r_clean = true`（注：`graceful_shutdown.*_tmp_confs_clean` 报告 `false` 系因先前诊断脚本 `SIGKILL` 遗留的历史 `/tmp/rx-udp2raw-*` 文件未被清空，干净主机停服删文件已于 Part D2 验证为 `true`）；另在 `21:05:00–21:05:02` 偶现 2 条 Caffeine 异步维护任务入 `ThreadPool GLOBAL` 满队瞬时拒绝告警，对全部 242 轮业务零影响；`vps_intact = true`、`cli_intact = true`。

### 12.5 双 JDK `PARANOID` 全量回归与 Plan §14 验收记分卡

- **Temurin JDK 8 (`master@3145aecd8`，`-DskipTests=false -Dio.netty.leakDetection.level=PARANOID`)**：
  - 全量 `677` 项用例，**`LEAK = 0`**；全部 R1–R5/Transport/Native/FEC/Pacing/CC/Carrier/DNS/Pool/Watchman 用例（含 `R5StabilitySecurityAndCarrierTest` 10/10、`ResourceWatchmanTest` 11/11、`ObjectPoolV5DynamicCapacityTest` 8/8、`RssTest` 81/81 跳过 2、`DnsOptimizationTest` 24/24、`DnsServerIntegrationTest` 10/10、`DnsTcpPortMuxHandlerTest` 4/4、`Z4DnsCoreUnifiedCacheTest` 5/5）**100% PASS**。
  - 诚实记录的非本轮回归项：`SocksProxyServerIntegrationTest` 第 2049 & 2108 行（R0 之前既有失败，`dailyPortFirst=0` 默认值导致）；`ShadowsocksServerIntegrationTest:225` 在全量并发跑时遇 1 次随机端口 `BindException`，紧随其后 JDK 8 `PARANOID` 独立复跑 **`12/12 PASS`（`LEAK=0`）**。
- **OpenJDK 21 (`rss-21@e2e7630d2`，经 `git merge --no-edit master`，`IS_ANCESTOR_EXIT=0`，Fat JAR SHA-256 `1E294E4949FFDB62FA90030E4E9C4CC615164AAC4714BECCE84EB63174C0ADE6`)**：
  - 全量 `677` 项用例，**`LEAK = 0`**；全部 Transport/Native/FEC/Carrier/`R5StabilitySecurityAndCarrierTest`（10/10）/`RssTest`（81/81）/`ShadowsocksServerIntegrationTest`（12/12）**100% PASS**。
  - 诚实记录的既有 JDK 21/worktree 项：`SocksProxyServerIntegrationTest` 2049 & 2108（R0 前既有）；`DnsTcpPortMuxHandlerTest:79`（JDK 21 `OpenJdkSelfSignedCertGenerator` 证书生成异常）；`DnsOptimizationTest`（2 项）与 `DnsServerIntegrationTest:206`（Netty 4.2 A/AAAA 行为差异）；`ResourceWatchmanTest:110`（`rss-21` worktree `rx.mv.db` H2 锁冲突，JDK 8 上 11/11 通过）。

| Plan §14 硬门槛 | 实测结论 | 关键证据 |
| --- | :---: | --- |
| **1. C/D 主对照（`N1-C` vs `H1-D`，`udp2raw cipher none`，`hop off`，>=80%）** | **部分未达标** | **下载 `91.0%` PASS**（`1.30x`、`456.5 s/GiB`）、**4×3M 并发 `104.8%` PASS**（`1.33x`、`428.4 s/GiB`）、**普通 UDP 256B/8KiB `100.0%` PASS**；**单流 6M 上传 `49.8%` 未达 80% 门槛**（`vps247` 默认 `net.core.rmem_max=212992` `UdpRcvbufErrors` 导致；不降门槛，如实保留未通过状态） |
| **2. 同窗 `L0-C / L1-C / N1-C`（>=90% L0 & >=90% L1）** | **PASS** | 下载 `507.9%/306.6%`、上传 `498.6%/284.6%`、4×3M `404.6%/206.8%`；冷/热 `ping` 降 `30.1%–34.6%`；`tcp_fallback_bytes=0 B` |
| **3. 60 分钟连续混载稳定性（1 vCPU / 768 MiB 预算 + 受控故障窗口）** | **PASS** *(注宿主 `960 MiB`)* | `242/242` 全负载 0 失败（`2.364 GiB` SHA-256）、`T+1806s` 黑洞 `tcp 0->1->0`、`VmRSS` 稳态 `294–300 MiB`、FDs `51->42` 回落、`FGC=0`、`40` 次续租、`0` OOM/LEAK/`epoll_ctl` |
| **4. 安全 / 正确性 / 受管载体 / 512 Hop 池真机 Root / DNS / 兼容** | **PASS** | `R5StabilitySecurityAndCarrierTest` 10/10、Part D1 512 池按需表与预留端口、Part D2 受管 `udp2raw` `0600` 无密钥泄漏 |
| **5. 双 JDK `PARANOID`（`master` JDK 8 → `git merge` `rss-21` JDK 21 + Fat JAR）** | **PASS** *(既有非本轮失败单列)* | 双 JDK 677 用例均 **`LEAK=0`**；`git merge-base --is-ancestor master rss-21 == 0`；Fat JAR SHA-256 已归档 |
| **6. 文档 / 计划 / 参考手册 / `.memory` ADR 同步** | **PASS** | §10/§11 零覆盖，§12 完整追加；未达标项与环境边界全部如实记录 |

---

## 13. 2026-12-06 · `weak` 性能瓶颈定位、单因素修复、全范围 Native Hop 与运行时加固

- **代码基线与候选制品**：
  - `master@56f9e35c5`（7 笔单因素提交，严格 Java 8 `--release 8`）→ `git merge --no-edit master` 合入 `rss-21@01945e876`（`git merge-base --is-ancestor master rss-21 == 0`）。
  - 候选 Fat JAR SHA-256：`E2002775D3654320CD37B86E88AD77C1D4EC80C329FC45717D1E5BFCA0399E80`。

### 13.1 前置三载体基线（`rss-21@cf3a971f1`，`T:\TEMP\ai\20261206\weak-pretest\`）与根因定位
- **实网前置发现**：实时链路丢包升至 `6.7%–20%` ICMP / `89%–97%` UDP echo，RSS Native `weak` 相对 Hysteria2 占比在裸 UDP（短流 DL `21.8%` / UL `30.2%` / 并发 `33.2%`，长流 DL `17%` / UL `32%`）、`udp2raw`（`22.5% / 47.5% / 42% / 65% / 42%`）与 `hop`（`16.6% / 34.2% / 25.6% / 16% / 33%`）下均显著落后；裸 UDP 上传 CPU `1219 s/GiB` vs Hy2 `131 s/GiB`，且服务端 `UdpRcvbufErrors` 与 RSS UDP socket `drops` 在全部 7 次实测上传中 **1:1 严格吻合**（`423/423` 至 `14866/14866`）。
- **已排除假设**：`a2a132b5f..cf3a971f1` 全量 diff 证实无 Transport Core 新回归；`udp2raw` 并非唯一/主因；Linux 隔离空闲态 `0.04s / 0.05s` 排除空转；双端 `/proc/cpuinfo` 均具备 `aes`（AES-NI）。
- **已确认并逐项独立提交的 7 项修复**：
  1. `73339a1d6`（Factor 1）：修复服务端/代理全部 11 处 `FixedRecvByteBufAllocator` 默认 `maxMessagesPerRead=1` 覆盖（恢复 `64` + Epoll `MAX_DATAGRAM_PAYLOAD_SIZE` 启用 `recvmmsg`），`RssNativeHub` / `MultiplexTransportSession` 改为 `channelReadComplete` 批提交。
  2. `b42fd49dc`（Factor 2）：修复 `KcpCore` `parseUna` 早于 `parseAck` 导致顺序流 `minRtt=0/srtt=0/cwnd` 萎缩 3.6×；修复 `weak` 16-ACK 批下 `fastack` 仅 +1（恢复延迟 16×）；增加 ACK 驱动即时 `flushNow` 与 `sndBuf` O(1) 扫描游标。
  3. `b0c506de0`（Factor 3）：`SendBudget` 改为按实际交付载荷分母与纯 500ms 时间窗轮转（修复 64 KiB 字节轮转截断与高损 BBR 线速塌陷）；`weak` `SendBudget` 提升至 `4 MiB/s, 15ms, 64 KiB`；修复 LAN BDP 20ms 地板。
  4. `be3fec416`（Factor 4）：`FlagsEnum` 增加零分配单参重载（消除 `95.6 MiB` `RunFlag[]`）；`FecGroupDecoder` 零拷贝旁路 + 有界 48 分片复用池（消除 `37.9 MiB`）；`AesGcmByteBufCrypto` 单 NIO 缓冲单趟 `doFinal`（消除 `18.3 MiB`）；`TcpBackpressureHandler` 可写立即恢复消除 48ms 读停顿；干净链路自适应跳过 `weak` 2× 控制包双发。
  5. `aa3815575`（U00a）：实现 Native v4 全范围 UDP 端口跳跃（`rss-udp-hops.sh` 多对一范围重定向、客户端按需申请 `PORT_HOPPING` 租约 + make-before-break 换新本地临时端口规避 Linux conntrack DNAT 冲突 + RX-only grace、服务端验证单调 `(epoch, seq)` 后迁移回包通道）；`Z5WeakPerfAndDynamicDeadlineTest` 验证 6 次实时切换零丢包。
  6. `8f9c94e7a`（S06–S08）：`ShellCommand` `0700` 运行目录与 `SIGKILL` 清理 trap；`TransportCarrierManager` 重启代际 `generation` 递增与客户端自动重建对齐；`RssRpcApp` 租约强制绑定 FAST 认证 `remotePeerId`（fail-closed）+ 全局/单载体/单主体限额（256/128/16）与 60/min 限频；修复 `RssNativeHub` 会话注册竞争与 EventLoop 亲和清理。
  7. `56f9e35c5`（S09–S11）：收紧 `epoll_ctl` 忽略至 `ENOENT/EBADF` 并加诊断计数；`ResourceWatchman` 支持 `/proc/self/cgroup` 嵌套 cgroup v2/v1 限额解析；`ObjectPool` `CRITICAL` 保留控制面保底容量 `1`；修复 JDK 21 `ThreadPoolExecutor` 通过 `Thread.start(ThreadContainer)` 绕过 `PoolWorkerThread.start()` 导致自适应扩容误回滚的跨 JDK 缺陷；同步 1 vCPU / 896 MiB 整机默认 preset（`start.sh`、`rss-svr.service`、`rollback.sh`、`rss-remote.sh`）。

### 13.2 本地 `WeakLocalProfiler` 逐因素验证汇总（Windows JDK 21）

| 场景 | 基线（修复前） | Factor 1+2 | Factor 1+2+3 | Factor 1+2+3+4 | 净提升 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `loopback-0ms-0pct` DL | `996 KiB/s` | — | `11,278 KiB/s` | `10,063 KiB/s` | **~10.1×** |
| `loopback-0ms-0pct` UL | `4,713 KiB/s` | — | `19,977 KiB/s` | `20,324 KiB/s` | **4.31×** |
| `wan-180ms-0pct` DL (`minRtt / cwnd`) | `1,523 KiB/s` (`0 / 259`) | `2,541 KiB/s` (`180 / 1792`) | — | **`3,300.5 KiB/s`** (ACK 线流 `-46.5%`) | **2.17×** |
| `wan-180ms-0pct` UL | `~1,850 KiB/s` | — | `3,064 KiB/s` | **`3,772.6 KiB/s`** | **2.04×** |
| `wan-180ms-10pct-comp3` DL / UL | — | — | UL `2,101 KiB/s` | **`1,529` / `2,222.5 KiB/s`** (CPU `-66%`) | — |
| `wan-180ms-10pct-comp0` DL / UL | — | — | — | **`1,613` / `2,200.5 KiB/s`** | — |

### 13.3 隔离 Linux 6.8 Epoll JDK 21 暖态 JFR 前后对照（`rssClient` 回环隔离端口 `36885–39920`，`180ms RTT + 10%` 双向对称丢包）

| 指标 | 基线（`cf3a971f1`） | 优化后（`01945e876`，JAR `E2002775...`） | 变化 |
| --- | ---: | ---: | ---: |
| **WARM-UL-6MiB 吞吐** | `1,457 KiB/s` (`4.22 s`) | **`2,414.8 KiB/s`** (`2.54 s`) | **+65.7% (1.66×)** |
| **WARM-UL-6MiB SVR `epollEventLoop` CPU** | `0.500 s` (`85.3 s/GiB`, sys `30%`) | **`0.360 s`** (`61.4 s/GiB`) | **-28.0%** |
| **WARM-DL-8MiB 吞吐** | `1,911 KiB/s` (`4.29 s`) | **`2,109.4 KiB/s`** (`3.88 s`) | **+10.4%** |
| **WARM-DL-8MiB SVR `epollEventLoop` CPU** | `0.900 s` (`115.2 s/GiB`, sys `21%`) | **`0.730 s`** (`93.4 s/GiB`, sys `19%`) | **-18.9%** |
| **WARM-UDP-200 送达（普通 UDP）** | `196 / 200` (`98.0%`) | **`195 / 200`** (`97.5%`) | 无回归 |
| **JFR SVR `[Lorg/rx/core/RunFlag;` 分配** | `95.65 MiB` | **`0 MiB`** | **-100%** |
| **JFR SVR `FecGroupDecoder.decode` `[B` 分配** | `37.89 MiB` | **`0 MiB`** | **-100%** |
| **JFR SVR `AesGcmByteBufCrypto` `[B` 分配** | `18.27 MiB` | **`0 MiB`** | **-100%** |
| **JFR GC 停顿次数（SVR / CLI）** | — | **`3` / `1`** | 低 GC 开销 |

### 13.4 双 JDK `PARANOID` 回归与剩余实网验收状态
- **Temurin JDK 8 (`1.8.0_504`，`master@56f9e35c5`)**：三模块（`rx`/`rxlib`/`rxlib-x`）严格 `--release 8` 编译通过；15 组核心回归套件（`KcpCoreAndEngineTest`、`R3NormalUdpPathAndFecTest`、`R4PacingAndBdpWindowTest`、`R4CongestionCopyAndZlibTest`、`Z2NativeMultiplexAndZeroRttTest`、`Z3CarrierAndDatagramTest`、`Z5WeakPerfAndDynamicDeadlineTest`、`R5StabilitySecurityAndCarrierTest`、`R5GfwCleanupEgressAndFastRpcTest`、`TcpBackpressureHandlerTest`、`Aes256GcmByteBufCryptoTest`、`GlobalChannelHandlerTest`、`ResourceWatchmanTest`、`AdaptiveThreadPoolV2Test`、`ObjectPoolV5DynamicCapacityTest`）合计 **`133/133` PASS（0 失败，0 跳过，`PARANOID LEAK=0`）**。
- **Temurin JDK 21 (`21.0.12.1`，`rss-21@01945e876`)**：相同 15 组核心回归套件 **`133/133` PASS（0 失败，0 跳过，`PARANOID LEAK=0`）** + Fat JAR 重打包通过。
- **尚未执行的实网/长时验收（明确标“未验证”，已生成独立中档模型执行清单）**：
  - 详见 `docs/plan/20261206-rss-weak-post-opt-verification-checklist.md`：公网三载体六组优化后复测（含 128 端口 hop `>=3` 次真实切换）、`rmem_max` 单因素 A/B/A、隔离 `netem` 矩阵、同窗 `L0/L1/N1`、Server 896 MiB 严格硬限 + Client `<4 GiB` 边际收益选型，以及 1 小时严格预算混合稳定性压测。


---

## 14. GeoIPSearcher Country / City 双库隔离与按需加载基准（2026-12-11）

- **测试样本与环境**：Windows 本机 Temurin JDK 8 (`1.8.0`)；真实 `Country.mmdb`（Loyalsoldier，`7,583,569 B`，SHA-256 `507da9bf6396e9f8...`，`GeoLite2-Country`）与 `City.mmdb`（GeoLite2-City，`50,443,225 B`，SHA-256 `4f7eab581408435a...`）；固定随机种子 `20261211L`，热集 256 IP（1,000,000 ops）、冷集 16,384 IP（100,000 ops，超出 4096 缓存）。

| 场景 | 改造前基线 | 改造后（双库隔离 + 固定类型） | 变化 |
| --- | ---: | ---: | ---: |
| **Country-only HOT (1T, 1M ops)** | `3,218,683 ops/s` (`avg 310.7 ns`) | **`3,296,390 ops/s`** (`avg 303.4 ns`) | **+2.4%**（缓存命中零原子借用） |
| **Country-only COLD (1T, 100k ops)** | `39,195 ops/s` (`p50 22.3 µs / p95 50.7 µs / p99 90.8 µs`) | **`193,822 ops/s`** (`p50 3.8 µs / p95 7.8 µs / p99 13.9 µs`) | **4.95× 吞吐 / P99 -84.7%**（消除 miss 时 `tryCity` 异常探测） |
| **Dual-DB HOT (4T: 2 Country + 2 City, 800k ops)** | — | **`2,439,216 ops/s`** (`328.0 ms`) | 双库并发无跨库锁竞争 |
| **Country-only City 初始化 / 下载计数** | — | **`0` / `0`** | 严格零 City 资源占用 |

- **专项与回归测试**：`GeoIPSearcherTest`、`GeoIPSearcherDualDatabaseTest`、`GeoIPSearcherDownloadTest`、`GeoIPSearcherConcurrencyTest`、`GeoIPSearcherBenchmarkTest`、`UserRuleMatcherTest`、`V2RayGeoManagerLoadTest`、`V2RayGeoUpdateAndConsistencyTest` 合计 `33/33` PASS；`RssTest` `81/81` PASS（2 skipped）。

## 15. 2026-12-27 · RSS 多上游、传输可靠性与公网对照

### 15.1 制品与口径

[实施计划](plan/20261227-rss-transport-performance-and-udp-reliability-plan.md)的时间预算按本次要求改为一次 600 s，含启动、切换和排空。测试工具见 [tools/rss](../tools/rss/README.md)，分流配置见 [RSS 传输 §2.1](rss-transport.md#21-按域名选择-rss-server)。只做本地集成与隔离测试，未发布。

| 角色 | master 参考 | JDK 21 打包提交 | JAR SHA-256 |
| --- | --- | --- | --- |
| OLD | 4c241a50d | 37eed67e336f1c3180ea3b806cfecfc814a3ab03 | 898cf510ee1cd41c855d2845c4dc3ae455be70f758469babeb13b93580558413 |
| BASE | d6b419005 | 36a9ae23ef4463a1c19e556540e98a63ce611159 | 2b8c3a9940567e43bc72679970da1cad9a8df22c8fb372592ef3ffdaec5de5ca |
| FIX | cba596cf8 | 418838a450caf48d0a9cda294bdf4afc56f02fc5 | 0b2c60de657e4fec676a9a80f1e0a6e0194c489779532abd6c810a34123c74bb |

- JDK 21 双端同包，构建命令为 `mvn.cmd -pl rxlib -am "-DskipTests=true" package`。OLD 使用可追溯的源码重建版本。历史 OLD 的摘要为 0240681037f4ada23e30c5fd2514c9186815b9c65351470437fdff7b51ef5e13，与重建包相差 18 个条目，涉及 GeoIP，内嵌依赖一致。BASE 与历史临时制品逐字节一致。
- 生产默认参数与协议保持不变。复用现有用户规则、DNS 解析和合并、UDP 出口、握手与切换、KCP 和发送预算。确定性回归证实累计 ACK 补洞计数重复、可选包挤占可靠预留、首流未用协商后的 MTU、取消开流后晚到出口未关闭和饱和时内部状态回收滞后。没有证据将历史 Shadowsocks 三轮零收全部归于其中任何一项。

### 15.2 Windows 功能回归

- JDK 8 按计划三组启用 PARANOID，RPC 56、数据 95、集成 152，其中 PSK 2 项默认跳过，另用进程级临时密钥复测 2/2。逐类齐全，未发现 LEAK。含 20 组 Native 开流状态组合，以及 Shadowsocks 冷启动和首次握手丢失测试。另有 DeepSeek CLI 两轮专项 PASS，首次评审超时记为 INCONCLUSIVE，离线 Python 6/6。
- 默认 Maven 发现会执行 TestCore.codec 的 2 亿次写库。首轮因锁竞争采样断言失败且进入该独立压测而中止。默认 H2 缓存与碰撞测试表已被测试写入。后续隔离临时库，保留常规后缀测试和 TestAgent、TestBean，排除 TestCore、TestIO、TestUtil、TestSocks、UdpRedundantEncoderPerformanceTest、GeoIPSearcherBenchmarkTest。未完成无筛选全量命令。
- JDK 8 常规组首次 1,562 项，失败 6，跳过 9。线程池 28/28 通过。两类 trace 用例与开启自动追踪的测试分 JVM。嵌套 SOCKS 分健康 UDP 和仅控制 UDP 丢失两种场景验证，原 CONNECT 断言保留在故障组。嵌套与 trace 组 8/8。注册中心重连、属性登记曾分别失败，未能稳定复现，保留风险。修复饱和清理后注册中心、打洞、RPC 饱和及事件路由组合 35/35。各失败项已覆盖复测，未把分组复测计作原组合一次通过。
- JDK 21 先在 260fc640a 上复跑 RPC 56、数据 95、集成 152（2 项 PSK 单独通过）。初次集成复用库有只读写入错误且 600 ms 请求超时，停止后每个进程使用独立临时库，原组通过。第一次常规组进入物理内存 CRITICAL 后停止，保留现场，给进程加 1,280 MiB 堆上限。只适用 JDK 8 的两个 trace agent 类按 JDK 8 的 11/11 计，JDK 21 常规组 1,513 项中失败 3、错误 2、跳过 8，另分组饱和及注册中心等 35/35、trace 4/4。线程池许可、H2 并发和排空信号（文件时间超前 1 ms）原断言复测 3/3。默认 JDK 21 自签证书提供方不可用，DNS 端口复用和 HTTP 本地 TLS 复测仅向 Surefire 追加本机已有的 Bouncy Castle 1.84，9/9。未把该依赖加入工程。不能据此判定默认环境全绿。
- 后续合入的 cba596cf8 只删除两个编辑器配置文件，对应打包提交 418838a45。已验证分支祖先关系及 Java、POM、工作流不变。BASE 到 FIX 内嵌依赖差异为零。未推送或部署。

### 15.3 公网短样本

- 运行标识 rxperf-271226-2201。客户端 rx-linux，6 vCPU，服务端 vps247，1 vCPU、约 960 MiB，共享公网。两端 JDK 21.0.13，网卡 MTU 1500。Java 客户端堆 96–256 MiB、堆外 256 MiB、2 个 reactor，服务端堆 48–112 MiB、堆外 96 MiB、G1、1 个 reactor。每组单一上游，RSS WEAK，直连和外置载体各自配对。Hy2 v2.14.0 使用默认拥塞控制，未指定带宽。外置 udp2raw 使用 UDP 模式，无防火墙变更。H 客户端 SHA-256 为 90d46950cad9b348b11b7a1fa328ee5c503922fa4010f708ee4add3ee899db04，服务端为 fc25edff9948708cb00a4ff01f3bccde677660aca050133bb1ad46c6860362d2。
- 一次窗口顺序及预算为 OLD 88 s、BASE 88 s、FIX 88 s、H 57 s、H 外置 57 s、FIX 外置 88 s、FIX 混载 119 s、排空 15 s。每个代理都冷启动，共用绝对截止时间。每个方向目标 14/14/20 s，启动过慢时按比例截短，低于目标 80% 的单项无效。缺行代表未取得结果，不能按零或成功处理。
- 只计校验通过的完整 64 KiB 块，上传需回传序号。cutoff 代表截止时仍有在途读取。单位 CPU 由服务端代理进程 CPU 秒插值得到，外置进程未计入该列。IP 倍率按客户端测试端口双向 IPv4 总字节除以应用交付字节计算，采样误差、迟到和未交付流量均会影响结果。混载小流同时存在 DNS 流量，不能直接与独立窗口相比。丢包按同一 socket inode 的累计计数增量统计，峰值 rb 为该进程所有被采样 socket 中的最大接收缓冲值。

| 版本 / 链路 | 方向 | 秒 | 各流 KiB | KiB/s | Jain | 代理 CPU s/GiB | IP 倍率 | 截止时仍在读的流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| OLD / direct | download | 8.39 | 640 | 76.33 | 1.00 | 11122.55 | 1.35 | 截止 × 1 |
| OLD / direct | upload | 8.36 | 1024 | 122.45 | 1.00 | 6981.11 | 3.18 | 截止 × 1 |
| OLD / direct | four | 11.98 | 640/576/512/640 | 197.71 | 0.99 | 4292.49 | 2.35 | 截止 × 2 |
| BASE / direct | download | 7.34 | 448 | 61.01 | 1.00 | 13089.46 | 1.41 | 截止 × 1 |
| BASE / direct | upload | 7.34 | 2048 | 278.99 | 1.00 | 3108.64 | 2.69 | 截止 × 1 |
| FIX / direct | download | 9.40 | 896 | 95.31 | 1.00 | 8930.70 | 1.85 | 截止 × 1 |
| FIX / direct | upload | 9.40 | 1920 | 204.29 | 1.00 | 4292.36 | 3.48 | 截止 × 1 |
| H / direct | download | 14.00 | 12800 | 914.29 | 1.00 | 397.87 | 1.08 | 截止 × 1 |
| H / direct | upload | 14.00 | 65408 | 4672.56 | 1.00 | 100.64 | 1.22 | 截止 × 1 |
| H / direct | four | 20.00 | 10048/9728/10240/10880 | 2044.96 | 1.00 | 218.36 | 1.12 | 截止 × 4 |
| H / udp2raw | download | 14.00 | 16832 | 1202.29 | 1.00 | 301.51 | 1.14 | 截止 × 1 |
| H / udp2raw | upload | 14.00 | 24576 | 1755.60 | 1.00 | 264.65 | 1.48 | 截止 × 1 |
| H / udp2raw | four | 20.00 | 6144/5824/6144/6144 | 1212.88 | 1.00 | 363.19 | 1.20 | 截止 × 2 |
| FIX / udp2raw | download | 9.54 | 1536 | 161.08 | 1.00 | 5263.04 | 1.69 | 截止 × 1 |
| FIX / udp2raw | upload | 9.40 | 1792 | 190.60 | 1.00 | 4184.87 | 4.12 | 截止 × 1 |
| FIX / udp2raw | four | 13.62 | 320/256/256/320 | 84.57 | 0.99 | 9523.67 | 7.17 | 截止 × 1 |
| FIX / mixed | download | 24.15 | 16384 | 678.50 | 1.00 | 1255.87 | 1.24 | — |
| FIX / mixed | upload | 12.26 | 8192 | 668.26 | 1.00 | 1198.68 | 2.17 | — |
| FIX / mixed | two | 13.57 | 8192/8192 | 1207.08 | 1.00 | 681.46 | 1.36 | — |

| 版本 / 链路 | 端 | 采样数 | RSS 峰值 MiB | 可用最低 MiB | 线程峰值 | FD 峰值 | 整机 RcvbufErrors 增量 | socket 丢包增量 | 最大 rb |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| OLD / direct | server | 81 | 228.09 | 178.46 | 31 | 36 | 161 | 161 | 425984 |
| OLD / direct | client | 82 | 461.43 | 3145.44 | 53 | 84 | 0 | 0 | 4194304 |
| BASE / direct | server | 79 | 244.83 | 140.54 | 32 | 38 | 970 | 970 | 425984 |
| BASE / direct | client | 83 | 445.40 | 3173.39 | 53 | 84 | 0 | 0 | 4194304 |
| FIX / direct | server | 80 | 253.03 | 135.54 | 33 | 38 | 1108 | 1108 | 425984 |
| FIX / direct | client | 83 | 451.20 | 3161.58 | 54 | 82 | 0 | 0 | 4194304 |
| H / direct | server | 51 | 44.64 | 336.68 | 9 | 13 | 0 | 0 | 16777216 |
| H / direct | client | 50 | 33.00 | 3589.69 | 11 | 12 | 0 | 0 | 16777216 |
| H / udp2raw | server | 50 | 35.38 | 343.69 | 8 | 13 | 47825 | 47825 | 16777216 |
| H / udp2raw | client | 49 | 41.53 | 3553.54 | 12 | 12 | 37268 | 37261 | 16777216 |
| FIX / udp2raw | server | 81 | 258.28 | 118.98 | 33 | 38 | 13969 | 13969 | 425984 |
| FIX / udp2raw | client | 82 | 447.96 | 3052.98 | 55 | 84 | 7020 | 7009 | 4194304 |
| FIX / mixed | server | 110 | 236.59 | 140.70 | 32 | 42 | 4992 | 4988 | 425984 |
| FIX / mixed | client | 112 | 489.38 | 3121.99 | 62 | 118 | 0 | 0 | 4194304 |

| B | 轮 | 零收 | 计划 | 发 | 收 | 重复 | 无效 | 迟到 | 乱序 | P50 ms | P95 ms | P99 ms |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 256 | 4 | 0 | 400 | 400 | 318 | 0 | 0 | 0 | 25 | 181.08 | 2333.74 | 2613.96 |
| 8192 | 4 | 1 | 80 | 80 | 35 | 0 | 0 | 0 | 5 | 458.57 | 2021.72 | 2134.61 |

| DNS | 请求 | 通过 | P50 ms | P95 ms | P99 ms |
| --- | --- | --- | --- | --- | --- |
| cold | 30 | 30 | 434.84 | 906.81 | 1248.72 |
| hot | 15 | 15 | 1.64 | 3.80 | 3.80 |
| coalesce | 48 | 48 | 198.79 | 218.97 | 219.49 |
| probe | 69 | 68 | 210.68 | 757.85 | 2035.35 |

| 混载 | 尝试 | 完整交付 | 完成 P95 ms |
| --- | --- | --- | --- |
| download | 4 | 4 | 12304.41 |
| upload | 4 | 4 | 4328.66 |
| two | 4 | 4 | 4043.41 |

### 15.4 结论与边界

**暂不推广。** 这批公网观察未达到性能及 UDP 可靠性要求。没有可信的无回归结论，也未达到接近 Hy2 的目标。未归因到某个优化提交，不做推测性回退。保留双端配套版本，不混用制品。

- **吞吐**。OLD、BASE、FIX 直连和 FIX 外置的服务就绪后只剩约 30、26、33、34 s，有效单项时长均低于计划的 80%。BASE 和 FIX 直连四流均未在截止前产出完整结果。直连 FIX 下载和上传分别为 BASE 的 156% 和 73%，分别为 OLD 的 125% 和 167%。相对 Hy2 直连为 10.4% 和 4.4%。外置下载、上传和四流分别为同载体 Hy2 的 13.4%、10.9% 和 7.0%。每方向最多一个短样本，跨时段冷启动与公网波动严重，比例只用于定位。不能用混载短流代替持续四流。
- **开销与丢包**。直连上传 FIX 的单位代理 CPU 是 BASE 的 1.38 倍，IP 字节倍率是 BASE 的 1.29 倍。OLD、BASE、FIX 服务端测试 socket 分别新增 161、970、1,108 次丢包，均位于 19900/udp。FIX 在上传期间样点见 648 次，其余 460 次位于已完成流记录的时间段外。该端口接收队列采样峰值达到缓冲上限。Hy2 直连未观测到 socket 丢包。外置场景的丢包包含载体本身，不能全部归给内部协议。服务端基于一秒左右间隔采样，无法区分入队突发、调度停顿、GC 或重传的先后。
- **混载**。有效负载预算约 74 s。256 B 四轮为 23、96、99、100，合计 318/400（79.50%）。8 KiB 四轮为 4、0、16、15，合计 35/80（43.75%）。当前窗口内存在大包整轮零收，未复现小包整轮零收。每个 socket 发送完最多再收 2 s，超窗包无法再区分延迟与丢失。12 次流操作完整交付。DNS 只计客户端返回校验，48 个同名并发结果不能直接证明线上 RPC 调用次数。日志扫描客户端有 56 行 TimeoutException，不能按行推断失败请求数，双端未见 OOM、LEAK 或内容校验损坏标记。
- **隔离与缺项**。单次调度窗口实际 600 s，最后负载组在 581.545 s 完成回收，585 s 进入排空槽。7 组均有两端退出记录。双端测试端口空闲，隔离目录已移除，生产进程身份和启动时间未变。未作生产切换、系统缓冲调整、故障注入或热重载。无独占 768 MiB 整机、固定丢包及时延、三轮交叉、JFR 或长稳结论。原始时间线和按类报告位于本机任务临时目录 rss-transport。诊断优先对齐上传时 19900/udp 队列、读批次、调度延迟和重传时序，再定位普通 UDP 首包及大包分片回程。

## 16. 2026-12-27 · RSS 上传回归分析和 Hy2 预热对照

### 16.1 为什么需要重测

§15 同时变动了版本和有效测量时长。原 BASE 和 FIX 上传从 278.99 降至 204.29 KiB/s（−26.8%），但两组只有 7.34 和 9.40 秒，均低于 14 秒目标的 80%。旧夹具按客户端在截止前读到的逐块回执计量，紧跟下载，没有单独预热和排空间隔。不能把这两个数相减当作代码影响。本节将 §15 的 FIX 原包作为优化前版本，旧 BASE 没有参加本轮。

- JDK 8 上先复现重复 ACK 触发 5 次多余快重传、超时重传后旧缺口再触发 1 次快重传、拥塞超时使共享发送目标从 738,000 升至 1,198,500 B/s，同批 8 次虚拟流写触发 8 次目标 TCP 刷新。这些缺陷早于本次对照，无法据此归因 §15 的版本差。
- 核心改动见 master `9fe657b8c`。KCP 只用新显式确认判定缺口，超时和快重传发出后清除旧证据。共享会话沿用拥塞时的速率计算，独立流和共享会话通过同一 SendBudget 限制降速。Native TCP 出口用 Netty 合并同批刷新，测试中 8 次变为 1 次。未更改协议、安全、缓冲、FEC 或默认参数。两端共用 [Transport Core](reference/net/transport.md) 和 [代理出口](reference/net/socks.md)。
- 测量工具见 master `6a6ffb968` 和 [比较模式说明](../tools/rss/README.md)。JDK 8、21 分别通过 12 类 71 项专项，跳过和失败均为 0。DeepSeek 独立验证 Java 31 项和 Python 11 项通过。JDK 21 打包成功，内嵌依赖差异为 0。未重复全套回归，§15 记录的缺项仍然保留。

### 16.2 固定计量口径

- 用户追加一个 600 秒窗口，仅测 rx-linux → vps247 直连。优化前 `418838a45` 205 秒、Hy2 v2.14.0 175 秒、优化后 `afcff07c1` 205 秒，末尾排空 15 秒。优化后 JAR 的 SHA-256 为 `66e9a1cb381deba4d43c8c477582fcba2eab41708f50b1f4a2b91dee66d2fc95`。其余包哈希和 JVM 参数同 §15。两端均核对文件散列。
- 每组进程就绪后使用同一连接预热和测量。上传预热 20 秒、计量 32 秒，下载预热 10 秒、计量 18 秒，四流下载各预热 10 秒、共同计量 20 秒。方向间隔 5 秒。上传看服务端，下载看客户端。接收端仅计窗口内完成序号和内容校验的 64 KiB 块，预热量和未完成块排除，不等逐块回执。四流 Jain 按每流有效字节计算。
- RSS 使用单一 WEAK 上游和本地 Shadowsocks 入口，Hy2 用本地 SOCKS5。比较覆盖完整代理路径，客户端入口封装、传输协议及进程资源有差别。服务端 CPU 用进程累计时间在窗口边界插值，IP 倍率用客户端捕获的测试端口双向 IPv4 字节除以有效字节，包含协议开销、冗余和尾流。socket 丢包按最近的首尾样点对同一 inode 差分，约一秒粒度，不等同于应用丢包率。

### 16.3 窗口实测

| 版本 | 方向 | 各流有效 KiB | 合计 KiB/s | Jain | 服务端核数 | 服务端 CPU s/GiB | IP 倍率 | 测试端口丢包 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 优化前 | 上传 | 27584 | 862.0 | 1.0000 | 0.81 | 981.3 | 2.836 | 23592 |
| 优化前 | 下载 | 34944 | 1941.3 | 1.0000 | 0.81 | 437.9 | 1.249 | 0 |
| 优化前 | 四流下载 | 21888/19648/18624/19904 | 4003.2 | 0.9965 | 0.82 | 213.8 | 1.232 | 0 |
| Hy2 | 上传 | 167040 | 5220.0 | 1.0000 | 0.51 | 102.4 | 1.289 | 0 |
| Hy2 | 下载 | 122816 | 6823.1 | 1.0000 | 0.48 | 73.4 | 1.080 | 0 |
| Hy2 | 四流下载 | 48512/48640/47296/48192 | 9632.0 | 0.9999 | 0.52 | 56.8 | 1.101 | 0 |
| 优化后 | 上传 | 35392 | 1106.0 | 1.0000 | 0.77 | 727.6 | 2.868 | 21548 |
| 优化后 | 下载 | 40064 | 2225.8 | 1.0000 | 0.82 | 384.2 | 1.226 | 0 |
| 优化后 | 四流下载 | 17024/16768/17664/15680 | 3356.8 | 0.9982 | 0.79 | 248.0 | 1.214 | 0 |

18 条流都有预热字节和完整接收端终态，9 个方向窗口都跑满，无内容校验错误、提前断流或发送端失败记录。单流 Jain 恒为 1。四流为总吞吐。服务端测试端口为 RSS 19900/udp、Hy2 18445/udp，表内只计该 socket 的丢包。

- **上传与线开销**。优化后吞吐 +28.3%，CPU s/GiB −25.9%，IP 倍率 +1.1%。相对 Hy2，3171.5 / 6727.5 KiB/s 的双向 IP 速率乘以 1.289 / 2.868 的交付效率，得到 21.2% 的有效吞吐。处理每 GiB 的服务端 CPU 时间为 Hy2 的 7.10 倍。IP 计数没有区分 ACK、FEC、重传和业务，不能把所有差额算成重传。
- **接收端**。vps247 是共享 1 vCPU 主机，实际内存约 961 MiB。读到 rmem_max 为 212,992 B。RSS 的 `RssUdpFirstHub` 请求 2 MiB，实际 socket 的 rb 为 425,984 B，Hy2 实测 16 MiB。优化前、Hy2、优化后在上传正式窗口分别有 9/31、0/31、4/32 个采样点的队列占用达到 90%。每交付 1 MiB 的 socket 丢包由 875.8 降至 623.5，下降 28.8%。相同窗口根 cgroup 平均使用 0.995、0.874、0.962 核，含同机任务，未见 CPU 限流。观测支持接收端来不及持续排空的判断，尚无法分离突发、调度、GC 和编解码各自的影响。
- **时间波动**。正式上传前后半段的 KiB/s 为优化前 588 → 1136、Hy2 5180 → 5260、优化后 888 → 1324。两版 RSS 的预热期均值分别为 499.2、326.4 KiB/s，优化后在预热期较慢。测量时预热已经剔除，持续爬升依然存在。单轮串行对照不能推断稳定增益，也不能分摊三个改动的贡献。
- **下载与四流回归**。单流 +14.7%，四流 −16.1%。四流按连续 4 秒切片，优化前为 3904/3184/4432/4208/4288 KiB/s，优化后为 3056/2752/3664/3296/4016 KiB/s。双方测试 UDP socket 在四流正式窗口均未见丢包。Jain 仍在 0.99 以上，IP 倍率下降 1.5%，但双向 IP 速率下降 17.4%，CPU s/GiB 上升 16.0%。根 cgroup 占用 0.983 → 0.955 核，代理占用 0.816 → 0.794 核。需定位同一 CPU 时间内为什么四流发送量下降。首查共享预算、排队与重传时序，不能将该方向的差距归给上传 socket 丢包或单流饥饿。
- **回放边界**。`Z5WeakPerfAndDynamicDeadlineTest.t08` 验证一条共享会话内四流各 256 KiB 回显、内容及有界公平性，不覆盖公网持续吞吐。对比两次 `R4PacingAndBdpWindowTest` 固定随机种子回放，400 ms RTT、10% 丢包下 6 MiB 动态窗口从 1053.0 降至 1031.7 KiB/s，快重传计数 886 → 965。400 ms RTT、25% 丢包的 512 KiB 传输从 143.6 升到 166.0 KiB/s。消除特定重复触发不能保证每条轨迹的重传总量都下降。

### 16.4 判定与清理

- **未通过性能验收**。四流吞吐为优化前的 83.9%，低于 95%，单位 CPU 高于 105% 上限。相对 Hy2 的上传、下载、四流分别为 21.2%、32.6%、34.9%。优先在本地固定 RTT、丢包与四条持续流，分别隔离 KCP 确认处理和共享限速路径，同步记录有效 ACK、RTO、快重传、预算、排队时间与 EventLoop 执行成本。缺少上述证据时保留当前默认配置。此次没有新增普通 UDP、混载、DNS、外置载体或独占 768 MiB 的验收结论。
- **隔离**。一次检查因短命进程的 /proc 条目消失，在计时前中止，0 ms、无样本、无子进程。修正临时扫描器后，唯一有负载窗口 `rxperf-2712-2339-b` 跑完 600 秒。最后一组在 563.130 秒退出，585 秒进入排空。客户端日志扫描有 28 行 TimeoutException，未按请求归因。双端未发现 OOM、LEAK 或 CORRUPT 标记。测试进程已退出，端口空闲，目录删除并核验，生产进程身份与启动时间未变。没有调内核或生产配置，没有推送或部署。原始时间线、包、测试日志在本机临时目录 `rss-upload`。

## 17. 2026-12-28 · 四流下载回归与 UDP 接收缓冲

**结论**。公网候选包 `2b3c28cff` 未通过四流防回归。后续从本地高负载复现中找到独立的 TCP 背压问题，修复包 `5d8042944` 仅完成本地验证。下文 §17.1–17.6 的“本轮”均指公网候选包，§17.7 单列背压修复，不能用本地数字替代公网验收。

### 17.1 复现与改动

本轮针对 §16 的四流下降单独复测。先在 JDK 8 复现三种重复工作，再改动底层。三种现象的修复各有测试，不能据此反推上一轮公网差距由哪一项造成。

- 一次快重传受阻，随后 8 个重复 ACK 令数据发送门总共被调用 9 次。重传已成功而首个未发送段被拦截时，旧的快重传标志还会保留。`22cd662f` 让 `KcpEngine.inputWire` 只在确认有进展时触发数据刷新，`KcpCore.flush` 到达首个未发送段时提交已发前缀的扫描结果。相同用例只有 1 次尝试，定时器恢复时完成一次快重传，控制 ACK、原 28 段 RTO 和真正的受阻重传仍有效。
- 同批 8 条目标 TCP 读取曾触发虚拟流 8 次刷新和 8 次同步 drain。`fd2c4590` 在 Native TCP 两端各使用 Netty 的刷新合并器，测试降至各 1 次，覆盖尾包、高水位、半关闭及关闭。此计数是虚拟通道刷新，不能当作 KCP 内部所有 flush 的次数。
- `6608064d` 将 6 处传输 UDP bootstrap 合并到 [Sockets](reference/net/core.md) 并沿用普通 UDP 的收发缓冲常量，未更改协议、速率、缓冲默认值和权限。生产代码共 8 个文件，新增 36 行，删除 55 行。其余契约见 [Transport Core](reference/net/transport.md) 和 [Native TCP 转发](reference/net/socks.md)。
- `41e92c81` 增加 [four 调度](../tools/rss/README.md)。JDK 8、21 各 17 类 131 项专项通过，失败、错误、跳过均为 0。Python 离线 12 项通过。独立 QA 使用实际 Maven 汇总核对 Java 36 项和 Python 12 项，最终 PASS。前两次两条命令都成功，验证器未提取 Java 测试数而返回 INCONCLUSIVE。未重跑全套。

### 17.2 本地四流对照

使用 `NativeDatagramFixture` 建立四条真实 TCP 下行，共用一个 WEAK 会话。接收端逐块比对固定种子载荷，逐秒核对会话仍走 UDP。服务端入站反馈批次延迟 160 ms，出站超过 1000 字节的 UDP 每 100 个丢 1 个。丢包依据包序，随两版的分包与重传变化，无法固定到同一应用偏移。服务端事件循环 CPU 仅计会话线程。

首批 Windows 和 Linux 本地回放中，独立测试入口漏传模块开放参数，后台 TraceHandler 初始化报错，整批作废。以下为补齐与实机一致的 JDK 模块参数后串行重跑的结果。检查程序退出状态、全部流交付、校验、结果行及异常日志。公网适配器本身已带相应参数。

#### 单进程回环

用上轮和本轮实际 JAR 内的业务类及依赖，断网 Linux 容器固定同一逻辑核，内存上限 640 MiB，Temurin 21、G1、1 个 reactor，堆 48–160 MiB、堆外上限 192 MiB。两端和负载源同进程，预热 10 秒、测 20 秒，第二次交换执行顺序。下表发送倍率只计服务端调度器字节，和公网双向 IP 倍率口径不同。

| 顺序 | KiB/s | 事件循环 CPU ms/MiB | 发送倍率 | 快重传段/MiB | 超时重传段/MiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| 上轮 → 本轮 | 11638 → 16760 | 39.81 → 32.50 | 1.242 → 1.164 | 33.6 → 3.4 | 74.0 → 1.0 |
| 本轮 → 上轮 | 16749 → 10615 | 31.51 → 41.41 | 1.157 → 1.251 | 2.8 → 44.8 | 0.1 → 61.7 |

两次本轮较上轮分别提高 44.0% 和 57.8%。单独将本轮测试进程的分层编译上限从 4 降为 1，降至 5649 KiB/s，事件循环 CPU 增至 172.50 ms/MiB。保留默认编译配置。

#### 分进程回环

同机两个隔离容器共用无外网的回环网络，各固定 1 个逻辑核。双端按公网各自的堆和堆外上限启动 JDK 21，独立运行 WEAK 会话，不启动 RSS Launcher、SS 与管理 HTTP 服务。测试类仅将 `NativeDatagramFixture` 的服务端引用替换为回环端口，沿用其 8 MiB 客户端恢复预算。预热 12 秒、计量 60 秒。每秒核对会话、应用字节和以下底层计数。

- `KcpCore.txDataBytes` 包括重传。首传按其增量减去 `txFastRetransmitBytes` 与 `txRetransmitBytes` 两项增量计算。比例均以同窗交付字节为分母，受首尾在途量影响。
- `FecStats.parityBytes` 只计校验字节。`UdpPacingScheduler.sentWireBytes` 为调度器发出的总量，不能再加一次上述计数。服务端 CPU 时间来自进程，直接内存由 BufferPoolMXBean 逐秒采样。
- 首次对照出现目标 TCP 重置。补充日志后，上轮与本轮均发现直接内存已分配 99028993 B，申请 2 MiB 时超过 96 MiB 上限。这两组作废。模拟延迟时直接保留小包可能连带持有整块 Epoll 接收缓冲，后续仅暂存报文内容并立即释放原包。去掉独立测试入口不用的 HTTP 监听端口参数以消除初始化告警。未调高内存限制。两项均仅涉及临时回放程序。

### 17.3 缓冲差异的实机验证

在 vps247 上核对了用于压测的 Hy2 二进制 SHA-256 和内嵌模块版本，与 [Hysteria v2.14.0 的依赖](https://raw.githubusercontent.com/apernet/hysteria/app/v2.14.0/core/go.mod)一致。该版本 quic-go [目标请求为 8 MiB](https://raw.githubusercontent.com/apernet/quic-go/2895f039137a/sys_conn_buffers_nonopenbsd.go)，[读回不足时重试](https://raw.githubusercontent.com/apernet/quic-go/2895f039137a/sys_conn_buffers.go)，Linux 上通过 [SO_RCVBUFFORCE](https://raw.githubusercontent.com/apernet/quic-go/2895f039137a/sys_conn_helper_linux.go) 设置。普通选项会受 rmem_max 限制，强制选项需 CAP_NET_ADMIN，内核将数值加倍以计入管理开销。见 [Linux socket(7)](https://man7.org/linux/man-pages/man7/socket.7.html) 和 [内核实现](https://raw.githubusercontent.com/torvalds/linux/master/net/core/sock.c)。

| 未绑定临时 UDP socket | 普通请求 2 MiB | 普通请求 8 MiB | 强制请求 8 MiB |
| --- | ---: | ---: | ---: |
| 本地隔离 Linux，Netty Epoll，无 CAP_NET_ADMIN | 416 KiB | 416 KiB | EPERM，保留 416 KiB |
| vps247 测试账户，Python 系统调用和 RSS 包内 Netty Epoll 两次独立核对 | 416 KiB | 416 KiB | 16 MiB |

vps247 的 rmem_max 为 212992 B，RSS 的 `min(2097152,212992) × 2 = 425984` B。具备该能力时强制请求 `8388608 × 2 = 16777216` B。这里的 rb 是 socket 记账上限，和已经占用的 r、Netty 读批大小及 QUIC 应用流控窗口不同。测试 socket 用完即关闭。上述证据吻合 Hy2 的设置路径，未跟踪 Hy2 的系统调用。仅放大 RSS 普通请求无效。未给服务增加权限、未调 sysctl、未把强制选项放入默认路径。任何扩大接收缓冲的试验都应先按监听 socket 数量评估整机预算，避免把单共享监听口的设置应用到每个客户端和 UDP 出口。

### 17.4 rx-linux 与 vps247 的四流对照

运行标识 `rxperf-2812-0022`。用户单独批准的 600 秒仅用于四流下载和缓冲核查。按 §16 的直连路径和 JVM 参数，依次为回退前 `418838a45` 165 秒、上轮 `afcff07c1` 165 秒、本轮 `2b3c28cff` 165 秒、Hy2 v2.14.0 90 秒，排空 15 秒。候选 JAR 的 SHA-256 为 `a6307b80fc0e970c5053f243977e8a6937701243c62b910ce9d6c391b527b9aa`。两端逐个制品核对散列，与上轮内嵌依赖相同。四连接同时开启，预热 12 秒，连续计量 60 秒。仅计客户端在窗内验收的有序完整 64 KiB 块。三段均来自同一连续窗口。

| 版本 | 各流有效 KiB | 总 KiB/s | Jain | 服务端核数 | CPU s/GiB | IP 倍率 | 前 / 中 / 后 20 秒 KiB/s |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| 回退前 | 15488/18624/17536/16448 | 1134.9 | 0.9953 | 0.730 | 674.3 | 1.810 | 412.8 / 1369.6 / 1622.4 |
| 上轮 | 14080/15104/17472/17920 | 1076.3 | 0.9903 | 0.705 | 686.4 | 1.542 | 451.2 / 1219.2 / 1558.4 |
| 本轮 | 14976/14272/13504/14656 | 956.8 | 0.9985 | 0.703 | 770.2 | 1.740 | 403.2 / 1193.6 / 1273.6 |
| Hy2 | 142592/145024/145600/145216 | 9640.5 | 0.9999 | 0.492 | 53.5 | 1.085 | 9478.4 / 9436.8 / 10006.4 |

16 条流都收到预热数据并完成 60 秒校验，未记录内容错误、发送端失败或提前结束。服务端代理核数与 CPU s/GiB 都只计测试代理。IP 倍率为客户端测试端口双向 IPv4 字节除以正式窗口内交付的有效字节，边界按采样点线性插值。测试端口的 TCP 字节约为 4411、4424、3001、0，包含控制流，无法由此断言完全没有过切换。

### 17.5 四流差距出现在哪一段

| 时间 | 上轮 → 本轮有效 KiB/s | 双向 IP KiB/s | IP 倍率 | 服务端代理核数 |
| --- | ---: | ---: | ---: | ---: |
| 0–20 s | 451.2 → 403.2 | 545.6 → 536.3 | 1.209 → 1.330 | 0.734 → 0.737 |
| 20–40 s | 1219.2 → 1193.6 | 1602.1 → 1785.8 | 1.314 → 1.496 | 0.667 → 0.701 |
| 40–60 s | 1558.4 → 1273.6 | 2829.9 → 2672.8 | 1.816 → 2.099 | 0.713 → 0.671 |
| 0–60 s | 1076.3 → 956.8 | 1659.2 → 1664.9 | 1.542 → 1.740 | 0.705 → 0.703 |

- **差额分解**。有效速率等于双向 IP 速率除以 IP 倍率。对上轮，IP 速率 +0.35%，IP 倍率 +12.9%，有效吞吐 −11.1%。60 秒少交付 7168 KiB，其中 5696 KiB（79.5%）发生在最后 20 秒。该段 IP 速率 −5.6%，倍率 +15.6%，两者同时恶化。该段上轮有 6 秒至少一流没有完成 64 KiB 块，本轮为 4 秒，两组每秒均有交付。未见持续饿死。IP 总量无法分开重传、FEC、ACK、封装和窗口末尾尚未交付的在途字节。
- **与 Hy2 的差距**。本轮双向 IP 速率只有 Hy2 的 15.9%（1664.9 / 10461.9），每 IP 字节的有效交付量为 Hy2 的 62.4%（1.085 / 1.740）。两者相乘得到 9.92% 的应用吞吐。即使本轮倍率降到 Hy2 的水平，固定现有 IP 速率也只能交付约 1534 KiB/s。两端的传输处理速率仍需单独定位。
- **启动与 CPU**。依表顺序，12 秒预热期均值约为 181、261、64、8027 KiB/s。RSS 从第一段到末段仍明显爬升。§16 四流前已经上传、单流下载，不能跨轮直接比较绝对值。共享 1 vCPU 主机根 cgroup 占用 0.971、0.983、0.968、0.744 核。三组 Java 进程中按线程名含 Compiler 汇总的 CPU 增量约 21.25、20.87、21.40 秒，约为各代理 CPU 的一半。此值可能受线程退出影响，能说明编译竞争，无法解释两版之间全部差额。未将同机开销归给代理。
- **两端 socket**。按进程、端口与 inode 核对。服务端测试监听口正式窗口丢包增量 83、0、0、0，采样峰值 r/rb 约 47%、34%、23%、2%，三个 RSS 版本 rb、tb 均为 416 KiB，Hy2 均为 16 MiB。客户端测试 socket 丢包增量全为 0。上轮与本轮均无接收队列溢出的直接证据。§16 上传发生的服务端丢包与本次四流下行分开处理。
- **资源边界**。服务端进程常驻内存峰值依次 250.5、253.0、264.5、43.9 MiB，客户端为 449.7、447.8、445.1、51.1 MiB。服务端整机可用内存最低 144.3、98.4、98.4、299.5 MiB。实机约 961 MiB，不能据此认定满足 768 MiB 整机约束。

### 17.6 判定和清理

- **性能未通过**。相对回退前、上轮，四流分别下降 15.7%、11.1%，单位 CPU 分别增加 14.2%、12.2%，IP 倍率分别变化 −3.9%、+12.9%。相对 Hy2，单位 CPU 为 14.4 倍，IP 倍率为 1.604 倍。四流公平性通过。单轮串行且未达到稳态，无法归因到某一项改动。按 [T08](plan/20261227-rss-transport-performance-and-udp-reliability-plan.md) 停止推广，保留本地提交、失败制品和诊断，未推送、未部署。未重测单流、上传、混载或普通 UDP。
- 分进程定位见 §17.7。当前的本地加速和公网减速不能支持任意单项回退或改默认值。
- **一次性预算结束**。最后一组在 571.460 秒退出，585 秒进入排空，600 秒截止。客户端日志中含 TimeoutException 的行数为 56，其中 ConnectTimeoutException 28 行，另有 deadline exceeded 2 行。未按槽位和请求归因，不能换算成失败请求数。两端未发现 OOM、LEAK、CORRUPT 标记。测试进程退出、测试端口空闲、临时目录删除均已核验，生产进程身份及启动时间未变。本机任务临时目录 `rss-four` 保留三个 JAR、`Four.java`、本地对照日志和 `rxperf-2812-0022` 下的原始时间线与清理记录。

### 17.7 公网窗口结束后定位到的 TCP 背压问题

在本地将模拟反馈改为只保留报文内容后，§17.2 分进程回放中上轮与本轮仍分别在约 28 秒、25 秒出现服务端直接内存耗尽。上轮客户端 8 MiB 恢复预算有预留失败，本轮没有。延时队列持有批读缓冲和客户端预留失败都不足以解释这次重置。公网窗口未出现同样的 OOM。

继续追踪 `SocksProxyServer.getNativeSessionPool`。默认 `MultiplexSessionPool()` 和服务端 `RssNativeHub` 均使用进程级 `RecoveryMemoryBudget.GLOBAL`，默认 32 MiB。把临时测试夹具的客户端预算换成这个既有实例。两端为独立 JVM，服务端堆 48–112 MiB、直接内存上限 96 MiB，其他条件保持分进程设置，增加每条流的 Netty 待写量和实际暂停状态采样。

- **触发链**。`SocksTcpBackendRelayHandler` 将目标 TCP 的读取写入 `MultiplexStreamChannel`。通道的 128/256 KiB 低高水位控制可写性。待写字节在 `ChannelOutboundBuffer` 内等待 `doWrite` 消费，到 `KcpEngine.writeInternal` 才申请恢复预算。高水位只发不可写通知，应用继续写仍然能排队。
- **复现**。公网候选包 `2b3c28cff` 第 20 秒前后再次 OOM。一次采样的四流待写合计 44.88 MiB，单流 29.23 MiB，同刻服务端恢复预算仅用 25.05 MiB，Netty 实际占用的直接内存约 75 MiB，JVM 已分配约 94.38 MiB。两次采样见通道不可写而来源尚未因背压暂停。客户端整个过程未发生恢复预留失败。上述内存指标相互有重叠。
- **最小修复**。`TcpBackpressureHandlerTest.repeatedHighWatermarkPausesImmediatelyAndPreservesOtherReasons` 令可写性按 false → true → false 切换。旧版第二次不可写时来源仍在读取，可能等满 50 ms 的冷却期。`af1bf0feb` 在[共享 TCP 背压处理器](reference/net/core.md)中让两种状态变化都取消待执行复查并立即生效，保留同状态重复通知的合并处理。两个安装入口共用默认回调。未调整水位、内存上限、协议或拥塞控制。

修复后 rss-21 `5d8042944` 的 JAR SHA-256 为 `28438bc168ce574aec74b36a87f4b671ded84b58a243d12f66cc356046a32b5f`。与 `2b3c28cff` 比较，96 个内嵌依赖的SHA-256 一致，1395 个 org.rx 业务类里只有 `TcpBackpressureHandler.class` 改变。为隔离背压修复，也在两个历史版本的本地回放类路径最前面加载这同一个类，原 JAR 不变。三版原有该类的 SHA-256 完全相同。表中的两个历史对照都只用于本地分析，不构成可部署制品。以接收端实际经过的单调时钟间隔计速。

| 仅本地分进程，按执行顺序 | 有效 KiB/s | 三段 KiB/s | Jain | 进程 CPU s/GiB | 发送倍率 | 快重传 / 超时重传 / FEC 校验字节占交付比 |
| --- | ---: | --- | ---: | ---: | ---: | --- |
| 修复后 | 22723.5 | 21379 / 23351 / 23441 | 0.9993 | 30.17 | 1.378 | 4.52% / 14.66% / 10.73% |
| 上轮 + 同一背压修复 | 20116.8 | 19384 / 20148 / 20818 | 0.9995 | 39.29 | 1.484 | 27.26% / 6.38% / 11.03% |
| 回退前 + 同一背压修复 | 20126.5 | 18569 / 20405 / 21406 | 1.0000 | 39.75 | 1.509 | 31.91% / 4.55% / 10.72% |

- 新包四条流均跑满，连续 72 次采样中服务端待写峰值合计 0.250 MiB，单流 0.063 MiB，JVM 直接内存峰值 34.44 MiB，Netty pinned 峰值 29.84 MiB。服务端恢复预算峰值 24.75 MiB，两端恢复预算均无预留拒绝。峰值来自抽样，无法证明瞬时硬上限。交付完成且未发生 OOM、断流、校验失败。结合红绿测试和仅一个业务类变化，可确认修复了这条本地重复背压导致的大量待写积压。
- 统一背压后，相对回退前吞吐 +12.9%，单位 CPU −24.1%，调度器发送倍率 −8.7%。相对上轮吞吐 +13.0%，单位 CPU −23.2%，调度器发送倍率 −7.2%。快重传占交付比显著降低，超时重传占比从 6.38% 升到 14.66%，合计从 33.64% 降到 19.18%。末段仍有 18.01% 的超时重传。当前回放仅模拟反馈延时与周期丢包，没有公网带宽、突发和丢包轨迹，不能用来判断公网是否发生相同问题。

**独立 QA**。背压修复后的首次验证两条命令退出码均为 0，审核器给出 INCONCLUSIVE。随后增加 Maven 每类计数断言，修正一次审核器拒收的超长测试标签。两次重试均核实 Java 48 项、Python 12 项通过，DeepSeek 在命令结束后的审核阶段两次超时。最终独立 QA 为 INCONCLUSIVE，早期 36 项 Java 的 PASS 只覆盖背压修复之前的版本。未跑全套。

**交付边界**。新增背压修复后，JDK 8、21 各 10 类 69 项追加专项通过，无失败、错误、跳过或泄漏标记。部分与此前 131 项重叠，不能相加。JDK 21 打包通过。以 §16 后的 master `dc97b30ad` 为起点，累计改动生产代码 9 个文件，新增 47 行、删除 73 行。未引入依赖。公网窗口早于此修复，不能据此认定 §17.4 的下降已解决，继续停止推广。下次实机优先对齐三组应用交付、Netty 待写字节、ACK 返回间隔、快重传与超时重传、直接内存及编译负载。

## 18. 2026-12-28 · 四流复测、ACK 排队与 Linux 接收上限

### 18.1 本轮公网结果

`rxperf-2812-0944` 沿用 rx-linux → vps247 的隔离环境。600 秒预算内按修复前、Hy2、修复后顺序运行，未加时。四路 TCP 从同一目标下载，RSS 走单个 WEAK UDP 会话。服务端 1 vCPU，堆 48–112 MiB，直接内存上限 96 MiB，1 个 reactor。两版 RSS 只改了 `TcpBackpressureHandler` 业务类，依赖一致。两版 RSS 每轮的 4 条流均收到有效预热数据并通过计量校验。服务端另以每秒一次的只读探针在所属 EventLoop 采集计数，未增强字节码。

| 公网样本 | 预热 + 计量（秒） | 合计 KiB/s | 各流交付 KiB | Jain | 服务端 CPU s/GiB | 双向 IP 倍率 |
|---|---:|---:|---|---:|---:|---:|
| 背压修复前 `2b3c28cff` | 36 + 80 | 4204.8 | 83712 / 85568 / 86336 / 80768 | 0.9993 | 194.36 | 1.629 |
| 当时最新包 `5d8042944` | 36 + 80 | 3275.2 | 64512 / 61888 / 68096 / 67520 | 0.9986 | 244.72 | 1.603 |
| Hy2，同一时段内补取的短样本 | 6 + 6 | 10933.3 | 16000 / 16896 / 17152 / 15552 | 0.9984 | — | — |

Hy2 首次启动时两个代理就绪，目标服务尚未监听。四路均被拒绝并收到 EOF。原始汇总中 H 的零值属于失败样本。原分配时段内另行确认目标已监听，沿用四路校验程序取到 6 秒数据。独立短样本未对齐进程、抓包与接收端时钟，未计算 CPU、IP 倍率或达标比例。后续应分别检查服务进程和目标进程的监听状态，再放行负载。不能按代理 PID 判断目标就绪。

**下降集中在前段**。每 20 秒的交付速率分别为 3360.0 / 4604.8 / 4262.4 / 4592.0 和 1676.8 / 3078.4 / 3244.8 / 5100.8 KiB/s。前 40 秒少交付 64192 KiB，占全程净差额 74368 KiB 的 86.3%。首 20 秒，四流平均 SRTT 的采样中位数从 290 升至 484 ms，四流合计 cwnd 中位数从 1902 降到 760 段，发送速率预算从 11455 降到 4507 KiB/s。KCP 待发队列仍有约 11 MiB，源端有数据可发。末 20 秒新包反超 11.1%。单次顺序对照不足以把变化归因到背压修复。

| 正式窗口 | IP KiB/s | 快重传 / 超时重传 / FEC 字节占首发 | 超时重传段/s | 服务端进程 / 根 cgroup 平均核数 | 直接内存采样峰值 MiB | 待写峰值 MiB |
|---|---:|---|---:|---|---:|---:|
| 修复前 | 6848.1 | 17.40% / 29.93% / 12.15% | 1156 | 0.779 / 0.964 | 40.25 | 0.376 |
| 当时最新包 | 5249.6 | 18.00% / 26.89% / 18.94% | 793 | 0.764 / 0.943 | 34.25 | 0.250 |

- 两组各有 80 个同一 UDP 代次、四流活跃的正式样本，计数器首末差约 79 秒。首发 = KCP 数据字节 − 快重传 − 超时重传。新包两次观测超时均在预热期。两端测试 socket 的正式窗口丢包增量均为 0，服务端 `UdpRcvbufErrors` 增量也为 0，接收队列占上限峰值 11.8% / 38.6%。服务端两轮均为 416 KiB。
- IP 速率下降 23.3%，IP 倍率改善 1.6%，有效吞吐下降 22.1%，单位 CPU 增加 25.9%。服务端编译线程约用 18.27 / 17.36 CPU 秒，首 20 秒就用掉 7.75 / 8.29 秒。单核资源紧张，根 cgroup 包括同机其他任务。正式窗口未看到待写无限积压、恢复预算拒绝或 OOM。未采集公网接收端逐 ACK 时序，无法将公网降速定性为下述任一单因。
- 两端均确认实验进程结束、端口释放、临时目录移除和原服务身份不变。未调整生产 JVM 或重启服务。公网两个 JAR 的 SHA-256 分别为 `a6307b80fc0e970c5053f243977e8a6937701243c62b910ce9d6c391b527b9aa` 和 `28438bc168ce574aec74b36a87f4b671ded84b58a243d12f66cc356046a32b5f`。

### 18.2 为什么 §17.7 的超时重传占比上升

§17.7 的两组都有背压修复，比较的是两版传输实现。本轮公网比较的是同一传输实现在背压修复前后的表现。还要区分分母，本节和 §17.7 均按**应用交付字节**计，§18.1 按 KCP 首发字节计。

本地复用四路 TCP 与单个 WEAK UDP 会话，在共享回环、无外网的两个 Linux 容器中运行，两端各限 1 核，服务端直接内存上限 96 MiB。向反馈路径注入 160 ms 延迟，每 100 个超过 1000 B 的正向报文丢 1 个。预热 12 秒，计量 60 秒。诊断只用临时计数器，检查 ACK 回显时间戳、超时发出时的快速重传证据、控制队列长度和队首等待时间。包内无诊断探针。

| 单次回放 | KiB/s | CPU s/GiB | 调度器字节 / 交付 | 快重传 | 超时重传 | 超时段数 | 控制队列包数 P50 / P99 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 同一背压修复，只换回旧 KcpCore 和 KcpEngine | 20391.0 | 37.31 | 1.4495 | 25.07% | 5.29% | 59113 | 242 / 256 |
| §18.1 当时最新包 | 22270.9 | 31.64 | 1.3555 | 4.60% | 12.89% | 157253 | 249 / 256 |
| 仅限制 ACK 副本 | 23922.1 | 29.66 | 1.1789 | 0.41% | 0.11% | 1475 | 0 / 2 |
| 再统一交付速率采样 | 24298.1 | 27.12 | 1.1725 | 0.105% | 0.00030% | 4 | 0 / 1 |

1. **重传触发条件变化**。旧实现受阻时可由重复 ACK 再次驱动发送。修复后只有确认进展才触发数据刷新，KCP 对已过期段优先计为超时。单换 KCP 后，快重传与超时的合计从 30.37% 降至 17.49%，超时占比却升高。在 12.89% 这一组，按字节计，触发超时的段中 91.86% 尚无快速重传证据，4.31% 证据不足，3.83% 已达阈值。单改判定顺序只能影响最后一类。
2. **反馈排队**。该组控制通道已用 999 KiB/s，上限 1024 KiB/s。每秒约 23796 条 ACK。若每 16 条合包，含外层 42 B，每包 426 B，全部复制需约 1237 KiB/s。60 次采样中 49 次排队，队首等待中位 66 ms，叠加 160 ms 延迟，已接近或超过该组实际超时重传时平均段龄 219 ms。已重传且获得显式 ACK 的字节中，98.52% 回显更早发送的时间戳。这表明先前的数据已到达或被 FEC 恢复，不能将这些重传全部判作真实丢包。
3. **修复**。`a197bd74d` 在现有 `SendBudget` 和 `UdpPacingScheduler` 中按完整封装字节校验副本额度。原件保留借用和排队，副本只有在原件受理、UDP 可写、控制队列为空且额度足够时才发。提交时复核，条件失效则释放。修复前差 1 B 时仍会多发 66 B，现已覆盖。未增加控制速率、超时常量、队列或协议字段。
4. **冷启动误判**。旧 KCP 加副本限制的交叉回放在第 11 秒出现另一种下降，控制额度掉到 64 KiB/s，队列中位 256 包，超时占比 32.12%。共享和独立控制器把两个 10 B 反向交付确认当成首个带宽样本，因为空模型峰值为 0。排队信号出现后，假时钟测试中 4 MiB/s 的速率分别跌到 256 和 64 KiB/s。共享控制额度随发送速率降至四分之一，原始 ACK 也开始积压。`734994c72` 把两个控制器的重复采样逻辑和 8 槽峰值集中到 `DeliveryRateWindow`。首个采样窗口须至少交付 4 MSS，已有模型仍可用更高的受限样本更新。

**单独验证冷启动**。在当前 KCP 和相同副本策略下，把回放第 4 至 9.3 秒的反馈延迟由 160 ms 渐增至 280 ms 再回落。预热 12 秒后计量 20 秒。修复前第 5 秒控制额度从 1024 降到 64 KiB/s，第 32 秒 SRTT 已回到 162 ms，额度仍为 64 KiB/s，队列仍有 256 包。修复后控制额度保持 1024 KiB/s，正式窗口 20 次采样队列均为空。吞吐 18469.8 → 21892.4 KiB/s，超时段 107243 → 145，占交付 31.81% → 0.036%，单位 CPU 38.35 → 32.30 s/GiB。对照只覆盖所述延迟和周期丢包，未模拟公网带宽、双向随机丢包和同机其他任务。

### 18.3 Linux 接收上限与启动检查

公网四流结束后，在 vps247 回环用 4 个发送端交替向同一个测试 socket 发 1200 B 报文。用普通 `SO_RCVBUF` 请求现有的 2 MiB，每次请求后立即还原主机上限，再发包。整批发完才读取，逐批核对收到的包数与该 socket 的丢包计数。下表为各批丢包数。

| rmem_max（B） | 读回 rb | 64 包 | 256 包 | 512 包 | 1024 包 |
|---:|---:|---:|---:|---:|---:|
| 212992 | 416 KiB | 0 | 71 | 327 | 839 |
| 524288 | 1 MiB | 0 | 0 | 56 | 568 |
| 1048576 | 2 MiB | 0 | 0 | 0 | 113 |
| 2097152 | 4 MiB | 0 | 0 | 0 | 0 |
| 恢复 212992 | 416 KiB | 0 | 71 | 327 | 839 |

- 在这些档位中，2 MiB 是能接住最大突发的最低上限。只证明了突发容纳能力。§16 的上传有接收溢出证据，本次四流下行未复现该瓶颈。没有证据支持提高发送缓冲、默认分配量或将所有 UDP socket 设到 Hy2 的 16 MiB。
- `968700243` 和 `d0e67bdf8` 在 Linux `RssLauncher` 每次合法启动时、分发到客户端或服务端前检查一次。目标取自 `Sockets.UDP_SOCKET_BUF_BYTES`。两台实机的 dash 使用 `read` 读取该 sysctl 时仅返回首位数字并失败，最终脚本统一用固定的 `/bin/cat` 完整读取和写后复核。只提高不足的 `net.core.rmem_max`。无权限、文件缺失、只读、超时或读回异常均记录并继续启动。没有提权或改写持久配置。
- 从最终 JAR 提取脚本，在每台机器连续执行两次。rx-linux 保持 67108864，vps247 的 212992 提至 2097152，两端新 socket 均读回 4194304 B。实机验证工具随后还原原值并通过 SSH 复查两端收发上限。正式启动时该调整影响同一网络环境其他进程可申请的上限，RSS 退出时不自动还原。`-Dapp.rss.tuneRmem=false` 可关闭启动检查。若需回退，先关闭检查，再核对并恢复该主机变更前记录的值。

### 18.4 交付与未验项

- **代码**。本轮 transport core 6 个生产文件新增 108 行、删除 103 行。统一两套交付速率窗口，复用原有控制额度、UDP 发送调度、封装和背压机制。RSS 仅保留 Linux 启动策略，脚本读取与原跳端口脚本共用。未增加依赖。能力目录见[传输](reference/net/transport.md)与[网络基础](reference/net/core.md)。
- **回归**。JDK 8 和 21 均先通过 15 类 124 项。修复 dash 读取后，各重跑 `RssLinuxTest` 8 项，替代其中旧版 7 项，合计覆盖 125 个不同用例，无失败、错误、跳过或泄漏标记。其余 117 项为 `RssNativeUploadTest` 8、`RssUdpColdStartTest` 27、`TcpBackpressureHandlerTest` 12、`R3FecKcpOptimizationTest` 5、`R4CongestionCopyAndZlibTest` 12、`NativeTransportSessionTest` 4、`R1AdmissionAndColdStartTest` 8、`R1BackpressureBudgetAndRttTest` 5、`R2EventLoopBatchingTest` 2、`R2UdpFirstSessionAndSwitchTest` 7、`KcpCoreAndEngineTest` 12、`R4PacingAndBdpWindowTest` 5、`Z1HardeningAndNativeWireTest` 5、`Z5WeakPerfAndDynamicDeadlineTest` 5。未跑全套。
- **独立 QA**。初次包装脚本只统计 net 包，漏掉 util.rss，判 FAIL。修正包名识别后 59 项通过，审核结果 INCONCLUSIVE。再逐类检查本次新生成的 7 份 Surefire 报告，59 项复跑通过，DeepSeek 最终 PASS。范围为 TCP 背压、原生上传、EventLoop 批处理、KCP、拥塞、副本和启动脚本。
- **制品**。master `d0e67bdf8` 正常合入 rss-21 `16db3036d`，JDK 21 可执行 JAR 的 SHA-256 为 `f4443894fdca802bb267e7fddd6614912da96f09b0e7c7c585c98f3cb354e038`。JAR 完整性与入口通过，最终两次打包的业务类和 96 个依赖均一致，变更仅为内置脚本。隔离容器使用部署所需的 JDK 模块参数启动该 JAR，缺少 sysctl 时输出一次警告，关闭开关时输出零次，两次均进入服务端参数校验。未提供账号，未启动正式服务。
- **判定**。§18.1 中的当时最新包未过吞吐和单位 CPU 防回归门槛。§18.2 的后续优化在本地固定延迟回放中吞吐提高 9.1%，单位 CPU 下降 14.3%，调度器倍率下降 13.5%。最终包尚无公网对照，未复测公网上传，未推送或部署。后续若再做公网实验，应以独立目标就绪为前提，对齐预热和计量窗口，增加接收侧控制额度、队列与实际 ACK 返回间隔，区分冷启动、反向排队和链路变化。

## 19. 2026-12-28 · 四流与上传同窗口复测

### 19.1 口径与结果

本轮 `rxperf-2812-1102` 使用 rx-linux → vps247，一次 600 秒，顺序为 §18.1 的背压修复版 BASE、Hy2、§18.4 的最新版 FIX。固定单上游、直连、服务端 1 vCPU，RSS 两版同为 WEAK，堆 48–112 MiB、直接内存上限 96 MiB、一个 reactor。每版独立启动客户端和服务端。两端 RSS 进程以同一只读探针在 EventLoop 每秒采样，未改字节码。下文 §19.4 的后续代码没有参与公网对照。

- BASE 为 `rss-21@5d8042944`，SHA-256 为 `28438bc168ce574aec74b36a87f4b671ded84b58a243d12f66cc356046a32b5f`。
- FIX 为 `rss-21@16db3036d`，SHA-256 为 `f4443894fdca802bb267e7fddd6614912da96f09b0e7c7c585c98f3cb354e038`。包含 ACK 副本准入、交付速率采样和 Linux 启动检查三项变化。不能将整组差值归给其中一项。
- Hy2 沿用两端原有二进制，客户端和服务端 SHA-256 前缀分别为 `90d46950cad9` 和 `fc25edff9948`。上轮目标尚未监听就开始发压。`37957fe4c` 在 [traffic.py](../tools/rss/traffic.py) 增加 `listeners_ready`，本轮适配器在同一份本机 `ss -Hlnutp` 中分别核对代理与回环目标的协议、状态、端口和 PID。按 BASE、Hy2、FIX 顺序，服务端分别在槽位开始后 50.5、2.6、47.3 秒就绪，各自第一次通过 64 KiB 端到端探测。两个 RSS 服务端各一次观测器超时都发生在探测成功之前，六个正式窗口均完整。
- [compare 时间表](../tools/rss/README.md#优化前后与-hy2-对照) 内先四流下载，间隔 4 秒再单流上传。每项连接自预热起复用，24 秒预热和 36 秒计量，全部 15 条流均有预热数据和完整校验终态。按接收端在左闭右开窗口内完成序号和内容校验的 64 KiB 块计，上传使用服务端结果。服务端代理 CPU、客户端双向 IP 字节按窗口边界插值。两端各做 8 次时钟往返，最短 RTT 分别为 0.44 和 148.26 ms，单向不对称仍影响跨端对齐。分段使用接收端进度采样，整秒边界偏差最大 4.4 ms。每版每方向只有一次。

| 方向 | 版本 | KiB/s | 相对 BASE | 服务端 CPU s/GiB | 双向 IP 倍率 | IP KiB/s | 四流 Jain |
|---|---|---:|---:|---:|---:|---:|---:|
| 四流 | BASE | 2167.1 | — | 392.7 | 1.617 | 3504.9 | 0.9971 |
| 四流 | Hy2 | 11482.7 | — | 48.0 | 1.082 | 12426.2 | 0.9999 |
| 四流 | FIX | 2120.9 | −2.13% | 403.2 | 1.264 | 2679.8 | 0.9806 |
| 上传 | BASE | 2632.9 | — | 243.6 | 2.311 | 6085.6 | — |
| 上传 | Hy2 | 4965.3 | — | 123.2 | 1.249 | 6201.1 | — |
| 上传 | FIX | 3061.3 | +16.27% | 225.8 | 2.338 | 7158.8 | — |

本轮两项相对 BASE 的吞吐、单位 CPU、IP 放大和四流公平性在防回归线内。与 Hy2 比，四流吞吐 18.47%、单位 CPU 8.40 倍、IP 倍率 1.17 倍，上传分别为 61.65%、1.83 倍、1.87 倍。两项吞吐都未达到计划中的 90% 和 80% 目标。未做其他方向、多轮长稳或完整验收，不予推广。

### 19.2 四流下载的损失集中在第一段

| 版本 | 预热平均 KiB/s | 正式每 12 秒 KiB/s | 服务端代理 / 根 cgroup 平均核数 | 编译线程 / 事件循环 CPU 秒 | 服务端进程驻留峰值 MiB |
|---|---:|---|---|---|---:|
| BASE | 586.7 | 1605.3 / 2117.3 / 2778.7 | 0.812 / 0.994 | 13.88 / 12.36 | 242 |
| Hy2 | 10080.0 | 10053.3 / 11637.3 / 12757.3 | 0.525 / 0.707 | — | 54 |
| FIX | 1184.0 | 1056.0 / 2464.0 / 2842.7 | 0.815 / 0.996 | 13.52 / 12.27 | 246 |

1. FIX 首 12 秒少交付 6592 KiB，后 24 秒追回 4928 KiB，后段速率 2448.0 → 2653.3 KiB/s。两版首段发送端合计 cwnd 中位数同为 408 段。全窗待发数据约 10 MiB，Netty 待写峰值均为 256 KiB，未观察到两端测试 socket 丢包或内存预算拒绝。调大接收缓冲不足以解释四流差异。
2. 接收端 36 次控制速率采样从每次 64 KiB/s 变为每次 1024 KiB/s。控制队列包数中位数 255 → 0，BASE 的队首最长已等 970 ms，FIX 采样均为空。发送端平均 SRTT 的中位数 327 → 209 ms。按窗口内同一会话首末有效采样差分，快重传 / 超时重传字节占 KCP 首发分别从 8.89% / 32.04% 降到 1.05% / 7.47%，校验字节占比 16.40% → 12.83%。接收端重复段占比 27.25% → 5.88%。与 §18.2 的控制队列回放一致。
3. 单位交付的 IP 成本降低 21.87%，但单位时间双向 IP 字节减少 23.54%，两者相抵后有效吞吐略降。FIX 计量期间 JVM 编译线程消耗约 46% 的进程 CPU，整机接近单核上限，服务端 EventLoop 探针最长等待 137 ms。线程分组来自 /proc 线程名，根 cgroup 含同机任务。预热等长仍然没有消除 JIT，单轮采样不能区分编译争用、链路变化和传输节奏各自造成的损失。

### 19.3 Linux 启动检查与上传重传

vps247 启动 FIX 后 `net.core.rmem_max` 由 212992 自动升至 2097152 B，监听 socket 实测接收上限由 416 KiB 升至 4 MiB，发送保持 416 KiB。rx-linux 原有的 64 MiB 上限保留。Hy2 两端按各自配置运行，服务端实测收发均为 16 MiB，差异见 §17.3 的缓冲验证。未扩大 RSS 发送缓冲，也未增加强制提权路径。

| 版本 | 正式每 12 秒上传 KiB/s | 服务端测试 socket 的 r / rb 采样峰值 | 同 inode 丢包增量 | 命名空间 UdpRcvbufErrors 增量估计 | 根 cgroup 平均核数 |
|---|---|---:|---:|---:|---:|
| BASE | 2389.3 / 2746.7 / 2762.7 | 100.7% | 34470 | 35598 | 0.800 |
| Hy2 | 5253.3 / 5024.0 / 4618.7 | 0.2% | 0 | 0 | 0.799 |
| FIX | 2730.7 / 2954.7 / 3498.7 | 96.7% | 1322 | 1322 | 0.837 |

- 每个 socket 取窗口内首末采样，中间约 34 秒。命名空间计数是整个 36 秒的插值，可能含其他应用。RSS 的服务端测试 socket 丢弃降约 96.2%，但 FIX 峰值仍接近满队列。线上同时改变了 ACK 策略和速率采样，不能把 16.27% 的吞吐提升全部算作脚本收益。单独突发验证见 §18.3。
- 上传开始计量时，客户端会话还保留前一轮下载的流对象，BASE 前 12 次、FIX 前 6 次流数大于 1。保留上表完整计量。**只有传输层归因**取两版均为单流的后 24 秒，24 次采样跨度约 23 秒。首发字节为发送数据字节扣除快重传和超时重传。快重传占比 46.98% → 43.01%，超时重传 24.28% → 32.01%，合计 71.26% → 75.02%，校验 34.84% → 32.85%。接收端重复段占比 4.13% → 13.60%，控制队列采样均为空。
- FIX 发送端 SRTT 和超时阈值的中位数为 172 和 226 ms。在途窗口中位数从 1388 增至 1755 段，发送速率预算中位数从 12131 提至 15018 KiB/s。接收端事件循环探针最大等待从 11.6 增至 45.1 ms。FIX 的 23 个相邻采样区间中，约 75.6% 的超时重传字节落在就近对齐后未新增 socket 丢弃的 20 个区间。秒级采样无法排除跨区间迟到或路径丢包。大缓冲容纳更多排队、到期时未见 ACK、原包和补包先后抵达，是符合现象的一条解释。没有逐包时间戳证明每次超时都是误判。
- FIX 上传每秒 IP 字节已比 Hy2 多 15.4%，却只交付了 61.7% 的数据。下一步应同负载记录发送时刻、接收排队、ACK 返回与重传的对应关系，区分路径丢包和反馈迟到，再评估发送节奏。保持现有窗口和超时策略。

测试结束后，双端进程与端口均已核销，生产服务身份、启动时间和状态未变，隔离目录已删除。测试工具已恢复并读回两端原始收发上限。正式启动脚本的行为见 §18.3。

### 19.4 公网结束后的共享纠错编码优化

沿用 §18.2 的隔离回放，JDK 21 两端容器各限 1 核，只有回环。保留单会话四流、反馈额外延迟 160 ms、大包每 100 个丢 1 个、服务端 112 MiB 堆和 96 MiB 直接内存上限。以 FIX 的回放类为基础，仅替换共享编码循环。回放不能复原 vps247 的处理器、链路和同机负载。

JFR 首次回放中，服务端 490 个执行样本有 85 个停在同一行，合并整个 Reed–Solomon 编码方法为 93 个。按分配采样权重，首轮服务端约 75% 在 `SessionPacketAuth.sealInternal` 调用链，客户端约 68% 在 `open` 调用链。采样包含 JDK 的逐包认证开销。保留协议、认证、密钥处理和 FEC 强度。

**实现选择**。用相同数据和矩阵，分别检查现成的输出优先循环、每次合并四个输入、两个输出、两个输入和展开相邻两字节。在 20 个数据片分别配 2 或 3 个校验片时，单纯调换循环次序的比值为 1.004 和 0.989，四输入、双输出或显式双字节展开均更慢。选择原有 [InputOutputByteTableCodingLoop](../rxlib/src/main/java/org/rx/net/transport/core/internal/vendor/rs/InputOutputByteTableCodingLoop.java) 按行成对合并输入。每对输入只更新一次输出，奇数余项单独处理。编码、丢失分片恢复、带临时缓冲的校验复用一份计算，继续复用原有查表和分片数组。生产代码净减 40 行，没有新增依赖或按包分配。保留公开类名及独立参考循环做逐字节对照。见[传输能力目录](reference/net/transport.md)。

**局部基准**。每片 1148 B，复用输入和输出，轮间改写输入并核对各校验片及摘要。每组预热 4 对，再交替先后顺序测 12 对，报告配对速率比中位数。Linux JDK 21 单核下，20 个数据片配 2 或 3 个校验片时，分别为原来的 1.228 和 1.214 倍，均为 12 对全胜。Windows JDK 8 同一对照分别为 0.961 和 1.029 倍，4 个数据片配 1 个校验片为 0.934 倍。存在旧 JVM 上的局部退化。不同操作系统和 JVM 的绝对速度不可互比。

| 开启 JFR，预热 12 秒、计量 40 秒 | KiB/s | 服务端 CPU s/GiB | 调度字节 / 交付 | 编码执行样本 / 总数 | 分配采样权重 GB | 直接内存峰值 MiB |
|---|---:|---:|---:|---:|---:|---:|
| 原版 1 | 22907.7 | 31.38 | 1.177 | 93 / 490 | 1.289 | 36.5 |
| 成对 1 | 23283.0 | 31.04 | 1.172 | 72 / 497 | 1.416 | 34.5 |
| 成对 2 | 22709.5 | 32.13 | 1.170 | 84 / 558 | 1.256 | 36.5 |
| 原版 2 | 23267.8 | 29.84 | 1.171 | 79 / 443 | 1.417 | 36.5 |

取每份 JFR 最后一个事件前 39.5 秒到前 1 秒。按最深的业务帧归组，汇总编码样本占比 18.44% → 14.79%。两次均值吞吐 −0.40%、单位 CPU +3.18%，两组变化方向不同。分配为采样权重估计，记录尾窗与完整传输计量窗口不完全重合，不能据此宣称分配或整机 CPU 已下降。

**专门核对编码计时**。直接使用 `FecStats.encodeNanos` 在计量边界的差，包含补齐分片和编码，截止到发校验包之前。以上两组平均每交付 1 GiB 的编码耗时从 2.075 降至 1.780 秒，下降 14.2%。它是经过时间，不能作为 CPU 秒。按相同的每 GiB 交付口径再关闭 JFR、两版均预热 32 秒并计量 40 秒。

| 本地未开 JFR | KiB/s | CPU s/GiB | 编码秒/GiB | Jain | 调度字节 / 交付 | 服务端直接内存峰值 MiB |
|---|---:|---:|---:|---:|---:|---:|
| 原版 | 26164.8 | 24.777 | 1.676 | 1.0000 | 1.1721 | 38.4 |
| 成对 | 26041.2 | 24.653 | 1.405 | 0.9999 | 1.1723 | 34.4 |

不开 JFR 时编码耗时降低 16.2%，吞吐 −0.47%，单位 CPU −0.50%。两端回放均无预算拒绝。共享计算更短，JDK 21 的编码计时可重复下降，保留此项。以这组原版为例，编码耗时本身只有每 GiB 约 1.68 秒。局部节省不足以解释或弥合公网四流的差距，尚未证明整条链路提速。

### 19.5 验证和产物

- `master@0a22687c9` 合入 `rss-21@9d7de4115`。JDK 8 和 JDK 21 各完成 11 类 93 项，涵盖 RS 编解码、分片恢复、WEAK 流与原生数据报、上传、冷启动、Linux 启动脚本、KCP、背压、批处理、拥塞控制与多路复用。零失败、错误或跳过，启用 PARANOID，日志无 `LEAK:`。压测工具离线 13 项通过。未跑全套。
- 独立 QA 首次合并复跑的两个命令均成功，审核器未返回可识别的结论。拆分后 Python 13 项 PASS。Java 复用上一次临时 H2 库时触发只读错误并反复输出日志，主动停止该测试进程，记录 FAIL。改为每轮新建独立目录，保持断言和用例不变，检查当轮新生成的 7 份 Surefire 报告，45 项 PASS。
- JDK 21 部署包 `rxlib-3.1.1-SNAPSHOT.jar` 的 SHA-256 为 `5c27544dafaec2b04be27f326e478eb368c3b2a442bf675e08905a794cab14d4`。已核对 ZIP 完整性、启动类 `RssLauncher`、96 个依赖与包内 `rss-net.sh`。与 §19.1 实测的 FIX 逐文件核对，应用目录仅 `InputOutputByteTableCodingLoop.class` 变化。此包只有本地验证，未追加公网复测、推送或部署。

## 20. 2026-12-28 · 单核启动、KCP 发送开销与上传重传

### 20.1 变更和独立验证

以 §19.5 的 JDK 21 制品为 BASE，`rss-21@0e0c08d6e`，SHA-256 为 `5c27544dafaec2b04be27f326e478eb368c3b2a442bf675e08905a794cab14d4`。本轮 `master@e0bc5bf99` 合入 `rss-21@188740945`，FIX 为 `8f6c0c353f052a17d2561a2b7289cbe9b29b9b786fc478add86401f297956093`。两包均从 `RssLauncher` 启动。96 个依赖、包内调优脚本和其他资源逐项一致。生产代码 11 个文件新增 160 行、删除 176 行。

- **启动**。单核容器的首次 JFR 诊断中，main 线程共有 83 个执行样本。其中 `RssSupport` 初始化占 16 个，`Sys` 启动日志调用点占 10 个。前者提前构造仅供 `/hf` 使用的 HTTP 客户端，连带初始化 TLS 上下文和公共后缀表。现在通过现有 `Lazy` 在第一次异步请求时创建并复用，首次请求承担这部分开销。共享启动日志保留环境摘要，省去枚举网卡和展开完整配置。诊断关闭时复用启用条件，跳过监控器、存储和采样器构造。见 [RSS 启动与诊断](rss-transport.md#6-核心监控指标与堆外内存基线)。
- **发送**。在上轮 JFR 的首个 490 样本窗口，251 个样本经过 `KcpCore.flush`，其中部分落在 FEC 原包的分配和复制上。两条传输路径现在读取 KCP 已生成的分包分类，移除两套逐头解析。RS 原包和纯重传旁路复用 KCP 预留的头部空间，少分配一个完整载荷缓冲并少复制一次载荷。通过独立引用交接所有权，保留纠错槽和认证封装。普通借用、空间不足或只读输入走原复制路径。详见[传输能力目录](reference/net/transport.md)。
- **重传**。原先同一报文内多条 ACK 共用一个往返延迟观测时，整数平滑器会反复收敛到相同值，低估抖动。固定时钟用 172、209、172、172、172 ms 训练，再发 17 段。接收端已有前 16 段，仅丢末段，确认在 228 ms 回来。原逻辑到 220 ms 已重传全部 17 段。严格模式改为对同一报文内连续相同的有效回显只更新一次计时，保留每段交付、快速重传证据和 Karn 规则。回归验证 220 ms 无重传、确认后只剩末段，并在单 ACK 对照的期限内补回。另测不同回显和迟到的已重发段，未改全局 RTO 或放松丢包检测。
- **测试**。JDK 8 与 21 各 16 类 137 项，零失败、错误和跳过，PARANOID 未发现泄漏标记。独立 QA 检查 8 类 73 项及当次 Surefire 报告，结果 PASS。诊断专项中的缺表告警是 `h2StoreDegradesAfterWriteFailure` 在隔离内存库中主动模拟存储失败。没有执行全项目测试。

### 20.2 本地单核对照

同一台机器，Linux 容器只用回环。服务端限一核，48–112 MiB 堆、96 MiB 直接内存、一个 reactor。以 Java 进程启动到观察到 RPC TCP 和数据 UDP 监听为就绪，约 50 ms 轮询一次。进程和编译线程 CPU 取 /proc 累积时钟。载入顺序为原版、新版、新版、原版，每次独立 JVM，未清操作系统文件缓存。此处不含首次业务请求。

| 制品 | 就绪秒 | 进程 CPU 秒 | 编译线程 CPU 秒 | 就绪时驻留 MiB |
|---|---|---|---|---|
| BASE | 12.90 / 11.92 | 10.37 / 9.32 | 5.74 / 4.97 | 168.0 / 159.0 |
| FIX | 10.89 / 11.36 | 8.44 / 8.94 | 4.61 / 5.01 | 159.3 / 149.8 |

均值就绪 12.410 → 11.125 秒，进程 CPU 9.845 → 8.690 秒。另以原版在相同限制下筛查 JVM 配置，限制到一级编译可将一次启动从 12.79 缩至 8.87 秒，但四流 6 秒预热后计量 20 秒，吞吐 18674 → 8487 KiB/s，单位 CPU 40.74 → 98.03 ms/MiB。串行 GC 同组为 19764 KiB/s、37.33 ms/MiB，但样本单一。保留默认分层编译和原有 G1，不用不同 JVM 配置比较版本。

再从本轮两份部署包分别装入业务类，在两个各限 1 核的 Linux 容器间回放同一 WEAK 会话四流。反馈额外延迟 160 ms，超过 1000 B 的包每 100 个丢 1 个。预热 6 秒、计量 20 秒。BASE → FIX 为 19396 → 19862 KiB/s，服务端 37.91 → 36.61 ms CPU/MiB，调度字节倍率 1.186 → 1.174，直接内存峰值均为 34.4 MiB，预算拒绝均为 0。此组模拟负载用于发现本地回归，公网表现需另看下列窗口。

### 20.3 实机启动与统计口径

`rxperf-2812-1151` 延续 rx-linux → vps247 单上游直连，600 秒内依次运行 BASE、Hy2、FIX，含启动与排空。沿用 §19 的双端校验、24 秒预热、36 秒计量、方向间隔 4 秒。四流为下载，上传为单流。两版 RSS 的 JVM 参数一致，WEAK 使用同一会话，不改认证、MTU、FEC 配置和缓冲上限策略。每组都在独立目标与代理监听就绪后发起 64 KiB 探测，第一次通过。客户端、服务端校时最短往返分别约 0.41 和 175.68 ms，跨端秒级对齐存在误差。

| vps247 | 就绪秒 | 就绪时进程 CPU 秒 | 就绪附近编译线程 CPU 秒 | 就绪时驻留 MiB |
|---|---:|---:|---:|---:|
| BASE | 45.99 | 32.52 | 16.33 | 169.2 |
| Hy2 | 1.46 | 0.18 | — | 26.8 |
| FIX | 40.31 | 27.71 | 14.02 | 181.8 |

从发起代理进程到代理和目标 socket 同时满足就绪检查，排除 SSH 和制品准备。就绪时读取进程计数，编译线程取最近一秒的采样，BASE 晚 0.21 秒，FIX 早 0.46 秒。FIX 启动时间缩短 12.35%，进程 CPU 少 14.79%，但就绪时驻留多 12.6 MiB。客户端启动耗时 4.47 → 4.90 秒，进程 CPU 11.13 → 9.19 秒。单次机器对照不能假定所有启动指标都会同向变化。

### 20.4 同窗口结果

| 方向 | 版本 | 接收 KiB/s | 服务端进程核数 | 服务端 CPU 秒/GiB | IP 倍率 | Jain | 同一监听 socket 丢弃 |
|---|---|---:|---:|---:|---:|---:|---:|
| 四流下载 | BASE | 2266.67 | 0.818 | 378.58 | 1.263 | 0.9931 | 0 |
| | Hy2 | 11018.67 | 0.523 | 49.75 | 1.093 | 1.0000 | 0 |
| | FIX | 2894.22 | 0.817 | 296.03 | 1.229 | 0.9866 | 0 |
| 单流上传 | BASE | 2997.33 | 0.712 | 249.04 | 2.330 | 1 | 2407 |
| | Hy2 | 5553.78 | 0.618 | 116.77 | 1.270 | 1 | 0 |
| | FIX | 2888.89 | 0.761 | 276.06 | 2.195 | 1 | 9209 |

全部 15 条流按时完成接收校验。BASE、FIX 服务端分别有 2、5 次探针超时，均早于四流计量开始至少 20 秒。两版两个方向的双端 Core 各有 36 个秒级样本。socket 丢弃取窗口内相同 inode 的首末读数之差，每组有 35 或 36 次读数，未外推边界。IP 取客户端代理双向流量，进程 CPU 由服务端时间边界插值。每版仅一次，无法排除公网时段差异。

- 四流吞吐提升 27.69%，单位 CPU 下降 21.81%，进程仍用约 0.82 核，整机核数 0.995 → 0.997。每 12 秒吞吐从 1664 / 2725 / 2411 变为 2555 / 3200 / 2928 KiB/s。发送端每流平均 SRTT 的中位数 210 → 199 ms，RTO 中位数 267 → 301 ms。快速重传字节占首发 1.75% → 2.02%，超时 7.07% → 3.91%，两者合计 8.82% → 5.94%。接收端重复段占比 4.83% → 2.96%。
- 上传吞吐下降 3.62%，单位 CPU 增加 10.85%，超过 5% 防回归线。每 12 秒吞吐从 2555 / 3088 / 3349 变为 2491 / 2933 / 3243 KiB/s。IP 倍率虽下降 5.78%，实际 IP 流量也从 6984 降至 6342 KiB/s。两版的服务端上传驻留峰值 285 → 252 MiB，整机可用内存最低 116 → 129 MiB。
- FIX 四流和上传吞吐分别达到 Hy2 的 26.27% 和 52.02%，服务端单位 CPU 分别是 Hy2 的 5.95、2.36 倍。两项均未达计划目标，当前不推广。

FIX 四流的编译和 GC/VM 线程合计 149.95 CPU 秒/GiB，约占进程成本的 51%。事件循环为 136.47 CPU 秒/GiB，单这一项已是 Hy2 全进程成本的 2.74 倍。上传同样两类开销为 132.48 和 137.12 CPU 秒/GiB。即使后续编译开销进一步摊薄，当前每 GiB 数据处理和传输开销仍然较高。实际稳定期差距需要另测。

### 20.5 上传的接收积压和超时

按 vps247 实际接收的业务字节归一化，上传时服务端事件循环从 141.78 降至 137.12 CPU 秒/GiB。编译线程 98.25 → 121.49，GC 和 VM 线程 4.08 → 10.99。后两项合计增加 30.15 秒/GiB，已能解释总成本多出的 27.02 秒/GiB 的量级。原始编译 CPU 为 10.11 → 12.05 秒，GC 和 VM 为 0.42 → 1.09 秒。相同预热后，动态编译仍在持续。线程分组来自每秒任务计数，和进程总量有采样偏差。

两版 Linux 启动脚本均把 vps247 的接收上限从 212992 提高到 2097152 B，测试 socket 读回接收 4096 KiB、发送 416 KiB，Hy2 均为 16384 KiB。上传 35 次采样中，接收队列占用中位数 29.7% → 60.5%，占用至少一半的次数 11 → 22，峰值均约 100%。按 12 秒分段，主机 UDP 接收缓冲错误增量约为 1860 / 898 / 0 → 5647 / 2853 / 856。主机计数覆盖其他进程，与监听 socket 单独统计。未观察到 RSS 控制队列积压，不能排除两次采样间的短暂阻塞。扩大缓冲无法直接缩短处理等待，本轮不继续扩大默认值。

| 上传计量后 24 秒 | BASE | FIX |
|---|---:|---:|
| 接收 KiB/s | 3218.67 | 3088.00 |
| 快速重传 / 首发字节 | 31.34% | 18.55% |
| 超时重传 / 首发字节 | 37.78% | 48.08% |
| 两类重传合计 / 首发字节 | 69.12% | 66.63% |
| 校验片 / 首发字节 | 32.25% | 33.93% |
| 接收重复段比例 | 16.55% | 19.29% |
| socket 丢弃 | 788 | 3678 |

本段每端 24 个 Core 样本，首末差约 23 秒。两版内部的会话、UDP 代次和流对象数稳定，相关累计计数无回退。应用始终只有一条上传，BASE 后段剩一个流对象，FIX 仍有两个。Core 探针只提供会话合计，不能用 FIX 的平均计时器代表上传流，也不能把表中超时比例当成纯上传流的精确值。

超时占比增加 10.30 个百分点，快速重传减少 12.79 个百分点。KCP 在发送时先判断超时，再判断快速重传。接收排队、溢出或 ACK 晚到都可能让缺口来不及在期限内被确认，使补发归入超时。最后 12 秒 BASE / FIX 主机接收缓冲错误约 0 / 856，超时占比 29.08% / 46.05%，但两类合计 71.57% / 70.48%。数据支持接收端积压和修复时机变化，无法拆出每种原因的比例。后续应按流关联首发、ACK、重传和接收队列，再评估发送节奏。

同一后段，FIX 服务端 24 次 socket 采样中 13 次队列占用过半，而发送端共享排队时延估计中位数仅 8 ms，最高 258 ms，只有 7 次超过 40 ms。WEAK 的 `SharedSessionCongestionControl.isQueueCongested` 用当前和上一短窗的最小 RTT 与路径最低 RTT 的差值，门槛为 40 ms 和路径最低 RTT 的一半取大。该判断用于避免把随机丢包和 FEC 尾部恢复的慢样本一律当成拥塞，短时间队列积压也可能被窗口中的少量快样本遮住。FIX 后段发送预算中位数 11808 KiB/s，实际双向 IP 约 6830 KiB/s。预算是上限，两个量的差距不能直接视为可用带宽。

测试结束后，双端独立目录和监听均已清理，生产进程身份未变。rx-linux 和 vps247 的接收、发送上限分别恢复并核验为 67108864 / 67108864 和 212992 / 212992 B。

### 20.6 窗口结束后的跨报文计时修复

同一次发送的回显可能被拆到多个 ACK 报文，并在同一毫秒到达。实机版 FIX 的去重局限在单次 `input`，会多次降低抖动估计。先用 `strictRttIsIndependentOfAckDatagramBoundaries` 复现，只改变分包方式，未预置 RTT 的对照计时从 516 ms 缩至 316 ms。同类其余 17 项通过。

后续 `master@8c0cf9b5f` 把判断移到同一个 `KcpCore.updateAck`，复用最近一次有效 RTT，记录对应收时。严格模式仅合并连续有效且收时、回显时间戳均相同的观测，避免把下一次恰好同样长的 RTT 误合并。无需新队列、分配、配置或线格式。覆盖首次收发时刻均为 0、跨有符号整型边界、发送或接收时刻变化、真实尾丢和各段交付。发送、接收和重传时间均未人为加长。

在本机使用三份包中的 KCP 实现按 §20.1 训练。每轮同时发出 16 或 64 段，改变每次回 ACK 的条数。随后发出 17 段，10 ms 检查一次，ACK 与时钟重合时先处理 ACK。下表每格列出发出时的 RTO 毫秒数和仅丢尾段、其余确认在 228 ms 返回时的总重传段数。

| 每轮段数 | 每包 ACK 数 | BASE | 公网 FIX | 后续 POST |
|---|---:|---:|---:|---:|
| 16 | 16 | 214 / 17 | 261 / 1 | 261 / 1 |
| 16 | 4 | 214 / 17 | 216 / 17 | 261 / 1 |
| 16 | 1 | 214 / 17 | 214 / 17 | 261 / 1 |
| 64 | 16 | 214 / 17 | 216 / 17 | 261 / 1 |
| 64 | 8 或 4 | 214 / 17 | 214 / 17 | 261 / 1 |

WEAK 在有足够数据时每 16 条 ACK 刷出一包，64 段分成四包的情况可走到这条路径。POST 的真实丢尾均在 270 ms 首个到期检查时补发，和一包对照一致。另以零损、200 / 220 / 240 / 260 / 280 / 320 / 400 ms 反馈回放。POST 在前四个延迟下均无误重传，后三个超过期限仍会补发全部 17 段。合计 3 个版本各 48 例，单次交付字节和内容一致。该回放只验证时间戳重复这一种成因，保留了持续停顿时的超时行为。

JDK 21 首轮 `NativeTransportSessionTest` 发现拨号时间戳为 0，导致负耗时。切换先发布 `TCP_PREPARE`，稍后才在 `dialRawTcpChannel` 记录首次拨号时间。`master@55ba2f76b` 只将原有轮询改为同时等待离开 UDP 数据状态和首次时间戳写入，保留 850 ms 上限、原始起点、共享 3 秒截止时间和恢复后断言。JDK 8 定向回归 139 项通过，修正同步后另跑该类 4 项通过。独立 QA 分别通过 75 和 4 项，后者首次执行因临时脚本名称大小写冲突未启动 Maven，分开文件后核对新报告。JDK 21 重跑 16 类 139 项全部通过，两端无跳过、无泄漏标记。

最终代码包 POST 为 `rss-21@41d224506`，SHA-256 为 `d514efc31cf0827f010b69a962524d2eaea70d87d231e20feb90dffbf18702c0`。逐项核对 1437 个业务类和资源、96 个依赖，相对 FIX 只有 `KcpCore.class` 内容变化。POST 未上公网，未推送或部署。

### 20.7 限制接收端 CPU 的单流回放

在隔离的回环网络中由本地 Linux 容器运行一条 WEAK 流，发送端限 1 核、接收端限 0.4 核，反馈额外延迟 160 ms，未注入丢包。沿用 §20.2 的持续传输夹具，由代理服务端发送、客户端校验接收。每次启动独立 JVM，预热 8 秒，计量 16 秒。该场景用 CPU 限额制造处理停顿，传输方向与公网单流上传相反。丢弃统计为该隔离网络命名空间的 `UdpRcvbufErrors` 增量。重传按字节除以首发字节，合并行以两轮原始计数求比。

| 顺序 | 制品 | KiB/s | 接收 CPU ms/MiB | 快速重传 | 超时重传 | 合计 | 缓冲错误 |
|---|---|---:|---:|---:|---:|---:|---:|
| 1 | FIX | 5470.19 | 71.15 | 16.08% | 15.95% | 32.03% | 23806 |
| 2 | POST | 4948.37 | 80.57 | 17.12% | 11.34% | 28.47% | 19295 |
| 3 | POST | 4907.49 | 77.84 | 17.91% | 12.82% | 30.73% | 21123 |
| 4 | FIX | 6379.33 | 60.36 | 14.28% | 8.69% | 22.98% | 20431 |
| 合并 | FIX | 5924.57 | 65.34 | 15.12% | 12.09% | 27.21% | 44237 |
| 合并 | POST | 4927.93 | 79.21 | 17.52% | 12.08% | 29.60% | 40418 |

四次测得接收进程约占 0.37–0.39 核，每秒核对持续处于单流 UDP，内容校验通过，未触发传输恢复内存拒绝。采样相对计划边界最大偏差 35 ms。仅限制接收端资源已经能复现溢出、重复段和超时，不需要人为丢包。发送端估算的排队延迟中位数各为 1 / 0 / 1 / 0 ms。

短回放中 POST 超时占比几乎持平，吞吐低 16.82%，单位接收 CPU 高 21.22%，每 GiB 接收缓冲错误约 24.48 万 → 26.87 万。计量前 8 秒的两次吞吐均值约 5465 → 3915 KiB/s，后 8 秒约 6384 → 5941 KiB/s。为检查预热是否充分，再按 POST、FIX 顺序，将独立 JVM 每次预热延长到 24 秒、计量 36 秒，其他条件相同。

| 顺序 | 制品 | KiB/s | 接收 CPU ms/MiB | 快速重传 | 超时重传 | 合计 | 缓冲错误/GiB |
|---|---|---:|---:|---:|---:|---:|---:|
| 5 | POST | 11686.99 | 19.71 | 2.69% | 1.55% | 4.24% | 35507 |
| 6 | FIX | 11046.14 | 22.53 | 2.81% | 1.93% | 4.74% | 42411 |

长窗口两次都通过内容校验，采样偏差不超过 8 ms。POST 对 FIX 吞吐高 5.80%，单位接收 CPU 低 12.51%，超时占比降低 0.38 个百分点。下表从开始持续发流时计时。

| 时段 | FIX KiB/s | POST KiB/s | FIX 超时 | POST 超时 |
|---|---:|---:|---:|---:|
| 8–24 秒，预热内 | 5770.74 | 5397.37 | 8.53% | 9.02% |
| 24–36 秒 | 8401.68 | 9860.97 | 4.36% | 3.20% |
| 36–60 秒 | 12368.37 | 12600.00 | 1.10% | 0.92% |

同一 POST 进程从 8–24 秒到 36–60 秒，接收进程平均占用 0.376 → 0.201 核，每 GiB 缓冲错误约 24.49 万 → 1.71 万。FIX 也有相近变化。时段内的变化大于长窗口版本间的差额。两种预热下版本排序相反，不能将单轮改善解读成稳定提速。受限回放说明短时 CPU 限制可以伴随严重积压，固定时钟回放验证分包引起的误重传，两者均无法测出公网的单流改善幅度。

下一步应在同一观测点拆出各流的首发和重传计数，分离预热期间编译工作和接收积压，再用两版反向排序验证。现有结果不足以支持统一调大超时、下调所有链路的发送预算或进一步放大 socket。

## 21. 2026-12-28 · 轻量 Transport Core 与游戏延迟对照

### 21.1 目标、制品和代码范围

本轮优先检查游戏 UDP 的尾延迟、抖动和按时交付，流量成本次之，允许用更多 CPU 和内存降低游戏延迟，仍需给单核 768 MiB 主机留出系统和同机服务余量。四流下载与上传用于发现明显退化。沿用上轮收尾时的制品作为精简前的 BASE，即 §20.6 的 POST。§20.4 当时的公网 FIX 早于该制品，两轮变化不可拼接。

| 项目 | BASE | 精简后 FIX |
|---|---:|---:|
| JDK 21 代码版本 | `41d224506` | `f9c18ae47` |
| Core 生产 Java 文件 | 73 | 74 |
| 扣除注释和空白行 | 27057 | 26351 |
| Core class 数量 | 194 | 196 |
| Core class 总字节 | 1174114 | 1159528 |
| 包内压缩后 Core 字节 | 538022 | 529951 |
| 整包字节 | 88361090 | 88353535 |

BASE SHA-256 为 `d514efc31cf0827f010b69a962524d2eaea70d87d231e20feb90dffbf18702c0`，FIX 为 `33e675a62533931152fe46fd038fc6a58a30f62c9b094f61dbefe246f0c2939c`。96 个依赖逐一相同，改变的 72 个归档条目均为 Core 类。生产代码目录限定在 `org/rx/net/transport/core`。这两份公网包的 Core 压缩后相差 8071 字节，整包相差 7555 字节。新增的两个 class 分别是共享信封和帧处理器。两版均未更改配置默认值或 JVM 参数。

精简范围限定在处理流程、重复代码和低收益分支。以 `master@0bf640807` 到 `fda430cd9` 统计，去掉注释和空行后净减 **706 行**，其中两种封包共用一套实现净减 241 行。整行注释从 1798 增到 1822，含注释和空行的物理行从 31518 减至 30819。保留对外协议入口及其各自的配置、重放窗口大小和密钥派生，保留现有公共构造方法的调用签名。未为缩短简单的字段访问方法再引入一层继承。

- 客户端和服务端共用帧分发、握手后编解码装配和余帧转交，保留就绪条件和重连代次。载体管理复用启动和租约判断，删除无读状态。多路数据报删除不可能到达的无适配器分支。
- v3 和 v4 都有生产调用。沿用两个公开入口，内部共用 `SessionPacketEnvelope`。协议、认证和各自接收窗口不变。八个原方法改由父类继承，旧字节码可调用。依赖 `getDeclaredMethods()` 的外部反射代码需注意声明类已改变。
- §19.4 的成对编码循环只降低局部计时，未使端到端吞吐稳定上升。本轮移除成对与奇偶分支，复用单一行计算和既有查表生成器。接收组删除两套逐片元数据数组，避免重复扩容。RS 编码器不再长期保留构造矩阵。保留确认采样修复及可靠流的背压和超时检测。
- 交互首份小包以前仅在已有批量排队时能借用控制包准入判断。固定时钟红测在大包恰好耗尽额度且队列为空时，期望立即发 200 字节，实际 0 字节。精简后统一三类队列的出队与发送记账。首份可预支普通额度，最多一个路径 MTU，不占控制额度。余量不足的交互副本和校验片可提前丢弃，保留首份的发送机会。覆盖正常余量、耗尽、精确唤醒、丢弃、释放及后续可靠包交付。详见[公共能力目录](reference/net/transport.md)。
- JDK 8 定向 21 类 169 项，收尾后复测相关 6 类 41 项。JDK 21 定向 21 类 169 项和打包通过，均零失败、错误和跳过，PARANOID 无泄漏标记。离线脚本 15 项通过，独立 QA 另核对 Java 66 项和 Python 15 项。按 BASE 编译相同调用程序，先后加载两份包，比较双方向、两种模式、v3/v4、带标签帧、空包与跨缓冲长度的 48 个封包，以及完整 RS 查表数据和 28 组校验输出，共 220930 字节相同。未跑全项目套件。
- 公网后只补注释，`master@fda430cd9` 已合入 `rss-21@0cfe1ff1f`。74 份生产源码忽略注释及空行后逐行相同。JDK 8 和 21 分别复测 5 类 45 项通过，JDK 21 重新打包。新包 SHA-256 为 `9896d9f093fd912124d7122ed5977a31c4293429561fa66e8f7e0be46e0c052e`。对照公网 FIX，BOOT-INF/classes 和 lib 下只有 11 个 Core class 的字节不同，逐个比较 `javap -p -s -c -constants` 输出完全一致。未用重打包制品再跑公网。

### 21.2 五分钟方法与边界

- 运行号 `rxperf-2812-1247`。rx-linux 到 vps247，用同一个远端回环目标，单一 direct 出口。顺序 BASE → Hy2 → FIX。沿用两端 Hy2 二进制。预检后单次 300 秒，启动、预热、采样、停止均在时限内。调度截止点依次为 112、180、292 和 300 秒。见[脚本入口](../tools/rss/README.md)。
- 每版全新启动，监听及 64 KiB 实传通过后共用 24 秒预热期。目标时间为第 0 秒开始 500 个 UDP 包、第 1 秒四流预热、第 11 秒上传预热。预热传输使用同一线程，前一项延长会推迟后一项，预热数据不计入正式结果。主窗口按绝对时间启动。第 24 秒起只新发 300 个 UDP 包。第 32、43 秒起分别开四流下载、单流上传，提前 2 秒建流预热后按接收端 7 秒的有效数据计量，窗口内各发 235 个 UDP 包。吞吐用于短时回归对照，不能与 §20 的 36 秒稳态数据等同。
- 小包为 128 字节业务载荷，目标 50 Hz，每轮独立本地 UDP socket。RSS 走本机 Shadowsocks 和 `game-replication`，背景可靠流走 WEAK 的独立会话。Hy2 走 SOCKS5 UDP ASSOCIATE。共用 `traffic.udp_round`，客户端本地封包后、sendto 前计时，回包解封后停止。不计本机代理关联准备，保留首包远端建路代价。校验来源、轮次、序号、长度和内容，按本轮截止及最多 2 秒收尾去重。
- P50、P95、P99 按有效 RTT 升序取第 ceil(p × 样本数) 项，抖动为按到达顺序相邻有效 RTT 差的绝对值 P95。另报 250 ms 内到达数除计划发送数，未回包也计入分母。250 ms 仅供同场对比，未设为游戏达标线。对比的是两端实际代理路径，含本地接入差异，无法单独量出同一会话内首份预支的收益。每版仅一轮，负载为各自饱和而非固定速率。

### 21.3 游戏小包实测

全部正式窗口均按计划发完，重复、内容或来源无效、读到后发现超过截止的计数均为 0。回包数缺口表示在窗口内未收到有效应答，未区分链路丢失和截止后到达。时间单位为 ms。

| 背景负载 | 版本 | 有效回包/计划 | P50 | P95 | P99 | 抖动 P95 | 250 ms 内到达率 | 乱序 |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| 只发小包 | BASE | 295/300 | 181.7 | 356.6 | 552.0 | 60.9 | 85.3% | 9 |
| 只发小包 | Hy2 | 282/300 | 152.8 | 155.7 | 157.3 | 3.9 | 94.0% | 0 |
| 只发小包 | FIX | 296/300 | 183.8 | 210.2 | 421.0 | 13.8 | 95.0% | 3 |
| 四流下载 | BASE | 230/235 | 299.2 | 502.4 | 599.9 | 173.8 | 26.0% | 12 |
| 四流下载 | Hy2 | 227/235 | 195.4 | 286.4 | 355.1 | 34.0 | 87.7% | 0 |
| 四流下载 | FIX | 227/235 | 265.8 | 677.0 | 791.6 | 122.0 | 40.4% | 13 |
| 单流上传 | BASE | 222/235 | 213.3 | 417.4 | 512.5 | 58.9 | 61.7% | 6 |
| 单流上传 | Hy2 | 181/235 | 155.3 | 177.7 | 217.0 | 20.2 | 77.0% | 0 |
| 单流上传 | FIX | 227/235 | 256.7 | 740.2 | 926.8 | 71.5 | 45.1% | 10 |

- **只发小包**时，FIX 的 P95 比 BASE 低 146.4 ms，比 Hy2 高 54.5 ms。FIX 中位数仍比 Hy2 高约 31 ms。此前的四流和上传已停止发起新任务，旧流量仍在排空。该阶段前 6 秒的测试端口双向 IPv4 速率为 BASE 1385、Hy2 19、FIX 194 KiB/s。三者均含游戏包，背景流量不同。无法把这次变化全部归给代码。
- **四流下载**时，FIX 的 P50 降了 33.4 ms，250 ms 内回包从 61 增到 95，但 P95 升了 174.6 ms。**单流上传**时，FIX 多收 5 包，250 ms 内回包却从 145 降到 106，P95 升了 322.7 ms。Hy2 上传少收 54 包，收到的 181 包都在 250 ms 内。只比较成功包 RTT 会低估未交付的影响。
- **冷启动**也要分开看。服务端 BASE / Hy2 / FIX 监听就绪时间依次为 35.07 / 3.39 / 48.38 秒。初始预热的 500 个游戏包分别收回 226 / 458 / 496 个，P95 为 3765 / 608 / 1799 ms。RSS 内部采样超时分别为 10 和 2 次，均在正式窗口前。这些样本没有并入上表。

### 21.4 背景传输和资源

每个 TCP 流预热均有有效数据，接收端完整校验 7 秒。IP 倍率为客户端测试端口双向 IPv4 字节除以 TCP 交付字节，计入并发小包、控制包和跨窗口的在途数据，不能据此推算单个游戏包的流量成本。CPU 为服务端代理在单核上的占用，接收丢弃按同一测试 socket 的采样计数差。整机可用内存为窗口内采样最小值。

| 负载 | 版本 | KiB/s | IP 倍率 | 代理 CPU | 接收丢弃 | 可用 MiB |
|---|---|---:|---:|---:|---:|---:|
| 四流下载 | BASE | 2743 | 1.25 | 84.2% | 0 | 155 |
| 四流下载 | Hy2 | 11602 | 1.08 | 54.4% | 0 | 356 |
| 四流下载 | FIX | 2615 | 1.29 | 81.6% | 0 | 164 |
| 单流上传 | BASE | 997 | 5.50 | 87.4% | 656 | 155 |
| 单流上传 | Hy2 | 5632 | 1.41 | 59.0% | 0 | 356 |
| 单流上传 | FIX | 1289 | 1.74 | 79.0% | 0 | 156 |

- FIX 四流吞吐下降 4.67%，上传提高 29.36%。四流 Jain 公平指数 0.9999 → 0.9479。不能据此认定吞吐稳定或游戏延迟达标。服务端总 CPU 在两版 RSS 的四个窗口均接近整核。FIX 的编译线程在四流和上传各消耗约 2.8 秒 CPU，约占单核的 40%。整轮服务端代理驻留峰值 BASE / Hy2 / FIX 为 249.7 / 45.3 / 233.4 MiB。
- 两版 RSS 启动脚本均把服务端接收上限从 212992 提到 2097152 字节。RSS 接收/发送缓冲实测为 4096 / 416 KiB，Hy2 为 16384 / 16384 KiB。FIX 的上传测试 socket 在计量窗口内未观测到新增丢弃，但开始前一秒采样的接收队列曾达 2339 KiB，开始后第一秒仍有 1657 KiB。零丢弃不能排除排队。
- 结束核对两端所有测试进程、监听和隔离目录均已清理，生产进程标识无变化。接收、发送上限读回分别为 rx-linux 的 67108864 / 67108864 和 vps247 的 212992 / 212992 字节。未调整生产配置，未发布。

### 21.5 结论及复核顺序

**负载下游戏尾延迟未达到 Hy2 水平。** 早先用编码热点计时和吞吐代替交互体验，遗漏了按时交付与短时积压。保留可通过固定时钟复现的首份准入修复，不用本轮混合负载宣称该改动降低了公网延迟。

1. 先区分首次建路和持续游戏。沿用 [Shadowsocks UDP 首包链路](reference/net/socks.md#普通-udp-出口与首包) 的 `SocksUdpUpstream.initUdpFirstDatagramAsync`、`RssUdpFirstSession` 和 `TransportPathManager`。新来源端口可能触发 HELLO 往返。FIX 上传前 50 个有效回包的 P95 约 927 ms，最后 27 个约 209 ms。四流最慢的一段出现在第 51–100 个有效回包，P95 约 792 ms。仅首包建路不足以解释全部抖动。分段按到达顺序取样，不代表等长时间段。
2. 复用同一个游戏 socket 贯穿空载、定速下载、定速上传和排空，再与新建 socket 对照。将首包单列，保留全部未交付样本。先做本地回环，公网另需预算。
3. 本轮内部探针观测的是背景 Native 多路会话，无法直接测出游戏会话的等待。FIX 四流期间服务端探针曾等 57 ms，拥塞控制估算排队最高 539 ms。上传时仍能看到五个流对象，无法归于单一流。先对齐接收队列、编译线程、事件循环和首份实际发送时刻，再决定是否需要调整调度。接收缓冲、限速、冗余和 JVM 参数维持现状。
