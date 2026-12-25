---

这个系列写到第14篇，终于到了收官的节点。前面十几篇从安装部署、数据类型、Spring Boot集成、主从集群一路聊过来，把架构层面的东西都过了个遍，但这篇才是真正决定Redis生产质量的关键——调优和排障。后台经常有读者问我同一个问题：为什么测试环境跑得好好的Redis，一上线就各种卡顿、连接超时、内存飙升。其实答案往往不在Redis本身，而在于你有没有建立一套针对内存、阻塞、复制的观察方法和治理手段。这篇文章把我自己在生产环境压过、踩过、修过的经验，按主题整理成几个大块，争取给准备上生产或者正在排障的你一个全景式的参考。

## 1. 生产调优的四个主战场：先搞清楚资源从哪省

调优这件事，最忌讳一上来就翻配置文件愣调。你得先明白Redis在生产环境里到底会被哪些东西卡住。总结这几年经手的生产事故，基本逃不出四个维度：容量、延迟、连接数、数据安全。

**容量**是最直观的维度，内存用多了会触发淘汰或者OOM，磁盘不够会导致RDB落盘失败、AOF重写中断。很多人只盯着内存，忽略了磁盘空间，结果AOF重写时把磁盘写满，实例直接不可用。**延迟**则是单线程模型的先天约束，所有命令串行执行，一个慢命令能让整个实例抖一下，所有客户端一起感受。**连接数**是另一个隐形瓶颈，文件描述符限制、maxclients配置、客户端连接池参数，任何一个出问题都会报"Cannot assign requested address"或者连接超时。**数据安全**包括持久化策略是否合理、主从数据是否一致、脑裂时会不会丢数据，这部分往往是你深夜被电话叫醒的根源。

先看容量评估模型。我一般会按这个公式粗估：

预估内存 = 业务Key数量 × 平均单Key大小 × 增长系数（建议1.5~2）

举个例子：假设你有500万个key，平均每个key连带value和数据结构的开销在200字节左右，基础数据就是1GB，预留增长系数后约2GB。但这里要注意，Redis真实内存占用远不止数据本身，还有碎片、等待回收的过期key、客户端输出缓冲区、复制积压缓冲区等。因此我的建议是：**单实例maxmemory设置为物理内存的50%~65%，不要超过70%**。为什么留这么多余量？因为RDB快照和AOF重写都依赖fork操作，fork之后的copy-on-write机制会在写入量大时额外消耗内存，极端情况下可能翻倍。我就见过一台16GB的机器配了12GB的maxmemory，结果BGSAVE时内存直接被打到15GB，触发了系统OOM Killer。

基础配置模板我通常这么给：

**CONF复制**
maxmemory 4gb
maxmemory-policy allkeys-lfu
appendonly yes
appendfsync everysec
no-appendfsync-on-rewrite yes
tcp-backlog 1024
timeout 300
tcp-keepalive 60
hz 10
latency-monitor-threshold 100
slowlog-log-slower-than 10000
slowlog-max-len 256

参数的含义后面每章都会具体展开，这里先记住一个原则：调优不是把所有参数都调一遍，而是明确你的场景在哪里受限。比如你的瓶颈是内存，那优先治理大key和过期策略；瓶颈是延迟，那优先处理慢命令和集中过期；瓶颈是连接数，那优先调客户端连接池和服务端maxclients。盲调参数，往往会把问题从A变成B。

## 2. 内存治理：最值钱也最容易忽视的持久战

内存治理是生产Redis最核心的一环，因为它决定的不仅仅是成本，更是实例的稳定性。这一节把淘汰策略、bigkey、过期机制和碎片处理一次说清楚。

### 2.1 淘汰策略的选择逻辑

Redis 4.0以后淘汰策略变成了8种，但生产里真正常用的就四个：`noeviction`、`volatile-lru`、`allkeys-lru`、`allkeys-lfu`。怎么选，不是看哪个名字高端，而是看你的数据模型。

