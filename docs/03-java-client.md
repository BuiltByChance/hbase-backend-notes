# 03 · 用 Java 客户端处理订单

一个支付回调可能被投递两次。本章从「按用户查询订单」做到「重放回调后仍只确认一笔支付」。每次运行都会打印实际读回的值并检查断言。固定的订单号、支付号、时间戳便于对照，随机表名让两次运行互不干扰。

## 运行

启动仓库首页的单机 HBase 2.5.16。在能访问该实例的环境准备 JDK 11 和 Maven 3.8+，从仓库根目录执行以下命令。首次构建需要下载 Maven 依赖。[完整 Java 示例](../client/src/main/java/lab/hbase/OrderClientLab.java) · [依赖和启动配置](../client/pom.xml)

```sh
mvn -f client/pom.xml compile exec:exec
```

默认 ZooKeeper 地址为 `localhost:2181`，实验使用独立实例的默认 znode `/hbase`。同一网络下可通过环境变量 `HBASE_ZK_QUORUM` 和 `HBASE_ZK_PORT` 指定主机和端口。客户端还需能解析并连接服务端公布的 Master、RegionServer 地址。若服务运行在容器里，最直接的做法是把下面打出的 JAR 放到 HBase 容器，在该容器里执行第二条命令。

```sh
mvn -f client/pom.xml package
# 将 client/target/hbase-client-lab-1.0.jar 复制到容器的 /tmp 后
HBASE_CLASSPATH=/tmp/hbase-client-lab-1.0.jar "$HBASE_HOME/bin/hbase" lab.hbase.OrderClientLab
```

程序打印本次创建的 `review_java_<UUID>` 表名。实验账号需要该测试集群的建表、读写、禁用及删表权限。运行正常结束会清理本次创建的表。进程被强制终止时，可用 Shell 的 `list` 对照首行日志中的表名，再以这个完整名称依次执行 `disable` 和 `drop`。

## 一个连接服务多个请求

`Connection` 缓存 Region 位置，持有底层 RPC 连接，适合在服务启动时创建并交给多个线程共享。`Table` 和 `Admin` 是轻量句柄，按使用范围获取并关闭，每个线程使用自己的句柄。扫描在提前返回、异常退出时也要关闭 `ResultScanner`，以便回收客户端和服务端的扫描资源。[Connection Javadoc](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/Connection.html) · [ResultScanner Javadoc](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/ResultScanner.html)

**对照实验**　`main` 只调用一次 `ConnectionFactory.createConnection`。它用同一连接取出 `Admin` 建表、用 `Table` 读写订单、用 `BufferedMutator` 批量写入。观察输出从 `Creating lab table ...` 到 `PASS java-client`。随后用 HBase Shell 执行 `exists '刚才打印的完整表名'`，应显示表已不存在。把这个生命周期映射到 Web 服务时，应用关闭时释放共享连接，请求处理完成时释放本次的表句柄。

## 用 Get 查单笔，用有界 Scan 查列表

实验按乱序写入 `u07#002`、`u08#001`、`u07#001`。行键使用 UTF-8，列族是 `d`，状态存在 `d:state`。获取已知订单直接提供完整行键；结果为空时先判断 `Result.isEmpty()`。列投影也会影响结果，行存在但请求的列全都缺失时同样可能返回空结果。[Get Javadoc](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/Get.html) · [Result Javadoc](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/Result.html)

```java
Result found = table.get(new Get(FIRST_ORDER).addColumn(FAMILY, STATE));
Scan scan = new Scan().withStartRow(FIRST_ORDER, true)
        .withStopRow(Bytes.toBytes("u08#001"), false).addColumn(FAMILY, STATE);
```

**读回验证**　`populateAndRead` 打印 `Get u07#001=NEW, u99#001 empty=true`。`scanOrders` 打印 `Scan [u07#001, u07#002]`，顺序按行键字节排列。右边界那一行已经存在，所以它是否出现可以直接验证开闭区间。把 `withStopRow` 最后的参数改成 `true` 再运行，断言会报告实际三行，其中多出 `u08#001`。恢复参数后即可重新通过。[Scan Javadoc](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/Scan.html)

## 将条件判断和同行写入交给服务端

