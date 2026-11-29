# SmartLife · 本地生活服务平台

用户、商家、平台三端一体的本地生活服务系统，覆盖外卖点单、优惠券与限时秒杀、
订单履约、内容社区与平台治理。

后端 Maven 多模块（common / pojo / server），配套 161 个自动化测试。

## 技术栈

Java 17 · Spring Boot 3.2 · MyBatis-Plus · MySQL 8 · Redis 7 · RabbitMQ 3.12 · Caffeine · WebSocket

## 技术要点

**秒杀链路** —— Redis Lua 把库存校验、时间窗判断、一人一单与扣减合并成单个原子脚本，
并在同一脚本内把资格写入 Redis Stream 作为 WAL，扣减与登记要么一起成功、要么一起不生效。
后台中继用消费组阻塞读取，投递 RabbitMQ 并沿用 publisher confirm；确认失败回补名额，
超时或异常留在待确认列表，由定时任务用 XCLAIM 重投。请求路径不再同步等 broker，
Lua 返回即把 orderId 交给用户。入口另加用户/全局两级令牌桶，秒杀券元数据用 Caffeine
本地缓存、上下架主动失效；死信重试仍失败的消息转人工兜底队列，不再丢弃。消费端手动
ACK，幂等由 orderId 判重加唯一索引兜底。

**缓存治理** —— 按数据特性分方案：店铺详情用逻辑过期，后台异步重建、用户线程零等待；
分类列表用互斥锁。穿透用空值缓存加参数校验，雪崩用 TTL 随机偏移。

**认证** —— JWT 加 Redis 会话双层。JWT 只负责签名，会话活性由 Redis 白名单裁定，
30 分钟 TTL 加阈值续期；踢全端用会话版本号 INCR 原子完成；身份字段一律取 Redis 会话
而非 JWT，密钥泄漏也无法伪造角色提权。

**订单超时取消** —— RabbitMQ 延迟队列（队列级 TTL 加死信转发）替代定时扫表，
延迟消息在事务 afterCommit 才发送，回滚不发；保留每分钟扫表兜底，
两条路径靠 CAS 比对前驱状态，不会重复取消。

## 压测

JMeter 5.6.3，JDK 17，单机环境（施压与被压同机），压测时关闭令牌桶与 SQL 日志。
每组先做 2000 次顺序热机，每个并发档再空跑一轮不计入，避免 JIT 冷编译污染数据。

**真并发脉冲**（SyncTimer 同时放行，库存 = 并发数），100 / 500 / 1200 三档各三轮：

| 并发 | 异步 P50 | 异步 P99 | 同步 P50 | 同步 P99 |
|---|---|---|---|---|
| 100 | 26 / 26 / 22 ms | 35 / 35 / 31 ms | 65 / 54 / 56 ms | 101 / 90 / 93 ms |
| 500 | 105 / 103 / 112 ms | 174 / 162 / 157 ms | 311 / 238 / 252 ms | 505 / 404 / 433 ms |
| 1200 | 202 / 186 / 216 ms | 352 / 323 / 382 ms | 527 / 531 / 601 ms | 969 / 946 / 1023 ms |

18 轮账目全部一致（订单 = 去重用户 = 初始库存、剩余 0），零超卖；异步 P50 约为同步的
1/2.3 ~ 1/2.7。

**持续压测**（1200 线程、15 秒、每个请求一个未买过的用户）：异步准入 4230 单/秒
（稳态 4533），同步落库 1003 单/秒（稳态 956）。异步的落库在后台，本次约 390 单/秒，
5.8 万单排空后账目一致——准入快、落库慢，靠积压削峰是设计取舍。

## 运行

依赖本机已装 MySQL 8、Redis 7、RabbitMQ 3.12。

```bash
# 1. 建库并导入表结构
mysql -uroot -p < sql/init.sql
mysql -uroot -p < sql/admin-seed.sql     # 管理员账号，可选

# 2. 配置连接信息，二选一：
#    a) 复制 application-local.example.yml 为 application-local.yml，填本机值
#    b) 用环境变量覆盖，见 application.yml 里的 ${SMARTLIFE_*} 占位符

# 3. 构建并启动
cd smartlife-backend
mvn -DskipTests package
java -jar smartlife-server/target/smartlife-server.jar
```

默认端口 8086，接口文档 <http://localhost:8086/doc.html>

## 测试

```bash
cd smartlife-backend && mvn test
```
