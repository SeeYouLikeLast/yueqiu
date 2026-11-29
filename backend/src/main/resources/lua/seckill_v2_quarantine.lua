local types={'hash','string','hash','hash','zset','zset','hash'}
for i,k in ipairs(KEYS) do local t=redis.call('TYPE',k).ok; if t~='none' and t~=types[i] then return redis.error_reply('WRONGTYPE '..i) end end
if redis.call('EXISTS',KEYS[4])==0 then return 'MISSING' end
if redis.call('HGET',KEYS[4],'requestId')~=ARGV[1] or redis.call('HGET',KEYS[4],'epoch')~=ARGV[2] or
   redis.call('HGET',KEYS[4],'userId')~=ARGV[3] then return 'OWNER_MISMATCH' end
if redis.call('HGET',KEYS[3],ARGV[3])~=ARGV[1]..':HELD' then return 'OWNER_MISMATCH' end
-- 1、人工隔离已经持久化后，仅移出自动扫描索引；原凭证、owner 和库存保持原样。
local already=redis.call('HGET',KEYS[4],'manual')=='1'
redis.call('HSET',KEYS[4],'manual','1','lastErrorCode','REQUEST_IDENTITY_CONFLICT','leaseToken','','leaseUntil','0')
redis.call('ZREM',KEYS[5],ARGV[1]); redis.call('ZREM',KEYS[6],ARGV[1])
if already then return 'ALREADY' end
return 'APPLIED'
