"""Run only on the existing server, as root. Each phase is explicit; no service restart.
Credentials and backup data remain on the server. Never expose the release directory via nginx.
"""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import zipfile

ROOT = Path('/opt/hm-badminton/releases/20261102-equipment-v2')
TEST_DB = 'hm_equipment_cutover_check_20261102'

def run(args, data=None):
    p = subprocess.run(args, input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if p.returncode:
        (ROOT / 'last-error.log').write_bytes(p.stdout + p.stderr)
        raise RuntimeError('Command failed; see root-only last-error.log')
    return p.stdout

def sql(query, schema='hm_badminton'):
    return run(['docker','exec','-i','hm-badminton-mysql','sh','-c',
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot --default-character-set=utf8mb4 -N -B "$@"',
        'sh',schema], query.encode()).decode()

def redis(*args):
    return run(['docker','exec','hm-badminton-redis','redis-cli','-n','15','--raw',*map(str,args)]).decode().strip()

def snapshot():
    # Preserve complete venue/activity and legacy order data, not merely their row counts.
    return {table:hashlib.sha256(sql('SELECT * FROM '+table+' ORDER BY id').encode()).hexdigest()
        for table in ['seckill_venue','venue_inventory','order_seckill_equipment','order_seckill_venue']}

def java(mode, rehearsal=False):
    env=os.environ.copy()
    for line in Path('/etc/hm-badminton/app.env').read_text().splitlines():
        if line and not line.startswith('#') and '=' in line:
            key,value=line.split('=',1);env[key]=value.strip().strip('"').strip("'")
    env.pop('JAVA_TOOL_OPTIONS',None)
    env['REDIS_DATABASE']='15' if rehearsal else '0'
    if rehearsal:
        assert '/hm_badminton' in env['MYSQL_URL']
        env['MYSQL_URL']=env['MYSQL_URL'].replace('/hm_badminton','/'+TEST_DB,1)
    p=subprocess.run(['/usr/bin/java','-Xms32m','-Xmx128m','-XX:ActiveProcessorCount=2','-cp',
        str(ROOT/'tool/BOOT-INF/classes')+':'+str(ROOT/'tool/BOOT-INF/lib/*'),
        'com.hm.badminton.seckill.v2.ops.EquipmentV2CutoverMain',mode],env=env,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
    name=('rehearsal-' if rehearsal else 'production-')+mode+'.log'
    (ROOT/name).write_bytes(p.stdout+p.stderr)
    if p.returncode: raise RuntimeError('Tool failed; see '+name)
    lines=p.stdout.decode().splitlines()
    return next(line for line in reversed(lines) if line.startswith(('PREPARED ','PUBLISHED ','ACTIVITIES ')))

def backup():
    if (ROOT/'backup.ok').exists(): print('Backup already exists');return
    target=ROOT/'backup';target.mkdir(mode=0o700,exist_ok=True)
    dump=run(['docker','exec','hm-badminton-mysql','sh','-c',
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot --single-transaction --routines --triggers --set-gtid-purged=OFF hm_badminton'])
    assert b'-- Dump completed on' in dump and len(dump)>10000
    (target/'database.sql').write_bytes(dump)
    run(['tar','czf',str(target/'frontend.tgz'),'-C','/var/www/hm-badminton','.'])
    (target/'protected-snapshot.json').write_text(json.dumps(snapshot()))
    (target/'equipment-before.tsv').write_text(sql('SELECT s.*,e.stock product_stock FROM seckill_equipment s JOIN equipment e ON e.id=s.equipment_id ORDER BY s.id'))
    (target/'backend.sha256').write_text(hashlib.sha256(Path('/opt/hm-badminton/backend/app.jar').read_bytes()).hexdigest())
    (ROOT/'backup.ok').write_text('verified dump completion')
    print('Database/frontend backed up; protected table fingerprints saved')

def stage():
    assert (ROOT/'backup.ok').exists()
    # Extract only application classes/dependencies; do not run the Spring Boot main class.
    with zipfile.ZipFile('/opt/hm-badminton/backend/app.jar') as z:
        for member in z.namelist():
            if member.startswith(('BOOT-INF/classes/','BOOT-INF/lib/')): z.extract(member,ROOT/'tool')
    with tarfile.open(ROOT/'equipment-cutover-ops.tgz') as t: t.extractall(ROOT/'tool/BOOT-INF/classes',filter='data')
    with tarfile.open(ROOT/'equipment-cutover-frontend.tgz') as t: t.extractall(ROOT/'frontend',filter='data')
    print('Tool and frontend staged; running backend unchanged')

def rehearse():
    assert (ROOT/'backup.ok').exists()
    assert redis('DBSIZE')=='0', 'Redis rehearsal DB is not empty'
    assert sql("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='"+TEST_DB+"'").strip()=='0'
    sql('CREATE DATABASE '+TEST_DB+' CHARACTER SET utf8mb4')
    sql((ROOT/'backup/database.sql').read_text(),TEST_DB)
    print(java('prepare',True));print(java('prepare',True))
    print(java('publish',True));print(java('publish',True))
    assert sql('SELECT SUM(total_stock) FROM seckill_stock_v2 WHERE type=2',TEST_DB).strip()=='146'
    assert sql('SELECT COUNT(*) FROM seckill_stock_v2 WHERE type=1',TEST_DB).strip()=='0'
    (ROOT/'rehearsal.ok').write_text('MySQL/Redis prepare and publish replay passed')

def frontend():
    assert (ROOT/'rehearsal.ok').exists()
    # Content-addressed assets first, index last. Keep old files for open browser tabs.
    import shutil
    source=ROOT/'frontend';target=Path('/var/www/hm-badminton')
    for f in source.rglob('*'):
        if not f.is_file() or f.name=='index.html': continue
        dest=target/f.relative_to(source);dest.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(f,dest);dest.chmod(0o644)
    temp=target/'index.html.next';shutil.copyfile(source/'index.html',temp);temp.chmod(0o644);os.replace(temp,target/'index.html')
    (ROOT/'frontend.ok').write_text('index replaced')
    print('Equipment entry published')

def verify():
    assert snapshot()==json.loads((ROOT/'backup/protected-snapshot.json').read_text()), 'Protected tables changed; inspect'
    assert hashlib.sha256(Path('/opt/hm-badminton/backend/app.jar').read_bytes()).hexdigest()==(ROOT/'backup/backend.sha256').read_text()
    result=java('inspect');activities=json.loads(result.removeprefix('ACTIVITIES '))
    assert len(activities)==6 and all(a['flowVersion']==2 and a['purchasable'] for a in activities)
    assert all(a['endAt']-a['startAt']==7*86400000 for a in activities)
    (ROOT/'verification.json').write_text(json.dumps({'activities':activities,'protectedTablesUnchanged':True,'backendUnchanged':True},ensure_ascii=False,indent=2))
    print(result);print('Venue data, legacy orders and backend binary unchanged')

if __name__=='__main__':
    os.umask(0o077);ROOT.mkdir(mode=0o700,parents=True,exist_ok=True)
    phase=sys.argv[1]
    if phase in ('backup','stage','rehearse','frontend','verify'): globals()[phase]()
    elif phase in ('prepare','publish'):
        assert (ROOT/'rehearsal.ok').exists() and (ROOT/'frontend.ok').exists()
        print(java(phase))
    elif phase=='inspect': print(java('inspect'))
    else: raise ValueError('Unknown explicit phase')