- `noeviction`：内存满了直接拒绝写请求，报OOM错误。适合用Redis存关键业务数据的场景，比如分布式锁、排行榜、会话，这类数据绝对不能因为内存淘汰凭空消失。宁可用监控报警去扩容，也不能让数据悄悄丢失。
- `volatile-lru`：只淘汰设置了过期时间的key，没设过期时间的key永久保留。这个策略适合"缓存+少量持久数据"的混合场景。比如商品详情缓存可以淘汰，但用户登录态不能动。
- `allkeys-lru`：整个key空间按LRU淘汰，适合纯缓存场景，所有数据丢了都能从数据库恢复。
- `allkeys-lfu`：Redis 4.0加入的，按访问频率淘汰。适合访问热度差异很大的场景，比如有些key每天被访问几百万次，有些key只有写入没有读取。

我自己的经验是，**如果是纯缓存，优先allkeys-lfu**。为什么不是allkeys-lru？因为LRU只关心"多久没被访问"，LFU还关心"被访问多少次"。举个例子：一个key昨天被批量刷了10万次，之后再也不访问了；另一个key每天稳定被访问几百次。LRU觉得前者更热，因为它是最近被访问的；但LFU知道后者才是真正的热key。生产环境里"一批流量带来的瞬时热点"和"长期稳定的核心热点"经常被LRU误判，LFU明显更贴合业务。

如果拿不准，就退回`volatile-lru`加"所有缓存key都设置过期时间"的规范。这个组合是兼容性最强、踩坑最少的方案。

### 2.2 bigkey的定位与清理

bigkey是内存治理的第一大敌。判断标准不是绝对大小，而是相对影响：一个list包含几百万条消息、一个hash有几十万个字段、一个string存了十几MB的内容，都算bigkey。

先说怎么定位。最简单的是用自带的`redis-cli --bigkeys`命令：

**BASH复制**
redis-cli -h 127.0.0.1 -p 6379 --bigkeys

它内部用SCAN遍历整个key空间，按类型统计最大的key。但要注意，它只统计每种类型最大的几个，不是全量清单。生产上更推荐用SCAN自己写脚本扫，把超过阈值的key全部列出来：

**BASH复制**
redis-cli -h 127.0.0.1 -p 6379 --scan --pattern '*' | while read key; do
type=$(redis-cli -h 127.0.0.1 -p 6379 type "$key")
case "$type" in
string)
len=$(redis-cli -h 127.0.0.1 -p 6379 strlen "$key")
[ "$len" -gt 10485760 ] && echo "big string: $key $len"
;;
list)
len=$(redis-cli -h 127.0.0.1 -p 6379 llen "$key")
[ "$len" -gt 10000 ] && echo "big list: $key $len"
;;
hash)
len=$(redis-cli -h 127.0.0.1 -p 6379 hlen "$key")
[ "$len" -gt 10000 ] && echo "big hash: $key $len"
;;
esac
done

注意，脚本里怎么判断阈值要按业务来，比如string超过10MB、集合类型超过1万条，先粗筛一遍再看。

bigkey的危害比你想的严重得多。删除一个大key会让实例卡顿，因为DEL和集合类型的删除操作都是O(N)的，一个几百万的list直接DEL可能阻塞几十秒。复制的时候，全量同步会传输大key的完整快照，增加主从延迟；AOF重写时大key也是重写耗时的主要来源；集群模式下还会造成节点间数据倾斜，热点全砸在其中一个分片上。

线上清bigkey要遵守"分批删"原则。list用LTRIM循环删，hash用HDEL分批删，set用SREM分批删，zset用ZREMRANGEBYRANK分批删。比如清一个超大的list：

**BASH复制**
redis-cli -h 127.0.0.1 -p 6379 LTRIM my_big_list 0 99
*# 循环执行，每次删100条，直到list为空*

配合稍后的规划，更合理的方案是从根上避免bigkey：把大hash拆成多个小hash，按业务字段分桶；把大list改用消息队列承载；把大string改成压缩存储或拆分成多个key。

### 2.3 过期策略与集中过期

Redis的过期删除是"惰性删除+定期删除"双管齐下。惰性删除是访问key时才检查是否过期，定期删除是后台每100ms抽一部分设置了过期时间的key来检查。这里面的坑在于：**大量key在同一时刻过期时，定期删除抽到的全是即将过期的key，CPU会被过期扫描占满，同时访问请求还会不停触发惰性删除，两个删除路径叠加，实例延迟就会突然飙升。**

