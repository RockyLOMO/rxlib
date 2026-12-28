## HybridStream

堆内或 direct buffer。内存超过 `maxMemorySize` 后切到文件。第二个参数是 `directMemory`，不是 null。

- **惰性初始容量（2026-12-28）**：无参 `new HybridStream()` 与 `Serializer.serialize(obj, maxMemorySize, directMemory)` 默认按 `HybridStream.DEFAULT_INITIAL_CAPACITY`（`4096` B）初始化堆缓冲并按需扩容至 `maxMemorySize`（默认 `16 MiB`），避免小对象序列化触发 16 MiB Humongous 分配与 G1/GC 抖动；显式 2/3 参构造 `new HybridStream(maxMemorySize, directMemory)` 保留精确初始容量契约（供 `HttpClientMemoryTest` 校验）。回归见 `HybridStreamTest.defaultConstructorAllocatesSmallInitialBufferKeepingMaxMemoryBoundary`。

## FurySupport / FurySerializer 与缓存执行器

- **`org.rx.io.FurySupport.sharedFuryPool(...)`**：跨线程有界 `FuryPool`（上限 `clamp(CPUs * 2, 4, 32)`，`release` 自动 `reset()`），并静态调用 `org.apache.fury.logging.LoggerFactory.useSlf4jLogging(true)` 统一日志出口，避免 `allowCoreThreadTimeOut` 过期线程反复构造 `Fury` 与刷屏 stdout。调用方：`FurySerializer`、`FuryRemotingCodecFactory`（通过 `FuryCodecSupport.sharedFuryPool`）。
- **`FurySerializer.serializeToBytes` / `deserializeFromBytes`**：直接编码/校验 8 字节帧头并分配精确大小 `byte[]`，绕过 `HybridStream` 与 Netty `ByteBuf` 中转（供 `H2StoreCache`、`EntityDatabaseImpl` 等高频小对象路径使用）。回归见 `FurySerializerTest`。
- **`org.rx.core.cache.MemoryCache.CAFFEINE_EXECUTOR`**：Caffeine 维护与移除回调优先 `Tasks.tryExecute(command)`，在 `GLOBAL` 线程池自提交拒绝或过载时回退调用线程内联执行，防止 `RejectedExecutionException` 与 `policyMap` 泄漏。回归见 `MemoryCacheTest`。

```java
@Test
public void hybridStream() {
    int[] maxSizes = new int[]{35, 70};
    for (int max : maxSizes) {
        HybridStream stream = new HybridStream(max, false);
        testSeekStream(stream);

        long position = stream.getPosition();
        System.out.println(position);
        stream.write(content);
        assert stream.getPosition() == position + content.length && stream.getLength() == stream.getPosition();
        byte[] data = new byte[(int) stream.getLength()];
        stream.setPosition(0L);
        stream.read(data);
        System.out.println(new String(data));
    }
}
```


