-- 1、所有类型与数值在第一次写入前验证，Lua 运行错误不会自动回滚。
local types={'hash','string','hash','hash','zset','zset','hash'}
for i,k in ipairs(KEYS) do local t=redis.call('TYPE',k).ok; if t~='none' and t~=types[i] then return redis.error_reply('WRONGTYPE '..i) end end
local m=cjson.decode(ARGV[1])
local function out(c,r,o,s) return cjson.encode({code=c,requestId=r or m.requestId,orderId=o,state=s}) end
local epoch=redis.call('HGET',KEYS[1],'epoch')
if epoch~=tostring(m.epoch) then return out('EPOCH_MISMATCH') end
-- 2、先恢复原请求/当前用户原凭证，售罄不能覆盖已受理的结果。
if redis.call('EXISTS',KEYS[4])==1 then
 local old=cjson.decode(redis.call('HGET',KEYS[4],'message'))
 if old.userId~=m.userId or old.type~=m.type or old.activityId~=m.activityId or old.payloadHash~=m.payloadHash then return out('PAYLOAD_CONFLICT') end
 return out('EXISTING_REQUEST',old.requestId,old.orderId,redis.call('HGET',KEYS[4],'state'))
end
local owner=redis.call('HGET',KEYS[3],m.userId)
if owner then return out('EXISTING_OWNER',string.sub(owner,1,36)) end
local gate=redis.call('HGET',KEYS[1],'state')
if gate~='OPEN' then return out(gate=='PAUSED' and 'PAUSED' or 'NOT_OPEN') end
local start=tonumber(redis.call('HGET',KEYS[1],'startAt')); local finish=tonumber(redis.call('HGET',KEYS[1],'endAt'))
local stock=tonumber(redis.call('GET',KEYS[2]))
if not start or not finish or not stock or stock<0 or stock~=math.floor(stock) or stock>2147483647 then return redis.error_reply('INVALID_NUMERIC') end
if m.admittedAt<start or m.admittedAt>=finish then return out('NOT_OPEN') end
-- 2.1、Boot NON_NULL 会省略装备 inventoryId；仅装备允许缺省，场所仍必须有匹配的真实场次编号。
local inventory=m.inventoryId
if m.type==2 and (inventory==nil or inventory==cjson.null) then inventory='' end
if m.type==1 and (inventory==nil or inventory==cjson.null or inventory=='') then return out('PAYLOAD_CONFLICT') end
if redis.call('HGET',KEYS[1],'productId')~=m.productId or redis.call('HGET',KEYS[1],'price')~=m.amount or
 redis.call('HGET',KEYS[1],'inventoryId')~=inventory then return out('PAYLOAD_CONFLICT') end
if stock==0 then return out('SOLD_OUT') end
-- 3、库存、owner、不可过期凭证与两恢复索引在同一活动槽内原子建立。
redis.call('DECR',KEYS[2]); redis.call('HSET',KEYS[3],m.userId,m.requestId..':HELD')
redis.call('HSET',KEYS[4],'message',ARGV[1],'requestId',m.requestId,'userId',m.userId,'epoch',epoch,'state','RESERVED','publishAttempts','0','leaseUntil','0')
redis.call('HSET',KEYS[7],m.requestId,epoch)
redis.call('ZADD',KEYS[5],m.admittedAt,m.requestId); redis.call('ZADD',KEYS[6],m.admissionExpireAt,m.requestId)
return out('ACCEPTED',m.requestId,m.orderId,'RESERVED')
