"""Disposable capacity environment; production restore is a separately scheduled watchdog."""
import importlib.util,json,os,subprocess,sys,time,hashlib,urllib.request
from pathlib import Path
ROOT=Path('/opt/hm-badminton/capacity-20261102')
DB='hm_capacity_20261102'
spec=importlib.util.spec_from_file_location('ops','/opt/hm-badminton/releases/20261102-equipment-v2/equipment-cutover-20261102.py')
ops=importlib.util.module_from_spec(spec);spec.loader.exec_module(ops)
def run(*args): return subprocess.check_output(args,stderr=subprocess.STDOUT).decode().strip()
def sql(q): return ops.sql(q,DB).strip()
def redis(*args): return run('docker','exec','hm-capacity-redis','redis-cli','--raw',*map(str,args))
def snapshot():
    tables=ops.sql('SHOW TABLES').splitlines()
    return {t:hashlib.sha256(ops.sql('SELECT * FROM `'+t+'` ORDER BY 1').encode()).hexdigest() for t in tables}
def prepare():
    ROOT.mkdir(mode=0o700,exist_ok=True)
    assert not (ROOT/'started').exists()
    (ROOT/'nginx.conf').write_bytes(Path('/etc/nginx/conf.d/hm-badminton.conf').read_bytes())
    dump=ops.run(['docker','exec','hm-badminton-mysql','sh','-c','MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --no-data --set-gtid-purged=OFF hm_badminton'])
    assert ops.sql("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='"+DB+"'").strip()=='0'
    ops.sql('CREATE DATABASE '+DB+' CHARACTER SET utf8mb4');ops.sql(dump.decode(),DB)
    sql("insert into seckill_id_segment_v2 values('global',5000000000000000000)")
    sql("insert into equipment_categories(id,sport_code,name,icon) values(900000,'capacity','Capacity only','')")
    broker=Path('/opt/hm-badminton/deploy/production/rocketmq/broker.conf').read_text().replace('rocketmq-namesrv:9876','hm-capacity-namesrv:9876').replace('autoCreateTopicEnable=false','autoCreateTopicEnable=true').replace('autoCreateSubscriptionGroup=false','autoCreateSubscriptionGroup=true')
    (ROOT/'broker.conf').write_text(broker);os.chmod(ROOT/'broker.conf',0o644);os.chmod(ROOT,0o700)
    print('Prepared isolated empty schema and exact restore configuration')
def start():
    assert not (ROOT/'started').exists()
    run('systemd-run','--unit=hm-capacity-watchdog','--on-active=50m','/usr/bin/python3.11',str(ROOT/'capacity-server.py'),'restore')
    conf=(ROOT/'nginx.conf').read_text().replace('server_name 121.40.140.135;','server_name 121.40.140.135;\n    return 503;')
    Path('/etc/nginx/conf.d/hm-badminton.conf').write_text(conf);run('nginx','-t');run('systemctl','reload','nginx')
    (ROOT/'started').write_text(str(time.time()))
    run('systemctl','stop','hm-badminton')
    (ROOT/'production-fingerprint.json').write_text(json.dumps(snapshot()))
    for name in ['hm-badminton-rocketmq-broker','hm-badminton-rocketmq-namesrv']: run('docker','stop',name)
    run('docker','network','create','hm-capacity-net')
    run('docker','run','-d','--name','hm-capacity-redis','--network','hm-capacity-net','-p','127.0.0.1:26379:6379','redis:7.4')
    run('docker','run','-d','--name','hm-capacity-namesrv','--network','hm-capacity-net','-p','127.0.0.1:9876:9876','-e','JAVA_OPT_EXT=-server -Xms32m -Xmx48m -Xmn16m -Xss256k -XX:MaxDirectMemorySize=16m -XX:MaxMetaspaceSize=48m -XX:ReservedCodeCacheSize=24m','apache/rocketmq:5.3.2','sh','mqnamesrv')
    run('docker','run','-d','--name','hm-capacity-broker','--network','hm-capacity-net','-p','127.0.0.1:10909:10909','-p','127.0.0.1:10911:10911','-p','127.0.0.1:10912:10912','-v',str(ROOT/'broker.conf')+':/home/rocketmq/conf/broker.conf:ro','-e','NAMESRV_ADDR=hm-capacity-namesrv:9876','-e','TZ=Asia/Shanghai','-e','JAVA_OPT_EXT=-server -Xms64m -Xmx128m -Xmn32m -Xss256k -XX:MaxDirectMemorySize=96m -XX:MaxMetaspaceSize=64m -XX:ReservedCodeCacheSize=32m -XX:-AlwaysPreTouch','apache/rocketmq:5.3.2','sh','mqbroker','-c','/home/rocketmq/conf/broker.conf')
    print('Maintenance active; production stopped; test MQ starting')
