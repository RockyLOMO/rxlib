# RSS 公网测试入口

`bench30.py` 保留[计划](../../docs/plan/20261227-rss-transport-performance-and-udp-reliability-plan.md)中的文件名。本轮使用单次 600 秒上限，包含启动、停止和 15 秒排空。网络为公网实况，禁止在共享主机注入丢包或修改内核、生产进程和防火墙。

## 离线检查

```powershell
python.exe -B -m unittest discover -s tools/rss -p test_bench30.py
python.exe -B tools/rss/bench30.py --manifest manifest.json --driver lab.py --dry-run
```

实跑将 `--dry-run` 替换为 `--max-seconds 600`。仅加载操作者显式提供且摘要匹配的可信实验环境适配器。清单、凭据、主机配置和原始记录留在本机，仓库不提供可直连生产机的配置。

- 清单包含 `runId`、`budget`、`isolated`、`ports.client/server`、`reserved`、`artifacts[OLD|BASE|FIX|H][client|server].path/sha256`、`upstreams[direct|udp2raw|mixed]`、`driverSha256`。时间表见 `WAN`，每个版本的槽位按绝对结束时间截断。
- 适配器提供 `Driver.preflight(manifest)` 校验双端摘要、监听冲突、健康状态与环境，`slot(index, version, link, deadline, sample)` 仅在剩余预算内运行指定组，`cleanup()` 关闭自有子进程并返回按角色记录的 `busy`、`intact` 和故障。适配器必须给远端设置独立硬截止、失联退出和健康监控。调度器无法中断阻塞中的第三方函数。
- `sample(**fields)` 写入本地 JSONL。流记录提供 `direction`、各流校验字节 `flows`、`seconds`、服务端 CPU 秒 `cpu` 和单侧双向 IP 字节 `wire`。UDP 记录提供 `kind=udp`、`size`、`planned`、`received`。缺失计量传入 null 并记录原因。
- `traffic.serve` 只在回环处理 64 KiB 序号块，`transfer` 使用适配器现有的 SOCKS5 或 Shadowsocks 流。上传只计接收端校验并返回序号的块。混载 `udp_round` 使用每轮独立 socket、轮号和包序号，无预发。适配器负责验证封装及回包来源，`test_bench30.py` 覆盖分母、时限、异常退出与内容校验。
- 输出目录为清单同级的 `runId`，包含 `started` 标记和五份记录。启动标记存在时禁止重跑。
