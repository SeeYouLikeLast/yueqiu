local types={'hash','string','hash','hash','zset','zset','hash'}
for i,k in ipairs(KEYS) do local t=redis.call('TYPE',k).ok; if t~='none' and t~=types[i] then return redis.error_reply('WRONGTYPE '..i) end end
if redis.call('HGET',KEYS[1],'epoch')~=ARGV[2] then return 'EPOCH_MISMATCH' end
if redis.call('EXISTS',KEYS[4])==0 then return 'MISSING' end
if redis.call('HGET',KEYS[4],'requestId')~=ARGV[1] or redis.call('HGET',KEYS[4],'epoch')~=ARGV[2] or redis.call('HGET',KEYS[4],'userId')~=ARGV[3] then return 'OWNER_MISMATCH' end
local state=redis.call('HGET',KEYS[4],'state')
-- 1、付款确认只标记资格已购，不再次扣入口库存。
if state=='CONFIRMED' then return 'ALREADY' end
if state=='RELEASED' then return 'TERMINAL' end
if state~='RESERVED' and state~='PUBLISHED' and state~='ORDER_CREATED' then return 'INVALID_STATE' end
if redis.call('HGET',KEYS[3],ARGV[3])~=ARGV[1]..':HELD' then return 'OWNER_MISMATCH' end
redis.call('HSET',KEYS[3],ARGV[3],ARGV[1]..':PURCHASED')
redis.call('HSET',KEYS[4],'state','CONFIRMED','terminalAt',ARGV[4])
redis.call('ZREM',KEYS[5],ARGV[1]); redis.call('ZREM',KEYS[6],ARGV[1]); return 'APPLIED'
