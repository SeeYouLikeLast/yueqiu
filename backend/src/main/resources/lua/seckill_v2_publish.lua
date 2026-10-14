local types={'hash','string','hash','hash','zset','zset','hash'}
for i,k in ipairs(KEYS) do local t=redis.call('TYPE',k).ok; if t~='none' and t~=types[i] then return redis.error_reply('WRONGTYPE '..i) end end
if redis.call('HGET',KEYS[1],'epoch')~=ARGV[2] then return 'EPOCH_MISMATCH' end
if redis.call('EXISTS',KEYS[4])==0 then return 'MISSING' end
if redis.call('HGET',KEYS[4],'requestId')~=ARGV[1] or redis.call('HGET',KEYS[4],'epoch')~=ARGV[2] or redis.call('HGET',KEYS[4],'userId')~=ARGV[3] then return 'OWNER_MISMATCH' end
if redis.call('HGET',KEYS[4],'manual')=='1' then return 'STALE' end
local state=redis.call('HGET',KEYS[4],'state')
local now=tonumber(ARGV[5]); local lease=tonumber(redis.call('HGET',KEYS[4],'leaseUntil'))
if not now or not lease then return redis.error_reply('INVALID_LEASE') end
if (state~='RESERVED' and state~='PUBLISHED') or redis.call('HGET',KEYS[4],'leaseToken')~=ARGV[4] or lease<=now then return 'STALE' end
redis.call('HSET',KEYS[4],'leaseUntil','0','lastErrorCode',ARGV[6]=='ACK' and '' or 'SEND_UNKNOWN')
if ARGV[6]=='ACK' then redis.call('HSET',KEYS[4],'state','PUBLISHED'); redis.call('ZREM',KEYS[5],ARGV[1])
else redis.call('ZADD',KEYS[5],now+1000,ARGV[1]) end
return 'APPLIED'
