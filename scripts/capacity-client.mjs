// External closed-loop distinct-user load generator. Credentials only in ignored logs.
import fs from 'node:fs';
import {execFileSync} from 'node:child_process';
import {randomUUID} from 'node:crypto';
const ssh=['-o','BatchMode=yes','-o','StrictHostKeyChecking=yes','-o','HostName=121.40.140.135','root@121.40.140.135'];
const command=(...args)=>execFileSync('ssh',[...ssh,'python3.11 /opt/hm-badminton/capacity-20261102/capacity-server.py '+args.join(' ')],{encoding:'utf8',timeout:120000});
const dir='logs/capacity-20261103';fs.mkdirSync(dir,{recursive:true});
const mode=process.argv[2];
if(mode==='users'){fs.writeFileSync(dir+'/tokens.json',command('users',10000));console.log('10000 dedicated synthetic sessions created');process.exit(0);}
const [version,concurrency,activity,seconds]=process.argv.slice(2).map(Number);
if(![1,2].includes(version)||!concurrency||activity<900000)throw Error('args: version concurrency activity seconds');
command('fixture',activity,version,10000);
const tokens=JSON.parse(fs.readFileSync(dir+'/tokens.json','utf8'));
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
const base='http://127.0.0.1:18088';
async function api(path,token,body){let start=performance.now();try{let r=await fetch(base+path,{method:body?'POST':'GET',headers:{Authorization:'Bearer '+token,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(15000)});return {status:r.status,json:await r.json(),ms:performance.now()-start};}catch(e){return {status:0,error:e.name,ms:performance.now()-start};}}
const baseline=[];for(let i=0;i<10;i++)baseline.push((await api('/sports',tokens[0])).ms);
const samples=[];let issued=0,pollRequests=0;const start=performance.now(),end=start+seconds*1000;
async function worker(){while(performance.now()<end&&issued<tokens.length){const i=issued++,token=tokens[i],requestId=randomUUID(),began=performance.now();
 const path=version===2?`/seckill/v2/2/${activity}/requests`:`/seckill/2/${activity}`;
 const submit=await api(path,token,version===2?{requestId}:{});
 const sample={i,startedMs:began-start,submitMs:submit.ms,http:submit.status,error:submit.error,code:submit.json?.code,message:submit.json?.message,visibleMs:null,state:submit.json?.data?.state};
 if(submit.json?.code===0&&submit.status>=200&&submit.status<300){
   while(performance.now()-began<15000){
     const poll=await api(version===2?`${path}/${requestId}`:'/orders/2',token);pollRequests++;
     if(poll.json?.code===0&&(version===2?poll.json.data?.state==='ORDER_CREATED':poll.json.data?.some(x=>x.title===`CAPACITY ${activity}`))){sample.visibleMs=performance.now()-began;break;}
     if(version===2&&['FAILED','CLOSED'].includes(poll.json?.data?.state)){sample.state=poll.json.data.state;break;}
     await sleep(1000);
   }
 }
 samples.push(sample);
}}
await Promise.all(Array.from({length:concurrency},worker));
const elapsed=(performance.now()-start)/1000;
await sleep(7000);const verification=JSON.parse(command('verify',activity,version));
const percentile=(xs,p)=>{let a=[...xs].sort((a,b)=>a-b);return a.length?a[Math.ceil(a.length*p)-1]:null};
const accepted=samples.filter(s=>s.code===0&&s.http>=200&&s.http<300),visible=samples.filter(s=>s.visibleMs!==null);
const result={finishedAt:new Date().toISOString(),version,concurrency,activity,seconds,elapsed,stopReason:issued>=tokens.length?"user-pool-exhausted":"duration-reached",requests:issued,accepted:accepted.length,visible:visible.length,unexpectedErrors:issued-accepted.length,errorRate:(issued-accepted.length)/issued,rps:issued/elapsed,pollRequests,submitP95:percentile(samples.map(s=>s.submitMs),.95),submitP99:percentile(samples.map(s=>s.submitMs),.99),visibleP95:percentile(visible.map(s=>s.visibleMs),.95),visibleP99:percentile(visible.map(s=>s.visibleMs),.99),networkBaselineP50:percentile(baseline,.5),verification};
result.invariants=Number(verification.orders)===accepted.length&&Number(verification.distinctUsers)===accepted.length;
if(version===1)result.invariants&&=Number(verification.stock)+Number(verification.orders)===10000&&Number(verification.redisStock)===Number(verification.stock);
else{const [total,available,locked,sold]=verification.stock.split('\t').map(Number);result.invariants&&=total===available+locked+sold&&locked===Number(verification.orders)&&Number(verification.redisStock)===available;}
result.pass=result.submitP95<=500&&result.submitP99<=1000&&result.errorRate<.01&&visible.length===accepted.length&&result.visibleP95<=3000&&result.visibleP99<=10000&&result.invariants;
fs.writeFileSync(`${dir}/${activity}.json`,JSON.stringify({result,samples},null,2));console.log(JSON.stringify(result));
