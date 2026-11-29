local types={'hash','string','hash','hash','zset','zset','hash'}
for i,k in ipairs(KEYS) do local t=redis.call('TYPE',k).ok; if t~='none' and t~=types[i] then return redis.error_reply('WRONGTYPE '..i) end end
if redis.call('HGET',KEYS[1],'epoch')~=ARGV[2] then return 'EPOCH_MISMATCH' end
if redis.call('EXISTS',KEYS[4])==0 then return 'MISSING' end
if redis.call('HGET',KEYS[4],'requestId')~=ARGV[1] or redis.call('HGET',KEYS[4],'epoch')~=ARGV[2] or redis.call('HGET',KEYS[4],'userId')~=ARGV[3] then return 'OWNER_MISMATCH' end
if redis.call('HGET',KEYS[4],'manual')=='1' then return 'MANUAL' end
local state=redis.call('HGET',KEYS[4],'state')
if state~='RESERVED' and state~='PUBLISHED' then return 'TERMINAL' end
local due=tonumber(redis.call('ZSCORE',KEYS[5],ARGV[1])); local lease=tonumber(redis.call('HGET',KEYS[4],'leaseUntil'))
local now=tonumber(ARGV[5]); local untilAt=tonumber(ARGV[6]); local attempts=tonumber(redis.call('HGET',KEYS[4],'publishAttempts'))
if not lease or not now or not untilAt or untilAt<=now or not attempts or attempts<0 or attempts~=math.floor(attempts) then return redis.error_reply('INVALID_LEASE') end
if not due or due>now or lease>now then return 'BUSY' end
redis.call('HSET',KEYS[4],'leaseToken',ARGV[4],'leaseUntil',ARGV[6],'publishAttempts',attempts+1)
return 'CLAIMED'
