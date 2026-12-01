## 顺序

### Snowflake

处理了时钟回拨的情况

```java
@Test
public void snowflake() {
    Set<Long> set = new HashSet<>();
    int len = 1 << 12;
    System.out.println(len);
    Snowflake snowflake = Snowflake.DEFAULT;
    for (int i = 0; i < len; i++) {
        Tasks.run(() -> {
            assert set.add(snowflake.nextId());
        });
    }
}
```

### ULID

`org.rx.bean.ULID` 是 16 字节标识。`randomULID()` 和 `newULID(name, timestamp)` 把毫秒写入前 48 bit，后 80 bit 分别是安全随机或名字的 MD5。`nameULID(name)` 是整段 MD5，不写生成时间。`compareTo` 只比时间戳，同一毫秒内不同随机段会判为相等；`equals` 比较全部 16 字节。没有 `App.orderedUUID`。

## 随机

### CRC64

When using murmurHash3 128-bits, the x86 and x64 versions do not produce the same values. 故采用CRC64.

CRC64碰撞率低([详见](https://blog.csdn.net/huangyueranbbc/article/details/84393060))，自测2亿数据量没有碰撞，就算有碰撞那概率比写bug的概率还低～

```java
@Test
public void codec() {
    EntityDatabase db = EntityDatabase.DEFAULT;
    db.createMapping(CollisionEntity.class);
    db.dropMapping(CollisionEntity.class);
    db.createMapping(CollisionEntity.class);
    int c = 200000000;
    AtomicInteger collision = new AtomicInteger();
    invoke("codec", i -> {
        long id = CrcModel.CRC64_ECMA_182.getCRC((UUID.randomUUID().toString() + i).getBytes(StandardCharsets.UTF_8)).getCrc();
        CollisionEntity po = db.findById(CollisionEntity.class, id);
        if (po != null) {
            log.warn("collision: {}", collision.incrementAndGet());
            return;
        }
        po = new CollisionEntity();
        po.setId(id);
        db.save(po, true);
    }, c);
    assert db.count(new EntityQueryLambda<>(CollisionEntity.class)) == c;
}
```

