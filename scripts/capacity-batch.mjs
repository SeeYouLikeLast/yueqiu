import fs from 'node:fs';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
const exec=promisify(execFile), dir='logs/capacity-20261103';
const ssh=['-o','BatchMode=yes','-o','StrictHostKeyChecking=yes','-o','HostName=121.40.140.135','root@121.40.140.135'];
const remote=async command=>(await exec('ssh',[...ssh,command],{timeout:240000,maxBuffer:2e6})).stdout.trim();
const op=(...args)=>remote('python3.11 /opt/hm-badminton/capacity-20261102/capacity-server.py '+args.join(' '));
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
const stability=process.argv.includes('--stability');
const begun=Date.now(), deadline=begun+(stability?20:35)*60000;
let activity=stability?900200:900100;const results=[],summary={begun:new Date().toISOString(),results,restored:false};
const save=()=>fs.writeFileSync(dir+(stability?'/stability-summary.json':'/batch-summary.json'),JSON.stringify(summary,null,2));
async function stage(v,c,seconds){
 if(Date.now()+ (seconds+70)*1000>deadline)throw Error('Batch time budget reached; no further stage started');
 const id=activity++;
 const before=await remote("date -Iseconds; free -m; ps -p $(cat /opt/hm-badminton/capacity-20261102/backend.pid) -o pid,rss,%cpu; cat /proc/loadavg");
 const stats=[];let monitorBusy=false;const timer=setInterval(async()=>{if(monitorBusy)return;monitorBusy=true;try{stats.push({at:new Date().toISOString(),verification:JSON.parse(await op('verify',id,v)),resources:await remote('vmstat 1 2')});}catch(e){stats.push({error:String(e)});}finally{monitorBusy=false;}},30000);
 try{
  const out=await exec('node',['scripts/capacity-client.mjs',v,c,id,seconds].map(String),{timeout:(seconds+120)*1000,maxBuffer:2e6});
  const result=JSON.parse(out.stdout.trim().split('\n').at(-1));
  clearInterval(timer);while(monitorBusy)await sleep(100);
  if(v===2&&seconds>=60){await sleep(35000);result.drainedVerification=JSON.parse(await op('verify',id,v));result.drained=Number(result.drainedVerification.pending)===0&&Number(result.drainedVerification.dispatch)===0;result.pass&&=result.drained;}
  if(stability&&v===2&&seconds>=60){
   const due=stats.filter(s=>s.verification).map(s=>Number(s.verification.duePending));
   result.dueSamples=due;
   // One scan batch (20) permits normal scan timing jitter; sustained growth beyond it fails.
   result.recoveryStable=due.length>=2&&Math.max(...due.slice(1),Number(result.verification.duePending))<=due[0]+20;
   result.pass&&=result.recoveryStable;
  }
  result.resourceBefore=before;result.monitor=stats;results.push(result);save();console.log(JSON.stringify(result));return result;
 }finally{clearInterval(timer);}
}
try{
 console.log(await op('resume'));save();console.log(await op('topics'));console.log(await op('launch'));
 await exec('node',['scripts/capacity-client.mjs','users'],{timeout:120000});
 // Port opening precedes the timer probe. Require another 20 seconds and a live PID.
 let ready=false;
 for(let attempt=0;attempt<3&&!ready;attempt++){
  if(attempt)console.log(await op('launch'));
  for(let i=0;i<30;i++){
   try{const r=await fetch('http://127.0.0.1:18088/sports',{signal:AbortSignal.timeout(2000)});if(r.ok){await sleep(20000);await remote('kill -0 $(cat /opt/hm-badminton/capacity-20261102/backend.pid)');ready=true;break;}}catch{}
   await sleep(3000);
  }
  if(!ready){
   // Never launch a second live JVM; retry only after the startup verifier exited.
   const alive=await remote('if kill -0 $(cat /opt/hm-badminton/capacity-20261102/backend.pid) 2>/dev/null; then echo live; else echo exited; fi');
   if(alive==='live')throw Error('Test JVM alive but not ready; refusing duplicate launch');
  }
 }
 if(!ready)throw Error('Isolated startup verification failed after three attempts');
 if(stability){
  await stage(2,1,15);
  let best=null;
  for(const c of [3,4,5,6,7]){const r=await stage(2,c,90);if(!r.pass){summary.firstUnstable=c;break;}best=c;}
  summary.bestShort=best;save();
  if(best){const r=await stage(2,best,180);summary.validation={concurrency:best,activity:r.activity,pass:r.pass};save();}
 }else{
 await stage(1,1,15);await stage(2,1,15);
 const candidates={};
 for(const v of [1,2]){
  let best=7,failed=null;
  for(const c of [8,9,10,15,25]){const r=await stage(v,c,30);if(r.pass)best=c;else{failed=c;break;}}
  candidates[v]={best,failed};
 }
 summary.candidates=candidates;save();
 for(const v of [1,2]){
  let c=candidates[v].best;const validations=[];
  for(let repeat=0;repeat<3;repeat++){
   const r=await stage(v,c,180);validations.push({activity:r.activity,concurrency:c,pass:r.pass});
   if(!r.pass){c=Math.max(1,c-1);break;}
  }
  if(validations.some(x=>!x.pass)&&Date.now()+260000<deadline){const r=await stage(v,c,180);validations.push({activity:r.activity,concurrency:c,pass:r.pass});}
  candidates[v].validations=validations;save();
 }
 }
}catch(e){summary.error=String(e);save();console.error(e);}
finally{
 try{summary.restoreOutput=await op('restore');summary.restored=true;}catch(e){summary.restoreError=String(e);}
 summary.finished=new Date().toISOString();save();console.log(JSON.stringify({restored:summary.restored,error:summary.error,restore:summary.restoreOutput}));
}
