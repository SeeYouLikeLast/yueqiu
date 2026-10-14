local types={'hash','string','hash','hash','zset','zset','hash'}
for i,k in ipairs(KEYS) do local t=redis.call('TYPE',k).ok; if t~='none' and t~=types[i] then return redis.error_reply('WRONGTYPE '..i) end end
if redis.call('HGET',KEYS[1],'epoch')~=ARGV[2] then return 'EPOCH_MISMATCH' end
if redis.call('EXISTS',KEYS[4])==0 then return 'MISSING' end
if redis.call('HGET',KEYS[4],'requestId')~=ARGV[1] or redis.call('HGET',KEYS[4],'epoch')~=ARGV[2] or redis.call('HGET',KEYS[4],'userId')~=ARGV[3] then return 'OWNER_MISMATCH' end
local state=redis.call('HGET',KEYS[4],'state')
if state~='RESERVED' and state~='PUBLISHED' and state~='ORDER_CREATED' then return 'TERMINAL' end
redis.call('HSET',KEYS[4],'state','ORDER_CREATED')
redis.call('ZREM',KEYS[5],ARGV[1]); redis.call('ZREM',KEYS[6],ARGV[1]); return 'APPLIED'