这个场景在实际项目里非常常见。比如你搞活动，把一批优惠券设置为活动结束后的同一秒过期；比如缓存预热，给所有key设置了相同的24小时有效期。我之前处理过一起事故，晚上8点整线上Redis的CPU从10%直接跳到80%，持续了大约10秒，就是几千个活动的key同时在晚上8点过期。

解决办法也简单：设置过期时间时加一个随机偏移量。

**JAVA复制**
Random random = new Random();
long timeout = 24 * 3600 + random.nextInt(3600); *// 24小时 + 0~1小时随机值*
redisTemplate.opsForValue().set(key, value, timeout, TimeUnit.SECONDS);

偏移量别太夸张，一般半小时到一小时就足够把集中过期打散。还有一个小细节：在批量写入缓存时，不要让所有key的TTL一样，可以用业务维度区分，比如按用户ID哈希取模再叠加随机值。

### 2.4 内存碎片与active defrag

内存碎片是Redis老生常谈的问题。用`INFO memory`能看到两个关键值：`used_memory`是实际数据占用的内存，`used_memory_rss`是进程从操作系统申请的内存，两个相除就是碎片率`mem_fragmentation_ratio`。

碎片率超过1.5就要重视了。产生碎片的原因很多：jemalloc内存分配器的分配策略、频繁地创建和删除key、不同大小value的分配差异。碎片率过高时，RSS会远超实际数据大小，给系统内存造成压力。

Redis 4.0以上支持在线整理碎片，配置如下：

**CONF复制**
activedefrag yes
active-defrag-threshold-lower 10
active-defrag-upper 100
active-defrag-ignore-bytes 100mb
active-defrag-cycle-min 1
active-defrag-cycle-max 25

关键参数是`active-defrag-ignore-bytes`，碎片小于它时不动作，避免无谓的CPU开销；`active-defrag-cycle-max 25`表示整理碎片最多占用25%的CPU时间。不过active defrag在碎片严重时效果有限，而且会占CPU。如果实例已经跑了大半年、碎片率非常高又没有开启主动整理，最稳妥的办法是在低峰期做一次主从切换：给从节点做全量同步，让从节点拿到一块干净的内存布局，然后把读写切换到新从节点，再把旧主节点下线。这比手动执行`MEMORY PURGE`（这个命令本质也是尽量归还内存给OS）要安全得多。

## 3. 主从复制与高可用：从Docker主从到脑裂排障

主从和哨兵我在前面文章里详细讲过，这章只讲生产里真正让人睡不着觉的部分：全量同步风险、断线重连、脑裂丢数据，以及Docker部署时最容易踩的坑。

### 3.1 Docker部署主从的几个坑

热词里好几个都跟docker安装redis主从有关。Docker确实方便，一条命令拉起一个实例，但生产用Docker跑Redis有几个坑必须提前处理。

首先是`daemonize`配置。容器内运行的Redis进程必须在前台，所以`daemonize`必须设为`no`。如果你从宿主机拷贝了一个`redis.conf`进容器，里面是`daemonize yes`，容器启动后会立刻退出，因为主进程变成守护进程了，容器没有前台进程。这个问题在论坛上出现频率极高。

其次是持久化文件的存放。必须通过`-v`挂载数据目录，否则容器一删数据全没了。通常挂载两个路径：配置文件目录`/etc/redis`和数据目录`/data`：

**BASH复制**
docker run -d --name redis-master   
-p 6379:6379   
-v /data/redis/master/conf/redis.conf:/etc/redis/redis.conf   
-v /data/redis/master/data:/data   
redis:6.2 --requirepass "yourpassword"

再看主从关系配置，可以写在配置里也可以启动时通过命令行指定。用Docker做一主一从，最简单的方式：

**BASH复制**
*# 从节点启动时指定主节点地址和主节点密码*
docker run -d --name redis-slave   
-p 6380:6379   
-v /data/redis/slave/conf/redis.conf:/etc/redis/redis.conf   
-v /data/redis/slave/data:/data   
redis:6.2 --replicaof 192.168.1.10 6379 --masterauth "yourpassword"

