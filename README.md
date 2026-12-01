# 后端开发者的 HBase 复习笔记

如果支付回调超时，能不能原样再发一次？如果用户的订单分散在两个 Region，下一页又该从哪里开始？这套笔记从订单详情、列表和支付接口出发，把应用层看到的结果追到 HBase 的存储层。每章都有固定输入、可执行代码、预期结果和自测题。

实验固定使用 **Apache HBase 2.5.16、Hadoop 3 二进制发行包、JDK 11**。服务按 standalone 模式运行，Master、RegionServer 和 ZooKeeper 共用一个 JVM，数据写入本地文件系统。命令和 API 的细节按 2.5 系列 Javadoc、2.5.16 发布标签及实际运行结果核对。[Apache 下载页](https://hbase.apache.org/downloads/) · [官方单机入门](https://hbase.apache.org/docs/getting-started/) · [2.5 公共 API](https://hbase.apache.org/2.5/apidocs/index.html)

## 按问题复习

| 章节 | 合上笔记后，能解释什么 | 运行时核对什么 |
| --- | --- | --- |
| [01 · 模型、版本与生命周期](docs/01-model.md) | 空值和缺列有什么区别？删除一个版本后还能读到什么？ | 三次状态更新；左闭右开的时间范围；不同列族的 TTL |
| [02 · RowKey、范围与过滤](docs/02-rowkey-scan.md) | 怎样把“某用户两天的订单”翻译成扫描边界？分桶后怎样取回列表？ | 终止键被排除；缺列的过滤结果；两桶的返回顺序 |
| [03 · Java 客户端与写入语义](docs/03-java-client.md) | 回调超时后怎么判断是否已经入账？批量写何时得到确认？ | 支付条件更新先成功后失败；重放 Put 和 Increment 的不同结果 |
| [04 · Region 与读写路径](docs/04-storage.md) | Put 返回时数据在哪里？flush 与 compaction 各改变了什么？ | 切分点归属、StoreFile 数、合并前后的同一订单 |
| [05 · 快照恢复与慢查询诊断](docs/05-operations.md) | 怎样读回误改前的状态？两次扫描都只返回一行，为何成本不同？ | 源表与克隆表的值；扫描涉及的 Region 数 |
| [06 · 游标分页与二级索引](docs/06-pagination-index.md) | 翻页中途插入订单会发生什么？只有订单号时怎样回查详情？ | 页间插入的可见性；主表已写、索引缺失及补写后的结果 |

第一次按顺序跑完。再次复习时，从上表挑一个回答不出的业务问题，先写下你预期读到的行键、值或计数，再跑对应章节。每章末尾的自测可以单独回放。

## 启动自己的实验实例

在 **Linux 或 Windows 的 WSL2 Ubuntu** 中进入本仓库根目录。准备好 curl、GNU tar、sha512sum、JDK 11 和 Maven 3.8 或更高版本。在同一 Linux 环境运行服务与客户端，确认本机 2181 端口可供内置 ZooKeeper 使用。Ubuntu 可通过包管理器安装 `openjdk-11-jdk`、`maven` 和 `curl`。先检查 `java -version`、`javac -version` 与 `mvn -version` 显示的 Java 都是 11。

```bash
export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
export PATH="$JAVA_HOME/bin:$PATH"
export HBASE_HOME="$HOME/.cache/hbase-backend-notes/hbase-2.5.16"
bash scripts/install-hbase.sh
(cd "$HBASE_HOME" && bin/start-hbase.sh)
printf "status 'simple'\n" | "$HBASE_HOME/bin/hbase" shell -n
```

安装脚本下载约 355 MiB 的官方归档并核对固定的 SHA-512。如果已经下载同一压缩包，可用 `HBASE_ARCHIVE=/绝对路径/hbase-2.5.16-hadoop3-bin.tar.gz bash scripts/install-hbase.sh` 复用它。验收启动时，`status 'simple'` 应列出活动的 Master 和一个 live server。第一次启动需要等系统表分配完成，Linux 终端或 WSL 会话在实验期间保持打开。[安装脚本](scripts/install-hbase.sh) · [Apache 发行包校验值](https://archive.apache.org/dist/hbase/2.5.16/hbase-2.5.16-hadoop3-bin.tar.gz.sha512) · [发行版单机配置](https://github.com/apache/hbase/blob/rel/2.5.16/conf/hbase-site.xml)

## 验证与停止

从仓库根目录运行一章，或顺序验证全部六章。首次运行 Java 会从 Maven 仓库下载依赖。实验用随机名称创建自己的表和快照，正常结束后清理，可以重复执行。

```bash
# 任选一章
"$HBASE_HOME/bin/hbase" shell -n examples/shell/01-model.hbase </dev/null
mvn -f client/pom.xml compile exec:exec

# 全套验证成功后，最后一行应为 PASS all labs
bash scripts/verify.sh

# 结束本次实验
(cd "$HBASE_HOME" && bin/stop-hbase.sh)
```

**实测记录**　Ubuntu 22.04、OpenJDK 11、Maven 3.9.14 上，整套脚本返回 `PASS all labs`。支付回调第一次更新成功，原样重放返回 `false`；两个同样只返回 `a1` 的 Scan 分别访问 2 个和 1 个 Region。各章给出了相应的输入和对照条件。

如果启动检查出现 `/hbase/master` 不存在，先用 `"$JAVA_HOME/bin/jps" -l` 确认 HMaster 进程，再查看 `$HBASE_HOME/logs/` 中 master 的日志，待初始化后重试。若 Java 能连接 ZooKeeper 却读不到表，检查客户端能否解析并访问服务端公布的 RegionServer 主机名。验证脚本会在第一个失败的实验停下，各章首页都有单独重跑的命令。[验证脚本](scripts/verify.sh) · [官方排障指南](https://hbase.apache.org/docs/troubleshooting/)
