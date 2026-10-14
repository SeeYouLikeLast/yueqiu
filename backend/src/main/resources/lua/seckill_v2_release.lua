local types={'hash','string','hash','hash','zset','zset','hash'}
for i,k in ipairs(KEYS) do local t=redis.call('TYPE',k).ok; if t~='none' and t~=types[i] then return redis.error_reply('WRONGTYPE '..i) end end
if redis.call('HGET',KEYS[1],'epoch')~=ARGV[2] then return 'EPOCH_MISMATCH' end
if redis.call('EXISTS',KEYS[4])==0 then return 'MISSING' end
if redis.call('HGET',KEYS[4],'requestId')~=ARGV[1] or redis.call('HGET',KEYS[4],'epoch')~=ARGV[2] or redis.call('HGET',KEYS[4],'userId')~=ARGV[3] then return 'OWNER_MISMATCH' end
local state=redis.call('HGET',KEYS[4],'state')
-- 1、释放必须同时匹配原 owner/epoch；不存在和已确认的请求都不补库存。
if state=='RELEASED' then return 'ALREADY' end
if state=='CONFIRMED' then return 'TERMINAL' end
if state~='RESERVED' and state~='PUBLISHED' and state~='ORDER_CREATED' then return 'INVALID_STATE' end
if redis.call('HGET',KEYS[3],ARGV[3])~=ARGV[1]..':HELD' then return 'OWNER_MISMATCH' end
local stock=tonumber(redis.call('GET',KEYS[2]))
if not stock or stock<0 or stock~=math.floor(stock) or stock>=2147483647 then return redis.error_reply('INVALID_STOCK') end
redis.call('INCR',KEYS[2]); redis.call('HDEL',KEYS[3],ARGV[3])
redis.call('HSET',KEYS[4],'state','RELEASED','terminalAt',ARGV[4])
redis.call('ZREM',KEYS[5],ARGV[1]); redis.call('ZREM',KEYS[6],ARGV[1]); return 'APPLIED'