从节点配置里别忘了`--masterauth`，否则主节点开启了`requirepass`，从节点无法完成认证同步，日志里会一直刷"MASTER aborted replication with an error: NOAUTH"。

还有一个坑是容器时间不同步。Redis的一些内部机制（过期key清理、延迟监控）依赖系统时间，如果容器时间和宿主机偏差大，日志和监控数据会非常奇怪。建议docker-compose里统一设置`TZ=Asia/Shanghai`，并挂载宿主机`/etc/localtime`。

### 3.2 全量同步与增量同步的代价

Redis主从数据同步分为全量同步和增量同步。第一次同步一定是全量：主节点fork子进程生成RDB快照，传输给从节点，从节点加载。全量同步的代价非常大，因为fork子进程期间主节点会有一部分CPU和内存开销，RDB文件传输会占满带宽。

生产里最怕的不是第一次全量同步，而是**运行过程中频繁触发全量同步**。正常情况下从节点断开重连后，会尝试用`psync`做增量同步，也就是只同步断线期间的主节点写入命令。但如果断线时间过长，或者主节点自身的复制积压缓冲区太小，从节点就只能退化为全量同步。

全量同步的连锁反应很可怕：主节点fork生成RDB时内存飙升，如果实例本身内存已经很大，可能出现OOM；同时RDB传输占用带宽，主节点处理请求的能力下降，其他从节点看主节点变慢了，可能误判主节点故障发起选举切换，形成连锁反应。

这里的关键参数是`repl-backlog-size`，默认只有1MB。也就是说，从节点断线后主节点1MB的写命令，只要断线时间稍长就超出缓冲区，然后触发全量同步。建议生产环境把它调大，怎么算？缓冲大小要覆盖主从断线期间的最大写入量：

repl-backlog-size ≈ 每秒写入量 × 最大可容忍断线时间

比如你每秒钟写入2MB的命令量，希望断线30秒内不触发全量同步，那缓冲就要60MB。设置：

**CONF复制**
repl-backlog-size 64mb
repl-backlog-ttl 3600

### 3.3 脑裂场景下如何尽可能少丢数据

脑裂是指在主从切换的特殊场景下，原本的主节点没有真正宕机，只是网络分区了。此时哨兵已经在另一边选举了新的主节点，原来的主节点仍然在接收写入，但它的数据不会同步到新主节点。等分区恢复，旧主节点变成从节点，主动清空自己的数据，重新全量同步新主节点的数据——旧主节点在故障期间接收的所有写入全部丢失。

这个问题无法完全避免，只能通过配置尽量减小损失。Redis官方提供的方案是`min-replicas-to-write`和`min-replicas-max-lag`：

**CONF复制**
min-replicas-to-write 1
min-replicas-max-lag 10

含义是如果主节点连不上至少1个从节点，或者所有从节点的延迟都超过10秒，主节点就停止接受写请求。这样网络分区发生后，旧主节点因为连不上从节点，会在10秒后拒绝写入，把丢数据窗口压缩到10秒以内。代价是牺牲了一部分可用性——主节点短暂不可写。但在数据一致性要求高的场景里，这几秒的拒绝远比静默丢数据可以接受。

这也引出一个老生常谈的问题：**Redis分布式锁在主从切换场景下是会失效的**。流程是：客户端A在主节点上抢到了锁，主节点还没同步到从节点就宕机了，哨兵把从节点提升为主节点，客户端B在新主节点上也成功抢到同一个锁。网上关于RedLock的争论很多，我的建议是：

- 对锁的绝对安全性要求极高、宁可牺牲一些性能的场景，可以考虑运维层面保证：对部署分布式锁的Redis实例禁用自动故障转移，或者独立部署单点锁Redis。
- 大多数互联网业务的分布式锁，用Redis实现加"过期时间 + 业务幂等"兜底就够用了，不要神话RedLock，也别裸奔。

## 4. 阻塞与连接异常：延迟抖动的完整处置链条

Redis延迟抖动的排障是最考验经验的，因为症状一模一样，根因可能有十种。这一节把从我实际经历里总结出的"延迟排查链条"完整列出来。

### 4.1 慢查询：单线程模型的阿喀琉斯之踵