支付条件为订单当前状态等于 `NEW`。如果两个处理线程各自 Get 再 Put，它们都可能先读到旧状态。`CheckAndMutate` 可以在服务端检查当前值并决定是否执行一组同行操作。`RowMutations` 将状态和支付号放到一个原子更新中。下例的 `updates` 包含对同一行的两次 Put，分别设置 `d:state=PAID` 与 `d:payment_id=pay-42`。[CheckAndMutate.Builder](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/CheckAndMutate.Builder.html) · [RowMutations](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/RowMutations.html)

```java
CheckAndMutate payment = CheckAndMutate.newBuilder(FIRST_ORDER)
        .ifEquals(FAMILY, STATE, Bytes.toBytes("NEW")).build(updates);
boolean first = table.checkAndMutate(payment).isSuccess();
boolean replay = table.checkAndMutate(payment).isSuccess();
```

**重放验证**　`payOnce` 两次发送同一业务请求，然后用一次 Get 读两个列。预期 `Payment first=true, replay=false, state=PAID, id=pay-42`。第二次返回 `false` 表示判断当时条件已不成立。若第一次请求超时，之前的提交结果可能未知。读取状态及支付号，匹配相同支付号才可识别本次支付已落库；不同支付号需要作为业务冲突处理。[HBase ACID 语义](https://hbase.apache.org/acid-semantics/)

**跨行验证**　`checkRowBoundary` 把 `u07#001` 和 `u07#002` 的 Put 传给 `RowMutations.of`。2.5.16 在客户端构造时就抛出 `WrongRowIOException`，实验捕获它并输出 `Cross-row RowMutations rejected`。之前初始化数据用的 `Table.put(List<Put>)` 能发送多行，各行分别提交。若维护另一行库存或另一张索引表，调用失败后需要能识别部分成功，并按业务键核对或补偿。[2.5.16 的行键校验实现](https://github.com/apache/hbase/blob/rel/2.5.16/hbase-client/src/main/java/org/apache/hadoop/hbase/client/RowMutations.java) · [HBase ACID 语义](https://hbase.apache.org/acid-semantics/)

## 批量写入、确认与业务重试

`BufferedMutator.mutate` 可以先接收操作进入缓冲，达到条件时异步发给服务端。本例在每批结束后调用 `flush()` 等待该批完成，保留默认异常监听器，让写入失败传播到调用方。读取放在 flush 成功之后，以便确定读回时写入已经完成。如果自定义监听器只记日志，业务层还要另行记录和处理失败的行。[BufferedMutator Javadoc](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/BufferedMutator.html)

| 方法 | 输入与实验动作 | 成功时的可观察结果 |
| --- | --- | --- |
| `bufferedReplay` | 对 `u09#001`、`u09#002` 各写 `d:state=NEW`，flush；以相同行、列、值和时间戳 `1700000000000` 重放整批，再 flush | 两行各打印 `versions=1`。列族允许保留三个版本，读取也请求三个版本，因此结果可以区分重复版本 |
| `replayIncrement` | 对同一缺省计数器 `d:attempts` 发起两次独立的应用层 `incrementColumnValue(..., 1)` | 打印 `Increment first=1, replay=2`。单次递增具有行内原子性，业务层重新发起一次递增仍会改变结果 |

同一事件使用稳定的行键、列、版本时间戳和值，可以把重复 Put 限定在同一逻辑版本。让服务端为每次应用重放分配时间戳则可能产生多个可见版本。在本例的回调里，状态条件与稳定的支付号共同提供了识别重复投递的依据。[Put Javadoc](https://hbase.apache.org/2.5/apidocs/org/apache/hadoop/hbase/client/Put.html) · [HBase ACID 语义](https://hbase.apache.org/acid-semantics/)

## 合上代码复述

1. 为什么 `u08#001` 存在却没出现在扫描结果中？先说出左右边界及其开闭，再写出预期行序。
2. 支付回调超时，重新请求得到 `isSuccess()==false`。还要读哪两个字段，才能判断是同一回调已经成功，还是另一笔支付先完成？
3. 两次 Put 只读出一个版本，两次 Increment 却得到 2。分别说出决定版本身份和计数器新值的输入，并指出在哪一步确认缓冲写已经得到服务端应答。
