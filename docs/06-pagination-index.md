# 06 · 订单接口的游标分页与二级索引

同一份订单有两种读法。一种是查询某用户一天的订单，按行键翻页。另一种是客服拿着全局订单号查详情。这个实验把两种查询放进同一张主表，并让两次写入恰好发生在翻页和建立索引的中间，观察读请求实际拿到什么。

启动首页的单机 HBase，从仓库根目录执行下列命令。脚本为主表和索引表生成本次运行专用的名称，退出前清理两张表。每行 `PASS` 都对应一次实际读回或断言。[完整 Shell 实验](../examples/shell/06-pagination-index.hbase)

```sh
"$HBASE_HOME/bin/hbase" shell -n examples/shell/06-pagination-index.hbase
```

## 用上一页的最后一个完整行键续读

主表按 `用户|日期|三位序号` 排序。对于 `u07` 在 3 月 1 日的订单，查询区间是 `[u07|20250301|, u07|20250302|)`。实验还写入了 3 月 2 日的一行，便于检查右边界。每页读取两行，每次请求都新建并关闭 Scanner。首页包含左边界，后续页把上一页最后一个完整行键传给 `withStartRow(cursor, false)`，保留相同的右边界和排序方向。[HBase 2.5 Scan API](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/Scan.html)

| 次序 | 写入或读请求 | 断言观察的序号 |
| --- | --- | --- |
| 1 | 在同一天写入 `010`、`030`、`050`，请求第一页 | `010, 030`，游标为 `u07|20250301|030` |
| 2 | 在游标前插入 `020`，在游标后插入 `040`，等两个 Put 完成 | 当天已有五行 |
| 3 | 从排他游标继续，随后再请求一次 | 第二页为 `040, 050`，第三页为空 |
| 4 | 从当天区间的开头重新请求第一页 | `010, 020` |

```java
Scan secondPage = new Scan()
        .withStartRow(Bytes.toBytes("u07|20250301|030"), false)
        .withStopRow(Bytes.toBytes("u07|20250302|"), false)
        .setLimit(2);
```

页一、页二拼起来只有四行。游标让第二页跳过已经返回的 `030`；新插入的 `020` 也在其前方，本次遍历不会回头找它。新插入的 `040` 位于游标后方，可以在第二页出现。若接口承诺导出某一时刻的全部订单，需要单独固定输入视图。行键游标只记录读到哪里。使用二进制行键时，令牌需要可逆地保存全部行键字节，并与原查询的用户、日期和方向配套使用。[HBase 扫描与隔离语义](https://hbase.apache.org/acid-semantics/)

## 通过订单号索引做两次 Get

在主表里，三位序号只在当前用户和日期下有意义，客服手里的全局订单号 `ord-23` 无法直接推出对应行键。实验使用第二张表保存指针。索引行键是订单号，列 `i:order_key` 的值是完整的主表行键。这样按订单号查询只需两次点读，代价是每次创建订单要多维护一份映射，并消耗额外存储。[官方指南中的二级索引与替代查询路径](https://hbase.apache.org/docs/regionserver-sizing/#secondary-indexes-and-alternate-query-paths)

| 步骤 | 请求 | 实际返回 |
| --- | --- | --- |
| 第一次 Get | 在索引表按 `ord-23` 读 `i:order_key` | `u07|20250301|030` |
| 第二次 Get | 在主表用这个完整行键读 `d:order_id` | `ord-23` |

脚本的 `lookup` 返回主键和回表读到的订单号，`PASS two Get lookup` 同时核对这两个值。实际详情接口可以用这次主表 Get 一并读取金额、状态等业务列。

## 在双写间隙查询，并重放索引写入

创建 `ord-84` 时，脚本只把订单写到主表的 `u07|20250301|040`，故意略过索引 Put，用确定的执行顺序复现「第一步已提交，第二步还没执行」。按订单号查询得到 `nil`，直接按主键读却得到 `ord-84`。从后端视角，索引暂时查不到订单的现象已经由两次读取区分出来。HBase 的同行原子更新无法把这两张表的写入合并提交。[官方 ACID 语义](https://hbase.apache.org/acid-semantics/) · [第 03 章的跨行校验](03-java-client.md)

补写时从已知主表行读出订单号，用相同索引行键、列、主键值和时间戳重复执行 Put。脚本把列族配置为最多保留三个版本，再主动读取三个版本检验结果。

```ruby
2.times { index.put 'ord-84', 'i:order_key', 'u07|20250301|040', 1_700_000_000_000 }
```

预期 `PASS repaired lookup` 给出 `["u07|20250301|040", "ord-84"]`，`PASS index versions after two repairs` 为 `1`。这个例子假定全局订单号和主键映射不可变。线上恢复还需要知道应补哪一行，例如从持久化事件重放，或从主表扫描重建索引。本例已经知道漏写主键，这让一次断言就能演示修复前后差异。[官方指南中的双写索引](https://hbase.apache.org/docs/regionserver-sizing/#dual-write-secondary-index) · [周期性重建](https://hbase.apache.org/docs/regionserver-sizing/#periodic-update-secondary-index)

**复习自测**　如果第二页错误地把游标设为包含边界，页大小仍为 2，它将返回哪两个序号？把脚本中 `withStartRow` 的第二个参数改成 `true` 重跑，观察 `page 2` 断言返回的 `030, 040`，再恢复代码。解释为什么「读到了 `030` 两次」和「索引表里漏了一笔订单」要分别从扫描边界和跨行写入排查。