先明确核心原理：Redis处理命令是单线程的，所有命令排队执行，一旦有一个命令耗时长，它后面的所有命令全部等着。一个耗时1秒的慢命令，会让这个秒内所有客户端请求的RT整体上涨1秒。

慢日志是排第一的定位工具：

**CONF复制**
slowlog-log-slower-than 10000 # 单位微秒，10ms
slowlog-max-len 256

线上一般把阈值设成10ms（10000微秒），低于这个值的命令不记录，避免日志量太大。查看方式：

**BASH复制**
redis-cli slowlog get 20

它会列出最近20条慢命令、耗时和客户端IP。最常见的慢命令是`KEYS *`、集合类的`SMEMBERS`和`HGETALL`处理超大集合、`ZRANGEBYSCORE`范围过大的查询。这类命令的共性是O(N)，N太大时就是一场事故。

举个我处理过的案例：一个运营后台用了`KEYS *`来搜索用户缓存，触发时Redis瞬间卡了3秒，线上所有接口的P99从50ms飙到3秒。排查链路是：慢日志显示一条`KEYS *`耗时2.8秒，接着客户端全线超时。解决办法很简单：把`KEYS`换成`SCAN`，再配合业务侧维护一个索引key列表。但更重要的反思是：**任何一条O(N)命令出现在生产环境，都是设计缺陷，不是参数问题**。

### 4.2 集中过期引发的延迟抖动

前面在内存章节提过集中过期，这里从延迟角度再补充一个细节。集中过期时不光是CPU升高，还有可能产生频繁的内存分配和释放，导致内存碎片率上升，延迟进一步恶化。

排查这种问题有个技巧：如果延迟抖动有时间规律，比如每次都在整点、半点附近，而且每次持续十几秒，那八成就是定时任务批量写入缓存时设置了相同的TTL。再叠加慢日志和CPU监控，基本能锁定。修复就是把过期时间随机化，这个前面说过，不再重复。

### 4.3 fork阻塞：被人忽视的重型卡顿源

Redis的BGSAVE和AOF重写都需要fork一个子进程去执行。fork本身非常耗时，因为要复制父进程的内存页表，实例内存越大，fork耗时越长。一个8GB内存的Redis实例，fork耗时可能达到几百毫秒甚至1秒以上，期间整个实例是阻塞的、不响应任何命令。

怎么定位？看`INFO persistence`：

**BASH复制**
redis-cli info persistence
*# 关注 rdb_last_fork_usec 字段*

`rdb_last_fork_usec`记录最近一次fork耗时（微秒）。如果这个值很大，比如超过1秒，说明实例内存过大或内存页表过于稀疏。缓解方式：

- 控制单实例内存大小，建议**不超过8GB**，内存再大就上集群分片。
- 开启`repl-diskless-sync yes`，从节点第一次全量复制时主节点不用落盘，直接通过网络发送RDB数据，减少磁盘I/O瓶颈。
- 不要在业务高峰期做AOF重写，重写可以通过`CONFIG SET auto-aof-rewrite-percentage`和`auto-aof-rewrite-min-size`错峰控制。

还有一种情况是主刚启动、从节点批量重连时，多个从节点同时触发全量同步，主节点连续fork多次，卡顿感非常明显。办法是给从节点的重连设置随机延迟，或者使用`repl-diskless-sync-delay`配置。

### 4.4 连接数打满与连接池参数

连接问题通常分为服务端和客户端两侧。

服务端：默认`maxclients`是10000，但受系统文件描述符限制。如果机器ulimit不够，Redis一启动就报"max number of clients reached"。排查方法：

**BASH复制**
ulimit -n
redis-cli info clients
*# 关注 connected_clients 和 blocked_clients*

`connected_clients`接近maxclients上限时就要警惕了。最常见的原因是客户端连接池配置不当或者连接泄漏：比如JedisPool的maxTotal设太小，高并发时连接池被打满；或者业务代码异常路径没有归还连接，导致连接池里的连接越积越多。

客户端连接池参数，以Jedis为例，我一般这样给：

