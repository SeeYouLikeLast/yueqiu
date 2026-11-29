"""Extend only equipment V2 activities 7..12; preserve quotas, owners and orders.
Run on the production host. Contains no credentials; audit backup stays root-only.
"""
import importlib.util,json,os,subprocess,datetime
from pathlib import Path
ROOT=Path('/opt/hm-badminton/releases/20261111-permanent-equipment')
IDS=list(range(7,13)); OLD='2026-11-09 16:33:05'; NEW='9999-12-31 23:59:59'
END=int((datetime.datetime(9999,12,31,15,59,59)-datetime.datetime(1970,1,1)).total_seconds())*1000
s=importlib.util.spec_from_file_location('ops','/opt/hm-badminton/releases/20261102-equipment-v2/equipment-cutover-20261102.py');ops=importlib.util.module_from_spec(s);s.loader.exec_module(ops)
def redis(*args):
 return subprocess.check_output(['docker','exec','hm-badminton-redis','redis-cli','--raw',*map(str,args)]).decode().strip()
def gate(i):
 parts=redis('HGETALL',f'sk:v2:{{2:{i}}}:gate').split('\n');return dict(zip(parts[::2],parts[1::2]))
os.umask(0o077);ROOT.mkdir(exist_ok=True,mode=0o700)
rows=ops.sql('SELECT a.id,a.end_at,a.status,a.flow_version,s.status,s.cache_epoch FROM seckill_equipment a JOIN seckill_stock_v2 s ON s.type=2 AND s.activity_id=a.id WHERE a.id BETWEEN 7 AND 12 ORDER BY a.id').strip().splitlines()
assert len(rows)==6
for i,row in zip(IDS,rows):
 cols=row.split('\t');assert cols[0]==str(i) and cols[1] in [OLD,NEW] and cols[2:]==['1','2','OPEN','1']
gates={i:gate(i) for i in IDS}
assert all(g['state']=='OPEN' and g['epoch']=='1' and g['endAt'] in ['1794213185000',str(END)] for g in gates.values())
if not (ROOT/'before.json').exists():
 (ROOT/'before.json').write_text(json.dumps({'rows':rows,'gates':gates,'inventory':ops.sql('SELECT * FROM seckill_stock_v2 WHERE type=2 AND activity_id BETWEEN 7 AND 12 ORDER BY activity_id')},indent=2))
# 1. Persist the extended interval first. Expired Redis gates still reject new admission until step 2.
ops.sql("START TRANSACTION; UPDATE seckill_equipment SET end_at='"+NEW+"' WHERE id BETWEEN 7 AND 12 AND flow_version=2 AND status=1 AND end_at='"+OLD+"'; COMMIT;")
assert ops.sql("SELECT COUNT(*) FROM seckill_equipment WHERE id BETWEEN 7 AND 12 AND flow_version=2 AND end_at='"+NEW+"'").strip()=='6'
# 2. Validate every gate before writing any field; do not rebuild stock or reset purchase eligibility.
lua="""
for _,k in ipairs(KEYS) do
 if redis.call('TYPE',k).ok~='hash' then return redis.error_reply('INVALID_GATE') end
 local e=redis.call('HGET',k,'endAt')
 if redis.call('HGET',k,'state')~='OPEN' or redis.call('HGET',k,'epoch')~='1' or (e~=ARGV[1] and e~=ARGV[2]) then return redis.error_reply('GATE_CHANGED') end
end
for _,k in ipairs(KEYS) do redis.call('HSET',k,'endAt',ARGV[2]) end
return #KEYS
"""
result=redis('EVAL',lua,6,*[f'sk:v2:{{2:{i}}}:gate' for i in IDS],1794213185000,END)
assert result=='6',result
assert all(gate(i)['endAt']==str(END) for i in IDS)
(ROOT/'verified.json').write_text(json.dumps({'activityIds':IDS,'endAt':NEW,'endAtEpochMs':END,'databaseAndRedisUpdated':True,'stockAndOwnerKeysNotModified':True},indent=2))
print((ROOT/'verified.json').read_text())
