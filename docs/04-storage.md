# 04 · 一次订单写入会经过哪里

订单状态已经从 `new` 改为 `paid`。客户端应该联系哪个节点？收到 Put 成功响应时，数据已经进 HFile 了吗？下面的实验用一个订单走完整条路径。

从仓库根目录，连接前文的 HBase 2.5.16 单机实例，运行[存储实验](../examples/shell/04-storage.hbase)。

```bash
"$HBASE_HOME/bin/hbase" shell -n examples/shell/04-storage.hbase
```

脚本创建一张随机命名的实验表，结束时删除。正常结束的最后一条实验消息是 `PASS 04-storage`。下文的 `name` 指脚本打印的表名，`d:state` 是订单状态。

## 1. 先定位 Region，再发数据请求

HMaster 负责建表、分配和移动 Region。RegionServer 承载 Region，执行 Get、Put 和 Scan。客户端通过注册表机制找到目录表 `hbase:meta`，查询目标 Region 所在的 RegionServer，随后直连该服务器。Connection 会缓存位置信息，Region 移动后客户端可以重新定位。同一个 standalone JVM 也可以承担多个角色。[官方架构指南](https://hbase.apache.org/docs/architecture/) · [2.5 RegionLocator API](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/RegionLocator.html)

脚本依次执行 `status 'simple'`、`list_regions` 和下面的目录查询。先从 `status` 找到 active master 与 live servers，再从 `list_regions` 读出三个区间和对应服务器。目录查询限定了表名前缀，其中的逗号是 Region 名的一部分。核对三条目录行的 `info:server` 与分配到的主机、端口。时间戳和 Region 标识每次可能不同。

```ruby
scan 'hbase:meta', {ROWPREFIXFILTER => "#{name},", COLUMNS => ['info:server']}
```

建表时的 `SPLITS => ['m', 't']` 指定了两个切分点。Region 的起始键包含在范围内，结束键排除在范围外。首尾的空边界分别表示向前、向后无限延伸。预分区立即生效，尚未写入的键也能定位。脚本调用 `locate_region(name, row)` 并校验返回的起始键。[2.5.16 建表命令](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/create.rb) · [2.5.16 定位命令](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/locate_region.rb)

| 查找的键 | 区间 | 应看到的起始键 |
| --- | --- | --- |
| `l` | 小于 `m` | 空 |
| `m`、`s` | `[m,t)` | `m` |
| `t` | 大于等于 `t` | `t` |

## 2. 写入、可见和生成文件是三个观察点

```mermaid
flowchart LR
    C[客户端] -->|缓存未命中时定位| M["hbase:meta"]
    C -->|Put / Get| R[目标 RegionServer]
    R -->|记录用于恢复的变更| W[WAL]
    R -->|更新目标列族| S[MemStore]
    S -->|flush| F["StoreFile（HFile）"]
    F -->|compaction 合并重写| F2[新 StoreFile]
    F -->|缓存被读取的块| B[BlockCache]
```

对普通同步写入，RegionServer 把变更记录进 WAL，并更新目标列族的 MemStore。成功响应受写入的 durability 约束。WAL 为恢复尚未 flush 的变更保留依据。每个 Region 内每个列族有一个 Store，管理自己的 MemStore 和 StoreFile。flush 把内存中的有序数据写入新的 StoreFile，底层文件采用 HFile 格式。[官方 Regions 指南](https://hbase.apache.org/docs/architecture/regions/) · [2.5 Durability API](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/Durability.html)

实验让一笔写入显式选择 `SYNC_WAL`。脚本用公开的 `Admin.getRegionMetrics` 读取承载 `m` 的 Region 的指标，把观测窗口缩小到一张新表的一个 Region。

| 操作 | 输出中要核对的证据 |
| --- | --- |
| 空表，打印 `empty` | 记录 `memstore`、`storefiles`、`writes` 的基线。空 MemStore 也可能有管理开销。 |
| 写 `m / d:state / 1000 → new`，随即 Get | Get 返回 `new`。在默认配置下，一条小写入通常尚未触发自动 flush。对照写前后的 `writes` 和 `storefiles`。 |
| `flush name`，打印 `after first flush` | 表级 flush 完成后，脚本断言目标 Region 至少有一个 StoreFile。 |

在 JDK 11、HBase 2.5.16 的一次单机实测中，写前为 `storefiles=0 writes=0`。第一次 Get 读到 `new` 时为 `storefiles=0 writes=1`。第一次 flush 后为 `storefiles=1 writes=1`。最后两个值合起来说明同一笔写入在第一个数据文件生成前就已可读。

Get 成功能验证服务端已能返回新值。WAL 同步的含义来自请求选择的策略和 API 契约。该策略把数据同步到底层文件系统实现，实验使用本地文件系统，没有执行断电、WAL 重放或多节点副本恢复测试。[2.5.16 Admin 接口](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-client/src/main/java/org/apache/hadoop/hbase/client/Admin.java) · [2.5 RegionMetrics API](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/RegionMetrics.html)

## 3. 为什么两个 StoreFile 仍然只读到一个状态

读路径会从 MemStore 和相关 StoreFile 合并候选单元格，按版本、时间范围和删除标记等条件生成结果。BlockCache 可以复用已读的 HFile 块。脚本对相同 RowKey 和列写入 `2000 → paid` 并再次 flush。列族配置 `VERSIONS => 1`，两次 Scan 都应只返回 `m / d:state / paid`。[官方 RegionServer 与 BlockCache 指南](https://hbase.apache.org/docs/architecture/regionserver/)

```ruby
scan name, {COLUMNS => ['d:state'], CACHE_BLOCKS => false}
scan name, {COLUMNS => ['d:state'], CACHE_BLOCKS => true}
clear_block_cache name
```

一次性大扫描可关闭将扫描数据块加入缓存的行为，减少挤出热点块的机会。对照两次扫描的值，再看 `clear_block_cache` 输出的本表驱逐统计。对象大小、块类型和缓存配置会影响数字。比较读延迟还需要相同负载下的多次测量。[2.5.16 Scan 参数](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/scan.rb) · [2.5.16 按表清理缓存命令](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/clear_block_cache.rb)

## 4. Compaction 改变文件布局

频繁 flush 会增加读请求需要考虑的文件数。minor compaction 通常选取部分文件合并。major compaction 对一个 Store 中的全部候选文件重写，符合清理条件的旧版本、过期数据或删除标记可以在重写时回收。它会占用后台 I/O。快照仍引用旧文件时，实际磁盘回收还受引用和清理周期影响。[官方 Regions 指南](https://hbase.apache.org/docs/architecture/regions/) · [快照的文件引用](https://hbase.apache.org/docs/operational-management/backup-and-snapshots/)

脚本比较第二次 flush 后和 `major_compact name` 后的 `storefiles`。在默认单机配置下，通常可以看到同一 Store 的两个文件合并成一个。若提交前有多个文件，脚本最多等待 60 秒核对数量下降，最后再 Get，断言结果仍是 `paid`。请求返回只表示已提交，`compaction_state` 的一次采样可能在任务开始前或结束后看到 `NONE`。若等待超时，先查看同次实验输出中的状态和文件数，再检查 RegionServer 日志中的 compaction 调度或异常。[2.5.16 compaction 状态命令](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/compaction_state.rb)

## 合上笔记自测

1. 切分点 `m` 的订单写到哪里？从 `locate_region` 输出中指出它所属的半开区间。
2. Put 已成功，目标 Region 的 StoreFile 数仍为 0，可以读到订单吗？用第一笔 Get 和 `SYNC_WAL` 解释可见性与恢复依据。
3. major compaction 之前旧值已经消失了吗？从默认 Get 的结果只能判断读取时的可见版本，物理文件的变化应看 StoreFile 计数等存储证据。
