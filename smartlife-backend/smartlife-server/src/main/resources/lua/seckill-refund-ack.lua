-- 明确拒绝时的回补：还名额、摘用户、确认并删除 WAL 条目，四步原子完成
-- KEYS[1]=库存 KEYS[2]=一人一单集合 KEYS[3]=WAL 流
-- ARGV[1]=userId ARGV[2]=消费组 ARGV[3]=条目 id
redis.call('incrby', KEYS[1], 1)
redis.call('srem', KEYS[2], ARGV[1])
redis.call('xack', KEYS[3], ARGV[2], ARGV[3])
redis.call('xdel', KEYS[3], ARGV[3])
return 1
