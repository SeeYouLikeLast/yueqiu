package com.hm.badminton.seckill.v2.service;

import com.hm.badminton.seckill.v2.mapper.*;
import com.hm.badminton.seckill.v2.model.*;
import com.hm.badminton.seckill.v2.model.V2States.*;
import com.hm.badminton.seckill.v2.support.SeckillV2Clock;
import com.hm.badminton.seckill.v2.support.SeckillV2IdAllocator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.ZoneId;
import java.util.Objects;

/** Internal-only provisioning. It never converts legacy activities or exposes an admin endpoint. */
@Service
@ConditionalOnProperty(prefix="hm.seckill-v2", name="enabled", havingValue="true")
public class SeckillV2InventoryService {
    private final SeckillStockMapper stocks;
    private final SeckillQuotaLogMapper logs;
    private final SeckillQuotaSourceMapper sources;
    private final SeckillV2IdAllocator ids;
    private final SeckillV2Clock clock;
    public SeckillV2InventoryService(SeckillStockMapper stocks, SeckillQuotaLogMapper logs,
                                    SeckillQuotaSourceMapper sources, SeckillV2IdAllocator ids, SeckillV2Clock clock) {
        this.stocks=stocks; this.logs=logs; this.sources=sources; this.ids=ids; this.clock=clock;
    }

    @Transactional
    public void allocateQuota(int type, Long activityId, Long inventoryId, int quantity, String operationId) {
        validate(type,activityId,inventoryId,quantity,operationId);
        // 1、先核对已提交操作；同编号不同参数必须拒绝，重放不得再次扣减源库存。
        QuotaLogRow previous = logs.selectByOperationId(operationId);
        if (previous != null) { checkReplay(previous,type,activityId,inventoryId,quantity); return; }

        // 2、只锁定显式创建的 PREPARING v2 库存池，不把旧活动或历史订单自动转换。
        StockRow stock = stocks.selectForUpdate(type,activityId);
        if (stock == null || stock.getStatus()!=ActivityState.PREPARING) fail("activity must have a PREPARING quota pool");
        ActivityBinding activity = sources.selectActivityForUpdate(type,activityId);
        if (activity == null || activity.getFlowVersion()!=2 || activity.getStatus()!=1 ||
                !Objects.equals(activity.getProductId(),stock.getProductId()) ||
                !Objects.equals(activity.getInventoryId(),inventoryId) ||
                !Objects.equals(stock.getInventoryId(),inventoryId) ||
                sources.countLegacyOrders(type,activityId)>0) {
            fail("activity binding is not an eligible new v2 activity");
        }
        new StockBalance(stock.getTotalStock(),stock.getAvailableStock(),stock.getLockedStock(),stock.getSoldStock());

        // 3、先写唯一操作流水，跨活动并发争用同 operationId 时核实业务键后幂等返回。
        QuotaLogRow log = new QuotaLogRow();
        log.setId(ids.nextId()); log.setOperationId(operationId); log.setType(type); log.setActivityId(activityId);
        log.setProductId(stock.getProductId()); log.setInventoryId(inventoryId); log.setAction(QuotaAction.ALLOCATE);
        log.setQuantity(quantity); log.setCreatedAt(clock.utcNow()); log.setUpdatedAt(log.getCreatedAt());
        try { logs.insertByOperationId(log); }
        catch (DuplicateKeyException duplicate) {
            // 重复键等待另一个事务提交后，必须使用当前读；普通快照读可能仍看不到其流水。
            QuotaLogRow raced = logs.selectByOperationIdForUpdate(operationId);
            if (raced == null) throw duplicate; // 非 operationId 唯一键冲突不能吞掉。
            checkReplay(raced,type,activityId,inventoryId,quantity); return;
        }

        // 4、源库存与秒杀 A/L/S 同一事务转移；任一步影响行数异常，整个事务回滚。
        int moved;
        if (type==2) moved=sources.deductEquipment(stock.getProductId(),quantity);
        else {
            // 旧场次日期/时间仍按现有中国时区解释；仅新表审计字段保存 UTC。
            var local = clock.now().atZone(ZoneId.of("Asia/Shanghai")).toLocalDateTime();
            moved=sources.deductVenue(stock.getProductId(),inventoryId,quantity,local.toLocalDate(),local.toLocalTime(),local);
        }
        if (moved!=1) fail("source inventory is insufficient or is not a real future sellable venue slot");
        if (stocks.allocate(type,activityId,quantity,log.getCreatedAt())!=1) fail("quota pool cannot accept this allocation");
    }

    private static void validate(int type, Long activityId, Long inventoryId, int quantity, String operationId) {
        if ((type!=1 && type!=2) || activityId==null || activityId<=0 || quantity<=0 ||
                (type==1 && (inventoryId==null || inventoryId<=0)) || (type==2 && inventoryId!=null) ||
                operationId==null || !operationId.matches("[A-Za-z0-9:_-]{1,64}")) {
            throw new IllegalArgumentException("invalid quota allocation command");
        }
    }
    private static void checkReplay(QuotaLogRow log,int type,Long activityId,Long inventoryId,int quantity) {
        if (log.getType()!=type || !Objects.equals(log.getActivityId(),activityId) ||
                !Objects.equals(log.getInventoryId(),inventoryId) || log.getQuantity()!=quantity ||
                log.getAction()!=QuotaAction.ALLOCATE) fail("operationId conflicts with an existing quota operation");
    }
    private static void fail(String reason) { throw new IllegalStateException(reason); }
}
