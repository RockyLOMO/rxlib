# RSS 公网测试入口

`bench30.py` 保留[计划](../../docs/plan/20261227-rss-transport-performance-and-udp-reliability-plan.md)中的文件名。常规对照 600 秒，游戏专项 300 秒，均包含启动、停止和排空。网络为公网实况。不得注入丢包或改动生产进程、防火墙。仅在已获授权时验证 RSS 自带的网络调优，记录并恢复原值。

## 离线检查

```powershell
python.exe -B -m unittest discover -s tools/rss -p test_bench30.py
python.exe -B tools/rss/bench30.py --manifest manifest.json --driver lab.py --dry-run
```

实跑去掉 `--dry-run`，明确指定对应的 `--max-seconds`。仅加载操作者显式提供且摘要匹配的可信实验环境适配器。清单、凭据、主机配置和原始记录留在本机，仓库不提供可直连生产机的配置。

## 游戏延迟专项

清单使用 `schedule="game"`、`budget=300`，预检和实跑都加 `--max-seconds 300`。使用单个 direct 上游。BASE、H、FIX 分别在第 112、180、292 秒截止，最后 8 秒排空。各槽只运行一版。见 `test_bench30.py` 对超时跳槽和清理的覆盖。

适配器用 `traffic.udp_round(port, encode, decode, 128, count, deadline, interval=.02)` 按目标 50 Hz 采样，保留默认间隔 10 ms 供原场景使用。每轮返回唯一有效回包的毫秒 RTT 及独立的丢失、重复、错序、校验失败和超时信息。分开报告空闲与四流下载、上传负载下的延迟分位数和实际交付数，禁止把未执行的窗口视为零延迟。并发吞吐仍用 `traffic.window` 的接收端校验统计。

- 清单包含 `runId`、`budget`、`isolated`、`ports.client/server`、`reserved`、`artifacts[版本][client|server].path/sha256`、`upstreams[链路]`、`driverSha256`。省略 `schedule` 或选择 `wan` 时沿用 `WAN` 历史时间表，需准备 OLD、BASE、FIX、H 四版与 direct、udp2raw、mixed 三条链路。每个槽位按绝对结束时间截断。
- 适配器提供 `Driver.preflight(manifest)` 校验双端摘要、监听冲突、健康状态与环境，`slot(index, version, link, deadline, sample)` 仅在剩余预算内运行指定组，`cleanup()` 关闭自有子进程并返回按角色记录的 `busy`、`intact` 和故障。适配器必须给远端设置独立硬截止、失联退出和健康监控。调度器无法中断阻塞中的第三方函数。
- 每个节点在预热前把同一次 `ss -Hlnutp` 输出传给 `traffic.listeners_ready(text, required)`。适配器按代理的各个监听项生成 `(proto, port, proxy.pid)`，服务端另加 `("tcp", 18080, sink.pid)`。所有项的协议、监听状态、本地端口和所属 PID 均匹配才上报就绪，避免 Hy2 已启动而回环目标尚未监听。空清单或缺失 PID 均不能通过。离线覆盖见 `test_proxy_and_sink_must_both_listen_with_their_own_pids`。
- `sample(**fields)` 写入本地 JSONL。流记录提供 `direction`、各流校验字节 `flows`、`seconds`、服务端 CPU 秒 `cpu` 和单侧双向 IP 字节 `wire`。UDP 记录提供 `kind=udp`、`size`、`planned`、`received`。缺失计量传入 null 并记录原因。
- `traffic.serve` 只在回环处理 64 KiB 序号块。历史 `transfer` 使用适配器现有的 SOCKS5 或 Shadowsocks 流，上传只计截止前客户端收到校验回执的块。混载 `udp_round` 使用每轮独立 socket、轮号和包序号，无预发。适配器负责验证封装及回包来源，`test_bench30.py` 覆盖分母、时限、异常退出与内容校验。
- 输出目录为清单同级的 `runId`，包含 `started` 标记和五份记录。启动标记存在时禁止重跑。

## 四流专项

清单设置 `"schedule": "four"`，仅使用 `upstreams.direct`。单次 600 秒窗口按 OLD [0, 165)、BASE [165, 330)、FIX [330, 495)、Hy2 [495, 585) 串行执行，最后 [585, 600) 停发排空。沿用下文的 `traffic.window`，每组适配器只调用一次 `direction="four"`。四路下载各自复用同一连接，统一预热 12 秒后正式测量 60 秒。启动过慢、预热或测量时间不足、任一流缺失终态均标记为无效，保留原始记录，不顺延或补跑。

## 优化前后与 Hy2 对照

清单设置 `"schedule": "compare"`，传输档位仍由独立的 `profile` 指定。该模式只需 BASE、H、FIX 三组双端制品和单一 `upstreams.direct`。与历史时间表共用摘要校验、隔离检查、一次性启动标记和绝对截止。

| 槽位 | 预算区间（秒） | 内容 |
| --- | --- | --- |
| 0 | [0, 205) | BASE 直连 |
| 1 | [205, 380) | Hy2 直连 |
| 2 | [380, 585) | FIX 直连 |
| 3 | [585, 600) | 停发与排空 |

两端部署同版 `traffic.py`。服务端继续调用 `traffic.serve(seed, port)`。适配器在客户端预先生成 `data = traffic.blocks(seed)`，按方向分别在预热开始时调用以下接口。

```python
traffic.window(open_stream, seed, data, direction, begin, end, server_offset)
```

- `open_stream(timeout)` 返回已连接的流，支持 `sendall`、`recv`、`close`，底层 socket 为流自身或其 `.sock`。方向为 `download`、`upload`、`four`（四路下载）。每流建连一次，持续传输带递增序号的块，预热和正式测量复用同一连接。不同方向间预留排空时间。
- `begin`、`end` 使用客户端单调时钟的绝对秒数。适配器取 `server_offset = server_clock - client_clock`，记录校时不确定性。客户端把换算后的窗口随请求传到服务端。三个版本采用相同预热时长和正式时长。剩余预算不足时记录缺测，不延时补跑。
- 每个完整块以**接收端**校验完成时间归属。早于 `begin` 仅计预热，在 `[begin,end)` 内计有效字节，迟到或未完成的块不计入。下载以客户端为准，上传以服务端为准。窗口上传没有逐块应用回执，和历史上传数据分开列示。截止时看门狗主动中断阻塞读写。
- 适配器转发两端 stdout 的 JSON 行。接收端按秒输出 `kind=progress`，结束输出 `kind=verified`。按槽位、方向和从 0 开始的 `flow` 编号关联，每流只取一次终态的累计 `bytes`，`warmBytes` 单列。发送端异常另报 `kind=send_error`。发现 `error=CORRUPT` 立即停测。预热缺失、提前失败、终态丢失均需标记，保留已收到的进度，不当作合格样本。
- 记录中的 `stamp`、`begin` 和 `end` 属于输出端单调时钟，`elapsed` 为正式测量内已过秒数。适配器按角色换算时刻后对齐服务端 CPU 和客户端线流量，按共同 `end - begin` 汇总 `flows`。调度器 `ms` 仅表示记录写入时间。
