-- Explicit one-time MySQL 8.0.16+ migration; run after backing up existing schema.
-- Not referenced by Spring SQL initialization. No legacy rows/orders are converted.
-- All datetime(3) values are UTC, supplied by the application. CHECK requires MySQL 8.0.16+.
-- 1、仅新增活动字段，默认保留 v1；v2 场所活动必须绑定真实库存。
ALTER TABLE seckill_equipment ADD COLUMN flow_version tinyint NOT NULL DEFAULT 1;
ALTER TABLE seckill_equipment ADD CONSTRAINT chk_equipment_flow CHECK (flow_version IN (1,2));
ALTER TABLE seckill_venue ADD COLUMN flow_version tinyint NOT NULL DEFAULT 1;
ALTER TABLE seckill_venue ADD COLUMN inventory_id bigint NULL;
ALTER TABLE seckill_venue ADD CONSTRAINT chk_venue_flow CHECK (flow_version IN (1,2));
ALTER TABLE seckill_venue ADD CONSTRAINT chk_venue_v2_inventory CHECK (flow_version=1 OR inventory_id IS NOT NULL);

CREATE TABLE seckill_request_v2 (
  request_id varchar(36) character set ascii collate ascii_bin primary key,
  user_id bigint not null, activity_id bigint not null, type tinyint not null,
  order_id bigint null unique, payload_hash char(64) character set ascii collate ascii_bin not null,
  status varchar(32) not null, admitted_at datetime(3) not null, admission_expire_at datetime(3) not null,
  reason_code varchar(64) null, redis_epoch bigint not null,
  redis_action varchar(16) not null default 'NONE', redis_sync_state varchar(16) not null default 'NONE',
  redis_retry_count int not null default 0, redis_next_retry_at datetime(3) null,
  redis_lease_token varchar(36) character set ascii collate ascii_bin null, redis_lease_until datetime(3) null, last_error_code varchar(64) null,
  created_at datetime(3) not null,
  updated_at datetime(3) not null,
  check(type in (1,2)), check(status in ('RECEIVED','ORDER_CREATED','FAILED','CLOSED')),
  check(redis_action in ('NONE','CONFIRM','RELEASE')), check(redis_sync_state in ('NONE','PENDING','DONE','MANUAL')),
  check(redis_retry_count >= 0), check(redis_epoch > 0), check(admission_expire_at > admitted_at),
  key idx_request_user(user_id,type,activity_id,created_at),
  key idx_request_redis(redis_sync_state,redis_next_retry_at)
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE seckill_stock_v2 (
  type tinyint not null, activity_id bigint not null, product_id bigint not null, inventory_id bigint null,
  total_stock int not null default 0, available_stock int not null default 0,
  locked_stock int not null default 0, sold_stock int not null default 0,
  status varchar(16) not null, cache_epoch bigint not null default 1, version bigint not null default 0,
  created_at datetime(3) not null,
  updated_at datetime(3) not null, primary key(type,activity_id),
  check(type in (1,2)), check((type=1 and inventory_id is not null) or (type=2 and inventory_id is null)),
  check(total_stock >= 0 and available_stock >= 0 and locked_stock >= 0 and sold_stock >= 0),
  check(cast(total_stock as decimal(20,0))=cast(available_stock as decimal(20,0))+locked_stock+sold_stock),
  check(status in ('PREPARING','OPEN','PAUSED','ENDED')), check(cache_epoch > 0), check(version >= 0)
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE seckill_quota_log_v2 (
  id bigint primary key, operation_id varchar(64) character set ascii collate ascii_bin not null unique,
  type tinyint not null, activity_id bigint not null, product_id bigint not null, inventory_id bigint null,
  action varchar(16) not null, quantity int not null, created_at datetime(3) not null,
  updated_at datetime(3) not null,
  check(type in (1,2)), check((type=1 and inventory_id is not null) or (type=2 and inventory_id is null)),
  check(action in ('ALLOCATE','RETURN')), check(quantity > 0), key idx_quota_activity(type,activity_id,created_at)
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE seckill_qualification_v2 (
  type tinyint not null, activity_id bigint not null, user_id bigint not null,
  owner_request_id varchar(36) character set ascii collate ascii_bin null, order_id bigint null, status varchar(16) not null,
  version bigint not null default 0, created_at datetime(3) not null,
  updated_at datetime(3) not null, primary key(type,activity_id,user_id),
  check(type in (1,2)), check(status in ('FREE','HELD','PURCHASED')),
  check((status='FREE' and owner_request_id is null and order_id is null) or (status in ('HELD','PURCHASED') and owner_request_id is not null and order_id is not null))
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE seckill_order_v2 (
  id bigint primary key, request_id varchar(36) character set ascii collate ascii_bin not null unique,
  order_no varchar(64) character set ascii collate ascii_bin not null unique, type tinyint not null, activity_id bigint not null,
  user_id bigint not null, product_id bigint not null, inventory_id bigint null, product_snapshot json not null,
  quantity int not null default 1, amount decimal(10,2) not null, currency char(3) not null default 'CNY',
  status varchar(16) not null, pay_expire_at datetime(3) not null, close_check_at datetime(3) not null,
  timeout_event_id varchar(96) character set ascii collate ascii_bin not null unique, timeout_publish_state varchar(16) not null default 'PENDING',
  timeout_publish_attempts int not null default 0, timeout_next_publish_at datetime(3) null,
  timeout_lease_token varchar(36) character set ascii collate ascii_bin null, timeout_lease_until datetime(3) null,
  close_next_retry_at datetime(3) null, close_lease_token varchar(36) character set ascii collate ascii_bin null, close_lease_until datetime(3) null,
  paid_at datetime(3) null, closed_at datetime(3) null, close_reason varchar(64) null, version bigint not null default 0,
  created_at datetime(3) not null,
  updated_at datetime(3) not null, check(type in (1,2)), check((type=1 and inventory_id is not null) or (type=2 and inventory_id is null)),
  check(quantity=1), check(amount >= 0), check(currency='CNY'), check(close_check_at >= pay_expire_at),
  check(status in ('WAIT_PAY','CLOSING','PAID','CLOSED')), check(timeout_publish_state in ('PENDING','INFLIGHT','PUBLISHED','DONE')),
  check(timeout_publish_attempts >= 0),
  key idx_order_user(user_id,type,created_at,id), key idx_order_close(status,close_check_at,id),
  key idx_order_retry(status,close_next_retry_at,id), key idx_order_timeout(timeout_publish_state,timeout_next_publish_at,id)
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE seckill_reservation_v2 (
  order_id bigint primary key, request_id varchar(36) character set ascii collate ascii_bin not null unique,
  type tinyint not null, activity_id bigint not null, quantity int not null default 1,
  state varchar(16) not null, confirmed_at datetime(3) null, released_at datetime(3) null, created_at datetime(3) not null,
  updated_at datetime(3) not null,
  check(type in (1,2)), check(quantity=1), check(state in ('HELD','CONFIRMED','RELEASED'))
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE seckill_payment_v2 (
  id bigint primary key, order_id bigint not null unique,
  merchant_payment_no varchar(64) character set ascii collate ascii_bin not null unique, provider_trade_no varchar(64) character set ascii collate ascii_bin null unique,
  amount decimal(10,2) not null, currency char(3) not null, status varchar(16) not null,
  expire_at datetime(3) not null, paid_at datetime(3) null, last_callback_event_id varchar(96) character set ascii collate ascii_bin null,
  reconcile_next_at datetime(3) null, reconcile_attempts int not null default 0,
  lease_token varchar(36) character set ascii collate ascii_bin null, lease_until datetime(3) null, created_at datetime(3) not null,
  updated_at datetime(3) not null,
  check(amount >= 0), check(currency='CNY'), check(status in ('CREATING','WAITING','SUCCESS','CLOSED')), check(reconcile_attempts >= 0),
  key idx_payment_reconcile(status,reconcile_next_at,id)
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE mock_payment_v2 (
  merchant_payment_no varchar(64) character set ascii collate ascii_bin primary key,
  order_id bigint null, user_id bigint null, amount decimal(10,2) null, currency char(3) null, expire_at datetime(3) null,
  provider_trade_no varchar(64) character set ascii collate ascii_bin null unique, status varchar(16) not null,
  paid_at datetime(3) null, closed_at datetime(3) null, callback_event_id varchar(96) character set ascii collate ascii_bin null unique,
  notify_state varchar(16) not null default 'NONE', notify_attempts int not null default 0,
  next_notify_at datetime(3) null, lease_token varchar(36) character set ascii collate ascii_bin null, lease_until datetime(3) null, created_at datetime(3) not null,
  updated_at datetime(3) not null,
  check(status in ('CREATED','SUCCESS','CLOSED')), check(notify_state in ('NONE','PENDING','INFLIGHT','ACKED','MANUAL')),
  check(status='CLOSED' or (order_id is not null and user_id is not null and amount is not null and currency is not null and expire_at is not null)),
  check(amount is null or amount >= 0), check(currency is null or currency='CNY'), check(notify_attempts >= 0),
  key idx_mock_notify(notify_state,next_notify_at)
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE seckill_mail_task (
  id bigint primary key, event_id varchar(96) character set ascii collate ascii_bin not null unique, event_type varchar(32) not null,
  order_id bigint not null, user_id bigint not null, recipient varchar(128) null, subject varchar(255) not null,
  template_code varchar(64) not null, template_version int not null, template_data json not null,
  publish_state varchar(16) not null default 'PENDING', publish_attempts int not null default 0,
  next_publish_at datetime(3) null, last_published_at datetime(3) null, broker_message_id varchar(128) null,
  publish_lease_token varchar(36) character set ascii collate ascii_bin null, publish_lease_until datetime(3) null,
  delivery_state varchar(16) not null default 'WAITING', send_attempts int not null default 0, next_send_at datetime(3) null,
  send_lease_token varchar(36) character set ascii collate ascii_bin null, send_lease_until datetime(3) null,
  provider_message_id varchar(128) null, sent_at datetime(3) null, last_error_code varchar(64) null, last_error_message varchar(512) null,
  version bigint not null default 0, created_at datetime(3) not null,
  updated_at datetime(3) not null, unique key uk_mail_order_event(order_id,event_type),
  check(event_type='SECKILL_PAID_MAIL'), check(template_version > 0), check(publish_attempts >= 0 and send_attempts >= 0),
  check(publish_state in ('PENDING','INFLIGHT','PUBLISHED')), check(delivery_state in ('WAITING','SENDING','RETRY','SENT','UNKNOWN','SKIPPED','FAILED')),
  key idx_mail_delivery(delivery_state,next_send_at,id), key idx_mail_publish(publish_state,next_publish_at,id),
  key idx_mail_redrive(delivery_state,last_published_at,id)
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE seckill_refund_v2 (
  id bigint primary key, refund_no varchar(64) character set ascii collate ascii_bin not null unique, order_id bigint not null,
  merchant_payment_no varchar(64) character set ascii collate ascii_bin not null, provider_trade_no varchar(64) character set ascii collate ascii_bin not null,
  amount decimal(10,2) not null, reason varchar(64) not null, status varchar(16) not null,
  attempts int not null default 0, next_retry_at datetime(3) null,
  lease_token varchar(36) character set ascii collate ascii_bin null, lease_until datetime(3) null, last_error_code varchar(64) null, refunded_at datetime(3) null,
  created_at datetime(3) not null,
  updated_at datetime(3) not null, unique key uk_refund_trade_reason(provider_trade_no,reason),
  check(amount >= 0), check(attempts >= 0), check(status in ('PENDING','PROCESSING','SUCCESS','FAILED')),
  key idx_refund_retry(status,next_retry_at)
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE mock_refund_v2 (
  refund_no varchar(64) character set ascii collate ascii_bin primary key, merchant_payment_no varchar(64) character set ascii collate ascii_bin not null,
  amount decimal(10,2) not null, status varchar(16) not null, refunded_at datetime(3) null, created_at datetime(3) not null,
  updated_at datetime(3) not null,
  check(amount >= 0), check(status in ('SUCCESS','FAILED'))
) engine=InnoDB default charset=utf8mb4;

CREATE TABLE seckill_recovery_task (
  id bigint primary key, task_key varchar(128) character set ascii collate ascii_bin not null unique, kind varchar(32) not null,
  biz_id varchar(96) character set ascii collate ascii_bin null, source_message_id varchar(128) null, payload json null, status varchar(16) not null,
  attempts int not null default 0, next_run_at datetime(3) null, lease_token varchar(36) character set ascii collate ascii_bin null, lease_until datetime(3) null,
  last_error_code varchar(64) null, audit_note varchar(512) null, created_at datetime(3) not null,
  updated_at datetime(3) not null,
  check(kind in ('CREATE','TIMEOUT','MAIL','PAYMENT','REFUND','REDIS')), check(status in ('PENDING','RUNNING','DONE','MANUAL')), check(attempts >= 0),
  key idx_recovery_run(status,next_run_at)
) engine=InnoDB default charset=utf8mb4;
-- Dedicated v2 ID namespace; committed 1000-ID blocks are never reused.
create table seckill_id_segment_v2 (
    segment_key varchar(16) character set ascii collate ascii_bin primary key,
    next_id bigint not null,
    constraint ck_v2_id_positive check (next_id > 0)
) engine=InnoDB default charset=utf8mb4;
insert into seckill_id_segment_v2(segment_key,next_id) values('global',4000000000000000000);
