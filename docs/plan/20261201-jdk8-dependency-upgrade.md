# JDK 8 依赖升级核验记录（2026-12-01）

基线 `2.22.8-SNAPSHOT`，本地 `master`，未推送、未发布、未打 tag、未合并远端。MySQL 驱动按要求保持 `mysql:mysql-connector-java:5.1.49`。

## 环境

- JDK：Temurin `1.8.0_514`（`D:\home\.app\scoop\apps\temurin8-jdk\current`）。Maven 3.10.2 的 JVM 也是这套 JDK 8。
- Maven：Apache Maven 3.10.2。未迁移 Maven 4。计划里的 3.9.x 未改成本机已验证的 3.10.2。
- OS：Windows 10 amd64，时区 Asia/Singapore，默认编码 GBK。
- JDK 17/21 的 `--release 8` 编译未跑。

## 已落地版本

| 项 | 结果 |
| --- | --- |
| JUnit / JMH / Mockito | 5.14.4 / 1.37 / mockito-inline 4.11.0 |
| compiler / surefire / javadoc / source / jar / assembly | 3.14.1 / 3.5.4 / 3.12.0 / 3.4.0 / 3.4.2 / 3.7.1 |
| gpg / release / central-publishing | 3.2.8 / 3.3.1 / 0.10.0 |
| Commons Lang / Collections / IO、Guava | 3.20.0 / 4.5.0 / 2.22.0 / 33.8.0-jre |
| SLF4J / Logback / jcl-over-slf4j | 2.0.19 / 1.3.15 / 2.0.19（桥接，不是第二个 provider） |
| lz4-java / fastjson2 | 1.11.4 / 2.0.66 |
| POI / Druid | 5.5.1 / 1.2.28 |
| AspectJ weaver / Byte Buddy / SSHD / Redisson | 1.9.22.1 / 1.18.8 / 2.18.0 / 4.8.0 |
| Netty | 保持 4.2.21.Final，根 POM 导入 `netty-bom` |
| 编译 | `maven.compiler.release=8`。JDK 8 日志为 `javac [debug release 8]` |

## 保持不动

- Spring Boot 2.5.15、Spring Framework 5.3.27。仓库没有 `SpringApplication` 启动路径。Boot 2.7.18 的 `LogbackLoggingSystem` 仍依赖旧 `StaticLoggerBinder`（spring-boot#34708），且导入 `spring-boot-dependencies` 会改写 Netty、日志和 Jackson。不设置全局 `LoggingSystem=none`，不迁 Jakarta。
- MySQL 5.1.49。旧驱动风险保留，未改坐标、URL、TLS。
- caffeine 2.9.3、H2 2.2.224、geoip2 2.17.0、fury 0.10.3、fastutil 8.5.18、servlet-api 4.0.1、HikariCP 4.0.3、jakarta.mail 1.6.8、ahocorasick 0.3.1、lombok 1.18.46、oss-parent 9。
- 已删除 rxlib POM 里注释掉的 `bcprov.version` 和 zip4j 坐标。Shadowsocks 仍走 JDK/JCE，未重新启用 BouncyCastle。

## 本地提交

依赖升级从 `b7350184` 到 `b64c1a41`，每批一次提交。回滚时按 SHA 单独 revert，不要跳过测试或用全局 exclusion 掩盖失败。

| SHA | 说明 |
| --- | --- |
| `b7350184` | Netty BOM 对齐，清理无引用的注释依赖 |
| `1fc5e9f5` | compiler、测试工具和普通打包插件 |
| `fa487a42` | GPG、Release、Central Publishing；去掉 SCM 1.10.0 覆盖 |
| `64e731d8` | Commons 与 Guava |
| `e0f0064b` | SLF4J 与 Logback，并管理 jcl-over-slf4j |
| `6962d37d` | lz4-java 1.11.4 |
| `eca1f357` | fastjson2 2.0.66 |
| `e049a1de` | POI 与 Druid |
| `54c80575` | AspectJ weaver |
| `fe4c4073` | Byte Buddy |
| `deb44b63` | Apache SSHD |
| `b64c1a41` | Redisson 4.8.0；Netty 仍解析为 4.2.21.Final，Fury 仍为 0.10.3 |
| `bf9f8c89` | Workflow 按功能前缀改名 |

## 已执行的验证

- 2026-12-01 17:16，JDK 8 定向测试 `BUILD SUCCESS`。rxlib 34 个测试、0 失败、0 跳过：`AsyncTraceTest` 6、`ForkJoinTraceAgentTest` 4、`FurySerializerTest` 5、`TransportCoreTest` 10、`UdpCompressTest` 7、`SpringConfigTraceContextTest` 2。rxlib-x `TestJdbc` 1 个通过。该次 `TestJdbc` 不访问真实数据库。
- 更早定向通过：`LinqTest` 13、`BytesCompatibilityTest` 1、`HybridStreamTest` 10、`SysCallLogTest` 5、`WheelTimerTraceIdTest` 3、`TestUtil#pinyin` 1。
- 主 JAR manifest 保留 `Premain-Class` / `Agent-Class` `org.rx.core.AsyncTraceAgent`，`Can-Redefine-Classes` 与 `Can-Retransform-Classes` 为 true，`Build-Jdk-Spec: 1.8`，`Created-By: Maven JAR Plugin 3.4.2`。抽查 class major 为 52。sources JAR 已生成。
- Central Publishing 0.10.0 在 JDK 8 上加载（`Installing Central Publishing features`）。`release:prepare -DdryRun=true -DpushChanges=false` 在临时 worktree 完成，未提交、未打 tag、未推送。
- Redisson 4.8.0 带入的 Spring 6、Fory、lz4 为 provided/optional，依赖树中未出现第二份。Byte Buddy 只剩 1.18.8。

## 未完成，不能记为完整通过

- 未跑根 reactor `clean verify`。完整测试会执行 `TestUtil.email`。该测试经本机代理连接 `smtp.gmail.com:1080`，返回 `Got bad greeting ... response: [EOF]`。这是外部 SMTP，不是本轮依赖回归；测试保留，未改邮件实现。
- 未跑 SOCKS、Shadowsocks、RRP、Remoting、DNS 等长网络集成测试，也未做单核 768 MiB 的 plain/daily/weak/game A/B。
- 未保存 before/after effective POM 文件。依赖树只留在当次 Maven 日志。
- 未做 OSV/CVE 库扫描，不编造 CVE 编号。Logback 1.3、Spring 5.3 / Boot 2.5、MySQL Connector/J 5.1 都已停止 JDK 8 维护线的完整安全更新，残余风险仍在。
- `TestJdbc` 启动时出现一次 `Log4j API could not find a logging provider`，随后 Logback 1.3.15 仍完成配置，测试通过。未见第二个 SLF4J provider。
