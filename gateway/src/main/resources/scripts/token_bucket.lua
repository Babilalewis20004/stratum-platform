-- Multi-bucket token bucket, evaluated atomically inside Redis.
--
-- A request is checked against several buckets at once (e.g. per-IP and per-client) and is
-- allowed only if EVERY bucket has enough tokens. Then, and only then, all of them are charged.
-- A request refused by one bucket costs nothing in the others.
--
-- KEYS[i]          bucket i, a hash { tokens = <number>, ts = <microseconds> }
-- ARGV[3i-2]       bucket i capacity            (max tokens = burst size)
-- ARGV[3i-1]       bucket i refill rate         (tokens per second)
-- ARGV[3i]         bucket i cost of the request (tokens)
--
-- Returns { allowed (1|0), then per bucket: remaining (floored), retry-after ms, ms until full }.
--
-- The clock is Redis's own (TIME), never the caller's. Every gateway instance sees the same
-- "now", so clock skew between instances can't mint extra tokens. Calling TIME in a script is
-- safe because Redis 7 replicates a script's effects, not the script itself.
--
-- All keys are touched in one script, so on Redis Cluster they must share a hash slot. This
-- deployment runs a single Redis node.

local now
do
  local t = redis.call('TIME')
  now = tonumber(t[1]) * 1000000 + tonumber(t[2])
end

local n = #KEYS
local buckets = {}
local allowed = 1

for i = 1, n do
  local capacity = tonumber(ARGV[3 * i - 2])
  local rate = tonumber(ARGV[3 * i - 1])
  local cost = tonumber(ARGV[3 * i])

  local state = redis.call('HMGET', KEYS[i], 'tokens', 'ts')
  local tokens = tonumber(state[1])
  local ts = tonumber(state[2])

  if tokens == nil or ts == nil then
    tokens = capacity          -- a new (or expired) bucket starts full
  elseif now > ts then
    tokens = math.min(capacity, tokens + (now - ts) * rate / 1000000)
  end

  if tokens < cost then
    allowed = 0
  end
  buckets[i] = { capacity = capacity, rate = rate, cost = cost, tokens = tokens }
end

local result = { allowed }

for i = 1, n do
  local b = buckets[i]
  local retry_after_ms = 0
  if allowed == 1 then
    b.tokens = b.tokens - b.cost
  elseif b.tokens < b.cost then
    retry_after_ms = math.ceil((b.cost - b.tokens) * 1000 / b.rate)
  end
  local full_in_ms = math.ceil((b.capacity - b.tokens) * 1000 / b.rate)

  -- Pass numbers, not tostring(): Redis formats Lua numbers with %.17g, which keeps every
  -- digit of a 16-digit microsecond timestamp; tostring() rounds to 14 significant digits.
  redis.call('HSET', KEYS[i], 'tokens', b.tokens, 'ts', now)
  -- Once full, an idle bucket is identical to a missing one, so let Redis drop it (plus a
  -- second of slack). Memory stays proportional to recently active clients.
  redis.call('PEXPIRE', KEYS[i], full_in_ms + 1000)

  result[#result + 1] = math.floor(b.tokens)
  result[#result + 1] = retry_after_ms
  result[#result + 1] = full_in_ms
end

return result