**JAVA复制**
JedisPoolConfig poolConfig = new JedisPoolConfig();
poolConfig.setMaxTotal(500); *// 最多500个连接*
poolConfig.setMaxIdle(100); *// 最多保持100个空闲连接*
poolConfig.setMinIdle(20); *// 最少保持20个空闲连接*
poolConfig.setMaxWaitMillis(3000); *// 获取连接超时3秒*
poolConfig.setTestOnBorrow(true); *// 获取连接时检测是否可用*

注意，maxTotal不是越大越好，连接数太多反而增加服务端压力。一般按"QPS × 单次操作耗时（秒）"估算。比如接口QPS 5000，每次Redis操作2ms，那同一时刻在途的连接大概是5000×0.002=10个，那maxTotal设50就够用了，设500属于浪费。生产上常见的一个坑是在服务启动时把maxTotal设个2000，服务端连接数直接爆掉，好在连接数本身有上限保护，不然先挂的是Redis。

`blocked_clients`也不容忽视，它表示正在等待阻塞命令的客户端数，比如`BLPOP`、`BRPOPLPUSH`。如果这个值持续偏高，说明队列消费能力跟不上生产速度，是业务瓶颈，不是Redis的锅。

另外还有一个容易忽略的：客户端和服务端之间的TCP连接大量进入`TIME_WAIT`状态。这个在客户端应用机器上检查，`ss -s`看协议统计。TIME_WAIT多一般说明应用程序频繁创建和关闭连接，没有复用连接池。解决方式是把连接池参数调好，让连接长期复用。

## 5. 线上排障SOP：从INFO指标到日志再到应急

排障最怕的不是问题难，而是思路乱。这一节整理一套我自己的标准排查流程，按照这个顺序走，大概率能快速定位问题。

### 5.1 `INFO`命令关键指标速查

Redis的`INFO`命令输出内容非常多，排障时没必要全看，重点盯这几个段：

| **关注维度** | **关键指标** | **判断依据** |
| --- | --- | --- |
| 内存 | `used_memory`、`used_memory_rss`、`mem_fragmentation_ratio` | 碎片率持续>1.5要处理；used_memory接近maxmemory要扩容或清理 |
| 复制 | `master_link_status`、`master_last_io_seconds_ago` | master_link_status=down 立即处理；master_last_io_seconds_ago>10说明主从断连 |
| 持久化 | `rdb_last_fork_usec`、`aof_last_write_status` | rdb_last_fork_usec>1s说明fork阻塞风险高 |
| 客户端 | `connected_clients`、`blocked_clients`、`rejected_connections` | rejected_connections非0说明maxclients被打满 |
| 命令统计 | `instantaneous_ops_per_sec`、`total_commands_processed` | 瞬时QPS与业务预期对比偏差大时排查慢命令 |
| CPU | `used_cpu_sys`、`used_cpu_user` | 单核跑满说明命令处理瓶颈，考虑命令优化或集群扩容 |

好习惯是提前把这些指标做成监控看板，不给排障时才去现查。生产环境里Redis不应该在出问题时才去看一眼，平时就要有24小时不间断的监控数据做基线，这样排障时才能对比"现在和昨天同期有什么不同"。

### 5.2 日志与慢日志的阅读方法

Redis日志默认配置是`loglevel notice`，文件位置有`logfile`参数控制。Docker部署时一定要把日志接到stdout，方便用`docker logs`查看：

**CONF复制**
loglevel notice
logfile ""

线上翻Redis日志时，重点看几类内容：

- `MASTER aborted replication with an error`：主从复制中断，伴随认证失败或网络错误。
- `RDB: failed to write temporary RDB file`：磁盘空间不足或权限问题。
- `Background AOF rewrite finished successfully`：AOF重写成功，但要对比重写前后的内存和时间。
- `Connection refused`：客户端连接被拒绝，通常伴随maxclients打满。

慢日志前面讲过了，再补充一个使用细节：慢日志是内存队列，Redis重启会清空，而且有长度限制。如果要收集慢日志做趋势分析，建议写个定时任务定期`SLOWLOG GET`拉取并存储到监控系统。

### 5.3 三个高频案例的排查链路

这里放三个我处理过的高频案例，把完整排查路径写出来。

