-- Multi-limit rate check, evaluated atomically inside Redis.
--
-- A request is checked against several limits at once (e.g. per-IP token bucket + per-client
-- sliding window + global cap). It is allowed only if EVERY limit has room, and only then are
-- they all charged: a request refused by one limit costs nothing in the others.
--
-- KEYS[i]       state for limit i
-- ARGV[4i-3]    algorithm: 'tb' (token bucket) or 'sw' (sliding-window log)
-- ARGV[4i-2]    capacity  (tb: bucket size / burst; sw: max requests per window)
-- ARGV[4i-1]    tb: refill rate in tokens per second; sw: window length in microseconds
-- ARGV[4i]      cost of this request
--
-- Returns { allowed (1|0), then per limit: remaining, retry-after ms, ms until fully reset }.
--
-- The clock is Redis's own (TIME), never the caller's, so gateway instances with skewed clocks
-- still agree. TIME is safe in scripts because Redis 7 replicates a script's effects, not the
-- script itself. All keys are touched in one script, so on Redis Cluster they would have to
-- share a hash slot; this deployment runs a single node.

local now
do
  local t = redis.call('TIME')
  now = tonumber(t[1]) * 1000000 + tonumber(t[2])   -- microseconds; exact in a double until 2255
end

local n = #KEYS
local limits = {}
local allowed = 1

-- Phase 1: read every limit's current state; decide.
for i = 1, n do
  local algo = ARGV[4 * i - 3]
  local l = {
    algo = algo,
    capacity = tonumber(ARGV[4 * i - 2]),
    param = tonumber(ARGV[4 * i - 1]),
    cost = tonumber(ARGV[4 * i]),
  }

  if algo == 'tb' then
    -- Token bucket: { tokens, ts }. Refill lazily for the time elapsed since the last update.
    local state = redis.call('HMGET', KEYS[i], 'tokens', 'ts')
    local tokens, ts = tonumber(state[1]), tonumber(state[2])
    if tokens == nil or ts == nil then
      tokens = l.capacity                       -- a new (or expired) bucket starts full
    elseif now > ts then
      tokens = math.min(l.capacity, tokens + (now - ts) * l.param / 1000000)
    end
    -- A lowered capacity (runtime override) applies immediately.
    l.tokens = math.min(tokens, l.capacity)
    l.room = l.tokens >= l.cost

  elseif algo == 'sw' then
    -- Sliding-window log: a sorted set of request timestamps. Drop those older than the window,
    -- then count what's left. Exact: never more than capacity in ANY window-length period.
    redis.call('ZREMRANGEBYSCORE', KEYS[i], '-inf', now - l.param)
    l.count = redis.call('ZCARD', KEYS[i])
    l.room = l.count + l.cost <= l.capacity

  else
    return redis.error_reply('unknown rate-limit algorithm: ' .. tostring(algo))
  end

  if not l.room then
    allowed = 0
  end
  limits[i] = l
end

local result = { allowed }

-- Phase 2: charge (only if all had room), write state back, report.
for i = 1, n do
  local l = limits[i]
  local remaining, retry_after_ms, reset_ms

  if l.algo == 'tb' then
    if allowed == 1 then
      l.tokens = l.tokens - l.cost
    end
    retry_after_ms = 0
    if not l.room then
      retry_after_ms = math.ceil((l.cost - l.tokens) * 1000 / l.param)
    end
    reset_ms = math.ceil((l.capacity - l.tokens) * 1000 / l.param)
    remaining = math.floor(l.tokens)
    -- Pass numbers, not tostring(): Redis formats Lua numbers with %.17g, keeping all 16
    -- digits of the microsecond timestamp (tostring() keeps 14).
    redis.call('HSET', KEYS[i], 'tokens', l.tokens, 'ts', now)
    -- Once full, an idle bucket equals a missing one: let Redis drop it.
    redis.call('PEXPIRE', KEYS[i], reset_ms + 1000)

  else -- 'sw'
    if allowed == 1 then
      -- Members must be unique, or two requests in the same microsecond would collapse into
      -- one entry and undercount. "<now>-<position>" is unique: scripts run one at a time, and
      -- two scripts at the same "now" trim identically, so the count only grows between them.
      -- (%.0f, because concatenating the number would render it with only 14 digits.)
      local stamp = string.format('%.0f', now)
      for j = 1, l.cost do
        redis.call('ZADD', KEYS[i], now, stamp .. '-' .. (l.count + j))
      end
      l.count = l.count + l.cost
    end
    remaining = l.capacity - l.count
    if remaining < 0 then remaining = 0 end   -- capacity lowered at runtime below current use

    retry_after_ms = 0
    if not l.room then
      -- The request fits once enough of the oldest entries have aged out of the window.
      local must_expire = l.count + l.cost - l.capacity
      local entry = redis.call('ZRANGE', KEYS[i], must_expire - 1, must_expire - 1, 'WITHSCORES')
      retry_after_ms = math.max(1, math.ceil((tonumber(entry[2]) + l.param - now) / 1000))
    end

    reset_ms = 0
    if l.count > 0 then
      local newest = redis.call('ZRANGE', KEYS[i], -1, -1, 'WITHSCORES')
      reset_ms = math.ceil((tonumber(newest[2]) + l.param - now) / 1000)
      redis.call('PEXPIRE', KEYS[i], reset_ms + 1000)
    end
  end

  result[#result + 1] = remaining
  result[#result + 1] = retry_after_ms
  result[#result + 1] = reset_ms
end

return result