def launch():
    env=os.environ.copy()
    for line in Path('/etc/hm-badminton/app.env').read_text().splitlines():
        if line and not line.startswith('#') and '=' in line:
            k,v=line.split('=',1);env[k]=v.strip().strip('"').strip("'")
    env['MYSQL_URL']=env['MYSQL_URL'].replace('/hm_badminton','/'+DB,1)
    env.update(REDIS_PORT='26379',SECKILL_MQ_ENABLED='true',SECKILL_SYNC_FALLBACK_ENABLED='false')
    args=['/usr/bin/java','-Drocketmq.log.root='+str(ROOT/'mqlogs'),'-jar','/opt/hm-badminton/backend/app.jar','--hm.seckill.mq-enabled=true','--hm.seckill.sync-fallback-enabled=false','--spring.sql.init.mode=never','--spring.data.redis.port=26379','--server.address=127.0.0.1','--server.port=18088','--spring.mail.host=127.0.0.1','--spring.mail.port=1','--hm.agent.enabled=false']
    log=open(ROOT/'backend.log','ab');p=subprocess.Popen(args,env=env,stdout=log,stderr=log,start_new_session=True)
    (ROOT/'backend.pid').write_text(str(p.pid));print('Test backend launched pid='+str(p.pid))
def resume():
    assert (ROOT/'restored').exists(), 'Previous window was not restored'
    stamp=str(int(time.time()))
    for name in ['started','restored','production-fingerprint.json','production-unchanged.json','backend.pid']:
        path=ROOT/name
        if path.exists(): path.rename(ROOT/(name+'.'+stamp))
    (ROOT/'nginx.conf').write_bytes(Path('/etc/nginx/conf.d/hm-badminton.conf').read_bytes())
    unit='hm-capacity-watchdog-'+stamp;(ROOT/'watchdog-unit').write_text(unit)
    run('systemd-run','--unit='+unit,'--on-active=40m','/usr/bin/python3.11',str(ROOT/'capacity-server.py'),'restore')
    conf=(ROOT/'nginx.conf').read_text().replace('server_name 121.40.140.135;','server_name 121.40.140.135;\n    return 503;')
    Path('/etc/nginx/conf.d/hm-badminton.conf').write_text(conf);run('nginx','-t');run('systemctl','reload','nginx')
    (ROOT/'started').write_text(str(time.time()));run('systemctl','stop','hm-badminton')
    (ROOT/'production-fingerprint.json').write_text(json.dumps(snapshot()))
    for name in ['hm-badminton-rocketmq-broker','hm-badminton-rocketmq-namesrv']: run('docker','stop',name)
    for name in ['hm-capacity-redis','hm-capacity-namesrv','hm-capacity-broker']: run('docker','start',name)
    print('New isolated maintenance window started;40minute watchdog armed')
def topics():
    for topic in ['hm-seckill-order','hm-seckill-v2-create','hm-seckill-v2-timeout','hm-seckill-v2-mail']:
        run('docker','exec','hm-capacity-broker','sh','mqadmin','updateTopic','-n','hm-capacity-namesrv:9876','-b','127.0.0.1:10911','-t',topic,'-r','1','-w','1')
    print('All test topics explicitly provisioned')
def fixture():
    activity,version,count=map(int,sys.argv[2:5]);assert 900000<=activity<999999 and version in (1,2) and count<=20000
    sql(f"insert into equipment(id,sport_code,category_id,name,brand,cover_url,price,stock) values({activity},'capacity',900000,'CAPACITY {activity}','test','',1.00,{count if version==1 else 0})")
    sql(f"insert into seckill_equipment(id,equipment_id,seckill_price,stock,start_at,end_at,status,flow_version) values({activity},{activity},1.00,{count if version==1 else 0},DATE_ADD(UTC_TIMESTAMP(),INTERVAL 7 HOUR),DATE_ADD(UTC_TIMESTAMP(),INTERVAL 10 HOUR),1,{version})")
    if version==2:
        sql(f"insert into seckill_stock_v2(type,activity_id,product_id,total_stock,available_stock,status,created_at,updated_at) values(2,{activity},{activity},{count},{count},'OPEN',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))")
        p=f'sk:v2:{{2:{activity}}}';redis('SET',p+':e:1:stock',count);now=int(time.time()*1000)
        redis('HSET',p+':gate','state','OPEN','epoch',1,'productId',activity,'inventoryId','','price','1.00','startAt',now-3600000,'endAt',now+7200000)
    else: redis('SET',f'seckill:stock:2:{activity}',count)
    print(json.dumps({'activity':activity,'version':version,'stock':count}))