**案例一：缓存穿透打到数据库**
现象：某个查询接口P99突增，数据库CPU瞬间升高，Redis命中率从95%掉到60%。
链路排查：通过Redis的`INFO stats`看`keyspace_hits`和`keyspace_misses`，命中率下降明显。进阶一层，对miss的key做分析，发现大量请求携带的ID在数据库中根本不存在，比如恶意扫描不存在的商品ID。这类请求既不会命中Redis，又不会回源到MySQL的有效数据，每次都直接打到数据库。
解决：第一道防线用布隆过滤器拦截不存在的ID；第二道防线是对空结果做短时间缓存（比如60秒），降低回源频率；第三道防线是在业务侧限流。三个一起上，问题就没了。

**案例二：热key击穿**
现象：单个大V发了一条动态，瞬间几百万用户去刷它的详情。一个key的QPS突破单节点Redis的能力上限，Redis CPU单核打满。
链路排查：看Redis的`INFO cpu`，user CPU飙高；再配合`redis-cli --hotkeys`（需要在配置开启`object-idle-time`）定位到具体的key。
解决：热key的解决核心是"分流"。一级方案：本地缓存+定时刷新，把热key在应用内缓存15秒，从源头削减Redis压力；二级方案：在Redis前面加一层本地代理，让多个应用节点的本地缓存共享；三级方案：把热key的内容复制成多份，用后缀区分，写入时写多份、读取时随机读一份。前两个方案能解决90%的击穿问题。

**案例三：内存慢速膨胀**
现象：Redis的内存使用率持续增长，每天涨一点，没有快速回落。通过监控看到maxmemory已用85%。
链路排查：先用`redis-cli --bigkeys`排除bigkey，然后抽几个业务key看TTL，发现某些业务线的缓存key没有设置过期时间，而且是持续写入的累积型key。再看代码，是某次功能迭代时缓存写入方法忘了加TTL。
解决：加TTL后观察内存曲线，确认平稳回落。这个案例的教训很朴素：**写缓存不设过期时间等于埋雷**，每个缓存写入点都应该有"必须带TTL"的代码审查规则。

### 5.4 报警建设与应急处理清单

报警不是越多越好，而是要有梯度和可操作性。我建议至少三层：

- **紧急告警（立即处理）**：实例宕机、主从切换、内存超过maxmemory的80%、慢命令超过1秒、RDB fork耗时超过1秒。
- **警告（工作时间处理）**：内存超过maxmemory的65%、命中率连续下降、连接数持续超过阈值。
- **信息（周报观察）**：QPS波动、CPU趋势、key增长数量。

下面这张应急处理清单是我自己打印出来贴在工位上的，也分享给团队里的新人：

1. 登录实例：`redis-cli -h <ip> -p <port> -a <password> INFO` 先看server段和memory段，确认版本、运行时间和内存状态。
2. 确认进程状态：`redis-cli ping` 看是否返回PONG，不返回就是卡死或宕机。
3. 查内存：`redis-cli info memory` 看used_memory是否接近maxmemory。
4. 查连接：`redis-cli info clients` 看连接数。
5. 查慢命令：`redis-cli slowlog get 20` 看最近慢日志。
6. 查复制：`redis-cli info replication` 看主从状态。
7. 看系统层：`top`、`iostat`、`vmstat` 看CPU、磁盘和内存是否存在资源竞争。
8. 如果是性能问题：用`redis-cli --latency`和`redis-cli --latency-history`测试当前实际延迟。
9. 重大故障时：先恢复可用性，再定位根因。比如Redis彻底卡死，宁可先重启或切换主从，不要在现场分析太久。

最后再分享一个实际经验：每次对Redis做配置变更，都要先`CONFIG GET`记录变更前值，执行`CONFIG SET`变更后立即`CONFIG REWRITE`写入配置文件。但有个坑是`CONFIG REWRITE`会把当前运行配置整个重写进配置文件，如果你原本的redis.conf里有很多注释和自定义结构，重写后会被格式化掉。所以更稳妥的做法是：测试环境验证完参数，直接改配置文件，然后平滑重启实例（主从逐台切换）。排障能力不是靠天赋，是拿一次一次故障喂出来的，踩过坑之后把经验固化成文档和脚本，才是生产级Redis运维的正道。