# 时间同步模块 (org.rx.net.ntp)

基于网络时间协议（NTP）实现的时间同步服务。

## 核心类介绍

- **`NtpClient`**（`org.rx.net.ntp`）:
  向配置的 NTP 服务器发 UDP 请求并计算偏移。字段默认超时 3000 ms。LI=3、stratum 0、发送或回显时间为 0、来源地址不匹配的包会被丢掉，调用方只看到超时。

- **`NtpPacket`**:
  48 字节堆 `ByteBuf` 编解码（源码注释 RFC 1305 / RFC 4330，请求 VN=3），不是 POJO。

- **`NtpResult` / `NtpClock`**:
  `NtpClient.getTime` 返回可关闭的 `NtpResult`，它持有 retain 过的 `ByteBuf`，用完必须 close。改时钟的类是 `org.rx.core.NtpClock`，不在本包。`app.net.ntp.syncMode` 默认 0，不自动同步；bit 0 打开周期同步，bit 1 会改写 `currentTimeMillis`，该路径依赖 ByteBuddy 和同目录 `rxdaemon-1.0.jar`。`NtpClock.sync()` 使用 `app.net.ntp.timeoutMillis`（`rx.yml` 为 2048），不是 `NtpClient` 字段默认的 3000。默认服务器是 `ntp.aliyun.com`、`ntp.tencent.com`、`cn.pool.ntp.org`。

## 适用场景
- 需要分布式节点在内网中保持高度时间一致性（如分布式锁的超时判断或令牌桶限流算法）。
- 防止服务器本地时钟钟漂造成逻辑异常。
