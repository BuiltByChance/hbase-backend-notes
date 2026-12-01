# 01　订单的一次更新，在 HBase 里留下了什么？

一笔订单经历了创建、付款和打包。详情接口要读当前状态，客服接口要查前一个状态，会话标记则只保留一小时。用这一行数据可以同时检验 HBase 的寻址、版本、删除和过期规则。

先按[仓库首页](../README.md)启动本地 HBase 2.5.16，再在仓库根目录执行下面的命令。[完整实验](../examples/shell/01-model.hbase)会创建带随机后缀的临时表，逐项比较读回的数据，最后删除该表。成功标志为 `PASS 01-model`。下文的 Ruby 片段也可在同一个 HBase Shell 会话中按顺序执行。

~~~bash
"$HBASE_HOME/bin/hbase" shell -n examples/shell/01-model.hbase </dev/null
~~~

## 怎样找到一个值

`namespace:table` 确定表，省略命名空间会使用 `default`。在一张表内，行键、列族、列限定符和版本时间戳一起定位一个值。例如 `o7 / order / state / 2000` 表示订单 `o7` 的一个状态版本。列族属于表结构，写入时可以直接引入新的限定符。值以字节串保存，编码由读写双方约定。[官方数据模型](https://hbase.apache.org/docs/datamodel/)

~~~ruby
require 'securerandom'
name = "review_manual_model_#{SecureRandom.hex(8)}"
t = create name, {NAME => 'order', VERSIONS => 3}, {NAME => 'session', TTL => 3600, MIN_VERSIONS => 0}
describe name
t.put 'o7', 'order:state', 'new',    1000
t.put 'o7', 'order:state', 'paid',   2000
t.put 'o7', 'order:state', 'packed', 3000
t.put 'o7', 'order:buyer', 'u17'
t.put 'o8', 'order:note', ''
t.get 'o7'
t.get 'o8', 'order:note'
t.get 'o8', 'order:buyer'
~~~

`describe` 列出 `order`、`session` 两个列族。第一个 `get` 返回 `buyer=u17` 和 `state=packed`。第二个返回一个长度为零的值，第三个没有单元格。映射到后端模型时，可以据此区分“用户已清空备注”和“用户从未设置备注”。实验断言对应 `sparse row and latest value`、`empty value exists` 和 `missing qualifier`。

## 同一列能读到哪些版本

版本属于**行中的某一列**。一次普通 `Get` 默认读取每列最新可见版本。列族的 `VERSIONS` 约束可保留的版本数，单次查询的 `VERSIONS` 约束这次要读多少。`TIMERANGE` 对单元格版本时间戳使用左闭右开的毫秒区间。下面用小整数作时间戳，方便辨认边界。实际启用 TTL 的数据通常使用真实毫秒时间。[2.5 Get API](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/Get.html) · [2.5.16 Shell 的 get](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/get.rb)

~~~ruby
hist = {COLUMN => 'order:state', VERSIONS => 10}
t.get 'o7', hist
t.get 'o7', hist.merge(TIMERANGE => [1000, 3000])
t.get 'o7', hist.merge(TIMESTAMP => 2000)
[1, 2, 3, 4].each { |v| t.put 'cap', 'order:state', "v#{v}", v * 1000 }
t.get 'cap', hist
~~~

| 读取 | 按返回顺序核对值 | 原因 |
| --- | --- | --- |
| `o7` 的历史 | `packed, paid, new` | 同一列按版本时间戳降序 |
| `[1000, 3000)` | `paid, new` | 命中下界，排除上界的 `packed` |
| `TIMESTAMP => 2000` | `paid` | 精确选中该时间戳 |
| `cap` 要求十版 | `v4, v3, v2` | 该列族设置的上限是三版 |

如果接口要按**下单日期**列出同一用户的多笔订单，每一笔订单应有自己的行键。把后续订单写成上一笔订单的一个新版本，会让版本上限、过期和删除规则都影响订单的可查询性。下一章会用同一用户的多行记录演示日期查询。

## 删除一版、删除截至某时的历史、删除一行

下面的命令使用上一节 `o7` 的三个版本。每步之后立刻读取，能分别看清三种删除的作用范围。HBase 通过删除标记屏蔽旧值，磁盘文件在后续满足条件的 compaction 中回收。因此本实验用读回结果检验删除语义。[官方删除语义](https://hbase.apache.org/docs/datamodel/) · [2.5.16 Shell 删除实现](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/hbase/table.rb)

~~~ruby
t.delete 'o7', 'order:state', 2000
t.get 'o7', hist                           # packed, new
t.deleteall 'o7', 'order:state', 2500
t.get 'o7', hist                           # packed
t.deleteall 'o7'
t.get 'o7'                                 # 无可见单元格
~~~

第一个命令针对精确版本 `2000`。第二个对指定列覆盖时间戳小于等于 `2500` 的版本，时间戳 `3000` 的 `packed` 保留下来。第三个命令使用当前时间删除整行，本例所有值都落在它覆盖的范围内。

## 一小时 TTL 会不会连订单一起过期

列族 TTL 的单位是秒。这里 `session` 的 `MIN_VERSIONS` 为零，HBase 可以按版本时间戳过滤过期值。同一行的 `order` 列族有自己的保留策略。给两个列族各写入一个时间戳在两小时前的值，再为 `session` 写入一个当前值，无需等待一小时。[官方 TTL 与最少版本数说明](https://hbase.apache.org/docs/regionserver-sizing/#time-to-live-ttl) · [2.5.16 Shell 建表参数](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/create.rb)

~~~ruby
now_ms = java.lang.System.currentTimeMillis
t.put 'ttl', 'session:old', 'expired', now_ms - 7_200_000
t.put 'ttl', 'session:fresh', 'visible', now_ms
t.put 'ttl', 'order:state', 'kept', now_ms - 7_200_000
t.get 'ttl'
~~~

应读到 `session:fresh=visible` 和 `order:state=kept`。若把上游事件发生时间用作版本时间戳，补录两小时前的会话数据就会遇到实验中的 `session:old` 行为。设计审查时应写清楚过期时间从事件发生还是数据入库开始计算。

手动实验结束后，在同一会话清理本次建的表。

~~~ruby
t.close
disable name
drop name
~~~

**复习自测**　假设客服要查 `o7` 在 `2000` 毫秒这一刻写入的状态。在执行删除前，`TIMESTAMP => 2000` 命中 `paid`。只把时间范围写为 `[1000, 2000)` 会读到 `new`。可以先口述为什么，再修改版本查询回放这两种情况。
