-- 秒杀入口两级令牌桶：用户桶与全局桶都拿到令牌才放行（§5.2.11）
-- 拒绝时不写任何桶，避免"用户桶已扣、全局桶拒绝"的令牌浪费
-- KEYS[1]=用户桶 KEYS[2]=全局桶
-- ARGV[1]=当前毫秒 ARGV[2]=用户容量 ARGV[3]=用户每秒补充 ARGV[4]=全局容量 ARGV[5]=全局每秒补充 ARGV[6]=key 过期毫秒
-- 返回 1 放行 / 0 用户桶不足 / -1 全局桶不足
local now = tonumber(ARGV[1])
local userCapacity = tonumber(ARGV[2])
local userRate = tonumber(ARGV[3])
local globalCapacity = tonumber(ARGV[4])
local globalRate = tonumber(ARGV[5])
local ttlMillis = tonumber(ARGV[6])

-- 只读一次桶状态，按流逝时间补桶，不落库；真正扣减在两级都通过之后
local function peek(key, capacity, rate)
    local values = redis.call('HMGET', key, 'tokens', 'ts')
    local tokens = tonumber(values[1])
    local ts = tonumber(values[2])
    if tokens == nil then
        return capacity
    end
    local delta = math.max(0, now - ts) / 1000 * rate
    return math.min(capacity, tokens + delta)
end

local userTokens = peek(KEYS[1], userCapacity, userRate)
if userTokens < 1 then
    return 0
end

local globalTokens = peek(KEYS[2], globalCapacity, globalRate)
if globalTokens < 1 then
    return -1
end

redis.call('HSET', KEYS[1], 'tokens', userTokens - 1, 'ts', now)
redis.call('PEXPIRE', KEYS[1], ttlMillis)
redis.call('HSET', KEYS[2], 'tokens', globalTokens - 1, 'ts', now)
redis.call('PEXPIRE', KEYS[2], ttlMillis)
return 1
