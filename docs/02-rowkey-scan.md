# 02　怎样让订单列表只扫描需要的行？

接口 `GET /users/u07/orders` 接收日期范围和可选状态。先用用户和日期确定一段行键，再用状态决定哪些候选行需要返回。观察第一个不在范围内的订单，比只看命中行更容易检验边界。

在仓库根目录运行[完整实验](../examples/shell/02-rowkey-scan.hbase)。脚本创建临时表、写入样本、校验结果并清理，最后输出 `PASS 02-rowkey-scan`。也可以在同一 HBase Shell 会话按以下小节手动执行。

~~~bash
"$HBASE_HOME/bin/hbase" shell -n examples/shell/02-rowkey-scan.hbase </dev/null
~~~

## 先确定比较的字节

HBase 按行键的字节字典序遍历行。文本 `10` 的首字节是字符 `1`，排在 `2` 前面。本例约定用户编码为受限 ASCII 串，日期统一为 `YYYYMMDD`，同一天的编号为三位非负十进制数。各段禁止包含分隔符 `|`，编码端与查询端共享这一约定。如果编号可能超过 999，应在上线前选定足够宽的编码。[官方 RowKey 设计](https://hbase.apache.org/docs/regionserver-sizing/#rowkey-design)

~~~ruby
require 'securerandom'
name = "review_manual_keys_#{SecureRandom.hex(8)}"
t = create name, 'd', SPLITS => ['1|']
%w[2 10].each { |n| t.put "txt|#{n}", 'd:id', n }
t.scan ROWPREFIXFILTER => 'txt|'
~~~

先写 `2` 再写 `10`，读取顺序仍是 `txt|10`、`txt|2`。接下来用定宽编号，同一用户、同一天的 `002` 会排在 `010` 前。建表时的预分区留到最后一个实验观察。

## 从接口参数推导起止键

将行键写作 `用户|日期|日内编号`，相同用户的订单相邻。五条样本特意包含终止日期、另一个用户和缺少状态的订单。

~~~ruby
orders = [
  ['u07|20250301|002', 'paid', '90'],
  ['u07|20250301|010', 'open', '50'],
  ['u07|20250302|003', nil,    '80'],
  ['u07|20250303|004', 'paid', '40'],
  ['u08|20250301|001', 'paid', '20']
]
orders.each do |key, state, amount|
  t.put key, 'd:amount', amount
  t.put key, 'd:state', state if state
end

bounds = {STARTROW => 'u07|20250301|', STOPROW => 'u07|20250303|'}
t.scan bounds
t.scan STARTROW => 'u07|20250301|002', STOPROW => 'u07|20250301|010'
t.scan ROWPREFIXFILTER => 'u07|'
~~~

| 用户请求 | 应返回的行（依次） | 可检查的边界 |
| --- | --- | --- |
| u07 在 3 月 1、2 日的订单 | 3 月 1 日的 `002`、`010`，3 月 2 日的 `003` | 3 月 3 日与 u08 都在区间外 |
| 两个已存在的完整键作起止 | 只有 3 月 1 日的 `002` | `STARTROW` 包含，`STOPROW` 排除 |
| u07 的全部订单 | 上述三行，加 3 月 3 日的 `004` | 前缀末尾的分隔符界定用户字段 |

单独使用 `ROWPREFIXFILTER` 可让 Shell 为前缀构造起止键。2.5.16 实现会用它重设 Scan 的边界，因此同一请求应在“明确起止键”和“整个前缀”间选一种。本例用下一个自然日作排他上界，避免猜测日内最后一个编号。[2.5 Scan API](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/Scan.html) · [2.5.16 Shell 扫描实现](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/hbase/table.rb)

## 返回金额列，或者在给定范围内筛选已支付订单

投影决定返回哪些列。`SingleColumnValueFilter` 检查指定列，据此保留或丢弃整行。过滤器在 RegionServer 上执行，仍需检查落在行键范围内的候选数据。这个接口的成本首先取决于 `bounds` 覆盖了多少订单。[2.5 SingleColumnValueFilter API](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/filter/SingleColumnValueFilter.html)

~~~ruby
t.scan bounds.merge(COLUMNS => ['d:amount'])
cols = {COLUMNS => ['d:amount', 'd:state']}
paid = "SingleColumnValueFilter('d','state',=,'binary:paid',true,true)"
t.scan bounds.merge(cols).merge(FILTER => paid)
default_missing = "SingleColumnValueFilter('d','state',=,'binary:paid')"
t.scan bounds.merge(cols).merge(FILTER => default_missing)
~~~

第一遍返回三行，每行只有 `d:amount`。第二遍只返回 `u07|20250301|002`，该行的状态与金额都在结果中。`true,true` 依次表示“缺列就过滤”和“只比较最新版本”。第三遍省略这两个参数，此时“缺列就过滤”默认为 `false`，3 月 2 日那条缺状态的订单也会返回。查询指定投影时，应把被检查的 `d:state` 放入投影，才能让比较器读到它。[2.5.16 过滤器的六个参数及默认值](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-client/src/main/java/org/apache/hadoop/hbase/filter/SingleColumnValueFilter.java)

## 分桶会改变写入位置，也会改变读取次数

一个大客户连续写入当天的新订单时，前面的行键会把请求集中在很窄的一段。用 `订单编号 % 2` 作为首段可以把这个客户的四笔订单放在预分的两个 Region 中。同一个编号总能算出同一个桶，知道完整业务键的点查仍可直接定位。要求“这个客户全天的订单”时，客户端要为每个桶各扫一次，再按原业务顺序合并。[官方热点与哈希前缀设计](https://hbase.apache.org/docs/regionserver-sizing/#hotspotting) · [2.5.16 预分区建表命令](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-shell/src/main/ruby/shell/commands/create.rb)

~~~ruby
(1..4).each do |id|
  key = format('%d|u09|20250301|%03d', id % 2, id)
  t.put key, 'd:id', id.to_s
end
list_regions name, {}, ['START_KEY', 'END_KEY']
t.scan ROWPREFIXFILTER => '0|u09|20250301|'
t.scan ROWPREFIXFILTER => '1|u09|20250301|'
~~~

Region 表中 `1|` 同时是前一区间的排他上界和后一区间的包含下界，首尾的空键表示无界。桶 0 返回编号 `002,004`，桶 1 返回 `001,003`，直接拼接的结果就会乱序。脚本提取四个定宽编号，排序后断言 `001,002,003,004`。生产列表分页可用有序多路归并，并分别记录各桶读取位置。若按“用户编号”取模，同一大客户仍落在一个桶。单机实验可以检验区间分布和读取次数，多 RegionServer 的吞吐收益需要实际负载测试。

手动实验结束后清理本次建的表。

~~~ruby
t.close
disable name
drop name
~~~

**复习自测**　要查询所有用户在 3 月 2 日的订单，`日期` 前面的 `用户` 已未知。现有键能按用户分别扫，这个条件没有一个既紧凑又覆盖所有用户的连续键区间。可用上面的五条样本把“用户优先”和“日期优先”的键分别排序，再指出各自支持的连续区间。
