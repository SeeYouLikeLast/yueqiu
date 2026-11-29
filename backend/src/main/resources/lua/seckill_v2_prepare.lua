-- 1、只允许显式首次初始化；重复操作不得覆写正在销售的库存。
local types={'hash','string','hash','zset','zset','hash'}
for i,k in ipairs(KEYS) do if redis.call('TYPE',k).ok~='none' then return redis.error_reply('ALREADY_PREPARED') end end
local stock=tonumber(ARGV[2]); local epoch=tonumber(ARGV[1]); local start=tonumber(ARGV[6]); local finish=tonumber(ARGV[7])
if not stock or stock<0 or stock~=math.floor(stock) or not epoch or epoch<=0 or not start or not finish or finish<=start then return redis.error_reply('INVALID_ARGUMENT') end
redis.call('SET',KEYS[2],ARGV[2])
redis.call('HSET',KEYS[1],'state','OPEN','epoch',ARGV[1],'productId',ARGV[3],'inventoryId',ARGV[4],'price',ARGV[5],'startAt',ARGV[6],'endAt',ARGV[7])
return 'PREPARED'
