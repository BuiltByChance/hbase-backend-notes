# 05 · 恢复一行订单，并解释一次慢查询

业务问了两个问题，“误改前订单是什么状态？”“只返回一行的查询为什么还会慢？”从仓库根目录运行[运维实验](../examples/shell/05-operations.hbase)，一次完成快照取证和扫描范围对照。

```bash
"$HBASE_HOME/bin/hbase" shell -n examples/shell/05-operations.hbase
```

脚本打印本次运行专用的源表、克隆表与快照名，结束时依次清理克隆、快照和源表。成功标志为 `PASS 05-operations`。两个 Region 共存于同一个单机实例，两个操作都对真实 HBase 数据执行。

## 1. 用 snapshot 和 clone 读取修改前的版本

快照记录表的元数据和所引用的 HFile。在线快照默认会 flush 内存数据，克隆据此建立另一张可写的表。此时底层文件可共享，后续对源表和克隆表的写入各自独立。在线快照过程中并发写入可能落在不同 Region 的不同捕获时刻。为了得到可重复的结果，本实验等 `snapshot` 返回后才写下一笔。[官方 Backup & Snapshots 指南](https://hbase.apache.org/docs/operational-management/backup-and-snapshots/) · [2.5.16 snapshot 命令](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/snapshot.rb)

| 顺序 | 在实验表上执行的操作 | 验证 |
| --- | --- | --- |
| 1 | 写入 `a1 → new`、`z1 → new`，执行 `snapshot source_name, snap` | `list_snapshots` 按本次快照全名列出一项。 |
| 2 | 修改源表 `a1 → paid`，执行 `clone_snapshot snap, copy_name` | 同一行 `a1`，源表读取 `paid`，克隆表读取 `new`。 |
| 3 | 修改克隆表 `a1 → rechecked`，再读两表 | 克隆表读取 `rechecked`，源表仍读到 `paid`。 |

脚本直接比较单元格的字节值，一项不符合就报错退出。排查误改时可以在克隆表读取少数受影响的行，核对业务时间和主键，再决定是否回写。只持有本集群快照时，恢复仍依赖原来的文件系统。异地恢复需要把快照引用的文件连同元数据导出到独立存储。[2.5.16 clone_snapshot 命令](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/clone_snapshot.rb) · [官方快照导出说明](https://hbase.apache.org/docs/operational-management/backup-and-snapshots/)

## 2. 查询只返回一行，实际访问几个 Region

源表按 `m` 切成两个 Region。把 `a1`、`z1` 视为属于租户 a、z 的订单。源表此时只有 `a1` 为 `paid`。先看 `status 'simple'` 确认有活动的服务节点，再用 `list_regions` 核对两个键区间。读请求慢时，先把单次扫描涉及的 Region 和返回的行分开计数。[官方监控指南](https://hbase.apache.org/docs/operational-management/metrics-and-monitoring/) · [2.5.16 Region 列举命令](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/list_regions.rb)

```ruby
opts = {COLUMNS => ['d:state'], FILTER => "ValueFilter(=, 'binary:paid')",
        METRICS => ['REGIONS_SCANNED', 'ROWS_SCANNED', 'ROWS_FILTERED', 'RPC_CALLS']}
scan source_name, opts.dup
scan source_name, opts.merge(STARTROW => 'a', STOPROW => 'b')
```

| 观察项 | 全表找已支付订单 | 只找租户 a 的已支付订单 |
| --- | --- | --- |
| 返回的行 | `a1` | `a1` |
| 默认配置下的 `REGIONS_SCANNED` | 2 | 1 |
| 本次单机实测 `ROWS_SCANNED / ROWS_FILTERED / RPC_CALLS` | `2 / 1 / 2` | `1 / 0 / 1` |
| 服务端需要检查的数据 | 遇到 `a1` 和 `z1`，后者的唯一一列被过滤 | 键范围已排除 `z1` |

检查 Shell 输出中的 `ROWS_SCANNED`、`ROWS_FILTERED` 和 `RPC_CALLS`，把它们与返回行数对照。RPC 数还受 scanner 打开、后续拉取、重试和客户端配置影响。两次查询返回相同结果，是因为本样本恰好只有租户 a 有已支付订单。将租户 z 的订单改为 `paid` 后，两种查询的业务含义就会体现在结果里。只有请求本身限定了租户，才能加上该范围。[2.5.16 Scan 命令与指标参数](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/scan.rb) · [2.5.16 ScanMetrics](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-client/src/main/java/org/apache/hadoop/hbase/client/metrics/ScanMetrics.java)

## 3. 写请求变慢时，先缩小观察范围

复用[上一章的存储实验](04-storage.md)。它已经在写前、写后、flush 后和 compaction 后，对接收 `m` 的 Region 采样，适合练习读取计数器。

```bash
"$HBASE_HOME/bin/hbase" shell -n examples/shell/04-storage.hbase
```

1. 找 `empty` 和 `after SYNC_WAL put`，比较 `writes`。这是该 Region 的累计写请求数。生产采样需要同一 Region、同一时间窗，排除迁移和计数重置，再用增量除以时长计算速率。
2. 找 `after first flush` 与 `after second flush`，比较 `storefiles` 和 `memstore`。把文件数随 flush 增加、合并后下降的过程对应到后台 I/O。线上若出现文件数持续增加，再核对所在 RegionServer 的 `compactionQueueLength` 及磁盘耗时。
3. 当客户端已报告超时，先用 RowKey 定位 Region，确认超时集中在该范围还是多个 RegionServer。WAL 同步、flush/compaction 和 RPC 排队都会消耗时间，需在同一时间窗比对服务端指标与应用侧延迟。单机两行数据的 Shell 耗时只适合验证命令和语义。[2.5 RegionMetrics 字段](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/RegionMetrics.html) · [官方监控指标](https://hbase.apache.org/docs/operational-management/metrics-and-monitoring/)

## 合上笔记自测

1. 克隆表创建在源表改成 `paid` 之后，为什么能读到 `new`？指出时间线中真正决定内容的步骤。
2. 快照建立后若仍长期占盘，哪个引用需要检查？从快照持有的 HFile 和文件清理条件说明原因。
3. 两次 Scan 都返回了 `a1`，该看哪个计数判断访问范围？用 `REGIONS_SCANNED` 对照切分点，再用 `ROWS_SCANNED` 解释服务端工作量。
