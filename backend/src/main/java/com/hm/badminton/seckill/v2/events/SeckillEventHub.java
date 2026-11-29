package com.hm.badminton.seckill.v2.events;

import com.hm.badminton.common.BusinessException;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/** Best-effort single-instance notifications. Database queries remain the recovery authority. */
@Component
@ConditionalOnProperty(prefix="hm.seckill-v2",name="enabled",havingValue="true")
public class SeckillEventHub {
    public record Change(String eventId,String requestId,String orderId) {}
    private final Map<Long,Set<SseEmitter>> clients=new HashMap<>();
    private final ThreadPoolExecutor senders=new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(256),r->{Thread t=new Thread(r,"seckill-sse-send");t.setDaemon(true);return t;});
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"seckill-sse-heartbeat");t.setDaemon(true);return t;});
    private final LongAdder dropped=new LongAdder();
    public SeckillEventHub(){timer.scheduleAtFixedRate(this::heartbeat,15,15,TimeUnit.SECONDS);}
    public synchronized SseEmitter connect(long user) {
        int total=clients.values().stream().mapToInt(Set::size).sum();
        if(total>=512 || clients.getOrDefault(user,Set.of()).size()>=3)throw new BusinessException(429,"通知连接过多，请稍后重试");
        // 1. Register before READY; client then queries current state to cover pre-subscription changes.
        var emitter=new SseEmitter(300_000L);
        clients.computeIfAbsent(user,k->new HashSet<>()).add(emitter);
        Runnable remove=()->remove(user,emitter);
        emitter.onCompletion(remove);emitter.onTimeout(remove);emitter.onError(e->remove.run());
        enqueue(()->send(user,emitter,"ready",Map.of("ready",true)));
        return emitter;
    }
    private synchronized void remove(long user,SseEmitter emitter){
        var set=clients.get(user);if(set!=null){set.remove(emitter);if(set.isEmpty())clients.remove(user);}
    }
    public void changed(long user,String request,String order){
        // 2. No active transaction means no notification; rollback must never announce a result.
        if(!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive())return;
        var event=new Change(UUID.randomUUID().toString(),request,order);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCommit(){enqueue(()->broadcast(user,event));}
        });
    }
    private void enqueue(Runnable task){try{senders.execute(task);}catch(RejectedExecutionException e){dropped.increment();}}
    public long droppedNotifications(){return dropped.sum();}
    private synchronized List<SseEmitter> connections(long user){return List.copyOf(clients.getOrDefault(user,Set.of()));}
    private void broadcast(long user,Change change){for(var emitter:connections(user))send(user,emitter,"seckill.changed",change);}
    private void send(long user,SseEmitter emitter,String name,Object data){
        try{emitter.send(SseEmitter.event().name(name).data(data));}
        catch(Exception e){dropped.increment();remove(user,emitter);try{emitter.complete();}catch(Exception ignored){}}
    }
    private void heartbeat(){
        Map<Long,List<SseEmitter>> snapshot=new HashMap<>();
        synchronized(this){clients.forEach((u,s)->snapshot.put(u,List.copyOf(s)));}
        snapshot.forEach((u,s)->s.forEach(e->enqueue(()->send(u,e,"heartbeat",Map.of("time",System.currentTimeMillis())))));
    }
    @PreDestroy public void stop(){
        timer.shutdownNow();senders.shutdownNow();
        List<SseEmitter> snapshot;
        synchronized(this){snapshot=clients.values().stream().flatMap(Set::stream).toList();clients.clear();}
        // Complete outside iteration: completion callbacks remove their own registration.
        snapshot.forEach(e->{try{e.complete();}catch(Exception ignored){}});
    }
}
