package com.hm.badminton.service.trade.impl;
import com.hm.badminton.common.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.stereotype.Component;

/** Always active: disabling v2 cannot give allocated quota back to the legacy submit path. */
@Component
public class LegacySeckillGuard {
    private final JdbcTemplate jdbc;
    public LegacySeckillGuard(JdbcTemplate jdbc) {this.jdbc=jdbc;}
    private String table(int type){if(type!=1 && type!=2)throw new IllegalArgumentException("type");return type==1?"seckill_venue":"seckill_equipment";}
    private boolean migrated(String table) {
        // 1、每次读取当前连接的表能力；未迁移部署不访问新列，迁移后关闭开关仍强制隔离。
        return Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>)c->{
            var metadata=c.getMetaData(); String escape=metadata.getSearchStringEscape();
            String exactTable=metadata.storesUpperCaseIdentifiers()?table.toUpperCase(java.util.Locale.ROOT):table;
            String column=metadata.storesUpperCaseIdentifiers()?"FLOW_VERSION":"flow_version";
            try(var rs=metadata.getColumns(c.getCatalog(),c.getSchema(),exactTable.replace("_",escape+"_"),column.replace("_",escape+"_"))) {
                while(rs.next()) if(table.equalsIgnoreCase(rs.getString("TABLE_NAME")) && "flow_version".equalsIgnoreCase(rs.getString("COLUMN_NAME")))return true;
                return false;
            }
        }));
    }
    public boolean isV1(int type,long id) {
        String table=table(type); if(!migrated(table))return true;
        var versions=jdbc.queryForList("select flow_version from "+table+" where id=?",Integer.class,id);
        return !versions.isEmpty() && versions.getFirst()==1;
    }
    public void requireV1(int type,long id) {
        String table=table(type); boolean migrated=migrated(table);
        // 2、旧消费者在自己的库存事务内锁活动；不能把 v2 额度写回旧订单/普通库存。
        var values=jdbc.queryForList("select "+(migrated?"flow_version":"1")+" from "+table+" where id=? for update",Integer.class,id);
        if(values.isEmpty() || values.getFirst()!=1)throw new BusinessException(404,"秒杀活动不存在");
    }
}