def users():
    count=int(sys.argv[2]);assert count<=20000
    import uuid
    tokens=[uuid.uuid4().hex for _ in range(count)]
    for start in range(0,count,1000):
        sql("insert ignore into users(id,email,username,password_hash,nickname) values"+','.join(f"({900000+i},NULL,'capacity{i}','disabled-capacity','Capacity')" for i in range(start,min(start+1000,count))))
    protocol=bytearray()
    for i,t in enumerate(tokens):
        for cmd in [['HSET','login:token:'+t,'id',str(900000+i),'city','capacity'],['EXPIRE','login:token:'+t,'7200']]:
            protocol.extend(('*'+str(len(cmd))+'\r\n').encode())
            for v in cmd: b=v.encode();protocol.extend(('$'+str(len(b))+'\r\n').encode()+b+b'\r\n')
    ops.run(['docker','exec','-i','hm-capacity-redis','redis-cli','--pipe'],bytes(protocol))
    print(json.dumps(tokens))
def verify():
    a,v=map(int,sys.argv[2:4]);assert a>=900000
    if v==1:
        print(json.dumps({'orders':sql(f'select count(*) from order_seckill_equipment where seckill_id={a}'),'distinctUsers':sql(f'select count(distinct user_id) from order_seckill_equipment where seckill_id={a}'),'stock':sql(f'select stock from seckill_equipment where id={a}'),'redisStock':redis('GET',f'seckill:stock:2:{a}')}))
    else:
        print(json.dumps({'orders':sql(f'select count(*) from seckill_order_v2 where activity_id={a}'),'distinctUsers':sql(f'select count(distinct user_id) from seckill_order_v2 where activity_id={a}'),'stock':sql(f'select total_stock,available_stock,locked_stock,sold_stock from seckill_stock_v2 where activity_id={a}'),'redisStock':redis('GET',f'sk:v2:{{2:{a}}}:e:1:stock'),'requests':sql(f'select status,count(*) from seckill_request_v2 where activity_id={a} group by status'),'pending':redis('ZCARD',f'sk:v2:{{2:{a}}}:e:1:pending'),'duePending':redis('ZCOUNT',f'sk:v2:{{2:{a}}}:e:1:pending','-inf',int(time.time()*1000)),'dispatch':redis('ZCARD',f'sk:v2:{{2:{a}}}:e:1:dispatch')}))
def restore():
    if (ROOT/'backend.pid').exists():
        pid=int((ROOT/'backend.pid').read_text())
        try:
            if '18088' in Path(f'/proc/{pid}/cmdline').read_text(): os.kill(pid,15)
        except FileNotFoundError: pass
        time.sleep(5)
    for name in ['hm-capacity-broker','hm-capacity-namesrv','hm-capacity-redis']:
        subprocess.run(['docker','stop',name],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    for name in ['hm-badminton-rocketmq-namesrv','hm-badminton-rocketmq-broker']: run('docker','start',name)
    if (ROOT/'production-fingerprint.json').exists():
        same=snapshot()==json.loads((ROOT/'production-fingerprint.json').read_text());(ROOT/'production-unchanged.json').write_text(json.dumps({'unchanged':same}));print('Production database unchanged='+str(same))
    run('systemctl','start','hm-badminton')
    for _ in range(90):
        try:
            with urllib.request.urlopen('http://127.0.0.1:8088/sports',timeout=3) as r:
                if r.status==200: break
        except Exception: time.sleep(2)
    else: raise RuntimeError('Production health failed; maintenance stays active')
    Path('/etc/nginx/conf.d/hm-badminton.conf').write_bytes((ROOT/'nginx.conf').read_bytes());run('nginx','-t');run('systemctl','reload','nginx')
    (ROOT/'restored').write_text(str(time.time()));subprocess.run(['systemctl','stop',((ROOT/'watchdog-unit').read_text() if (ROOT/'watchdog-unit').exists() else 'hm-capacity-watchdog')+'.timer'])
    print('Production restored and public nginx healthy')
if __name__=='__main__':
    os.umask(0o077)
    globals()[sys.argv[1]]()
