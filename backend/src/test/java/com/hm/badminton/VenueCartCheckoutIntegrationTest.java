package com.hm.badminton;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hm.badminton.common.BusinessException;
import com.hm.badminton.dto.trade.PaymentRequest;
import com.hm.badminton.dto.trade.PaymentResult;
import com.hm.badminton.entity.CartItem;
import com.hm.badminton.mapper.trade.VenueItemMapper;
import com.hm.badminton.mapper.trade.VenueOrderMapper;
import com.hm.badminton.service.catalog.ISportCatalogService;
import com.hm.badminton.service.trade.IEquipmentService;
import com.hm.badminton.service.trade.ITradeOrderService;
import com.hm.badminton.service.trade.IVenueItemService;
import com.hm.badminton.service.trade.impl.TradeOrderService;
import com.hm.badminton.service.trade.impl.VenueItemService;
import com.hm.badminton.utils.CacheClient;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Uses real venue services, mapper SQL and Spring transactions against an isolated H2 database. */
class VenueCartCheckoutIntegrationTest {
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;
    private ITradeOrderService service;

    @BeforeEach
    void setUp() {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));
        service = context.getBean(ITradeOrderService.class);
        jdbc.execute("SET MODE MySQL");
        // Only the columns used by this checkout path; no application seed data or external services.
        jdbc.execute("""
                create table venue (
                    id bigint primary key, venue_id bigint, amap_place_id varchar(64),
                    venue_name varchar(100), title varchar(100), product_type varchar(32),
                    sport_code varchar(32), cover_url varchar(255), status int)
                """);
        jdbc.execute("""
                create table venue_inventory (
                    id bigint primary key, product_id bigint, service_date date,
                    start_time time, end_time time, price decimal(10,2),
                    available_stock int, sold_stock int, status varchar(16), updated_at timestamp)
                """);
        jdbc.execute("""
                create table cart_venue (
                    id bigint primary key, user_id bigint, product_id bigint,
                    inventory_id bigint, quantity int, updated_at timestamp)
                """);
        jdbc.execute("""
                create table order_venue (
                    id bigint auto_increment primary key, order_no varchar(64) unique,
                    user_id bigint, product_id bigint, inventory_id bigint, venue_id bigint,
                    amap_place_id varchar(64), venue_name varchar(100), product_title varchar(100),
                    product_type varchar(32), service_date date, start_time time, end_time time,
                    amount decimal(10,2), status varchar(16), verify_code varchar(16),
                    paid_at timestamp, used_at timestamp, created_at timestamp default current_timestamp,
                    updated_at timestamp default current_timestamp)
                """);
        jdbc.update("""
                insert into venue values
                (10, 20, 'test-place', '测试场馆', '测试时段', 'COURT_SLOT', 'badminton', 'cover.png', 1)
                """);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"1, 100, 99, 100.00", "3, 100, 97, 300.00", "3, 3, 0, 300.00", "99, 100, 1, 9900.00"})
    void checkoutCreatesOnePaidOrderPerUnit(int quantity, int stock, int remaining, String total) {
        seedCart(quantity, stock);

        PaymentResult result = service.payCart(1L, new PaymentRequest());

        assertThat(result.getVenueOrderNos()).hasSize(quantity).doesNotHaveDuplicates();
        assertThat(result.getVenueOrderNos()).containsExactlyInAnyOrderElementsOf(
                jdbc.queryForList("select order_no from order_venue", String.class));
        assertThat(result.getEquipmentOrderNo()).isNull();
        assertThat(count("select count(*) from order_venue where user_id = 1 and product_id = 10 "
                + "and inventory_id = 100 and status = '已支付' and paid_at is not null "
                + "and amount = 100.00 and length(verify_code) = 6")).isEqualTo(quantity);
        assertThat(jdbc.queryForObject("select sum(amount) from order_venue", BigDecimal.class))
                .isEqualByComparingTo(total);
        assertThat(count("select available_stock from venue_inventory where id = 100")).isEqualTo(remaining);
        assertThat(count("select sold_stock from venue_inventory where id = 100")).isEqualTo(quantity);
        assertThat(count("select count(*) from cart_venue where user_id = 1")).isZero();
        assertThat(count("select quantity from cart_venue where user_id = 2")).isEqualTo(1);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {0, -1, 100})
    void invalidQuantityDoesNotCreateOrdersOrClearCart(Integer quantity) {
        seedCart(quantity, 100);

        assertThatThrownBy(() -> service.payCart(1L, new PaymentRequest()))
                .isInstanceOf(BusinessException.class);

        assertUnchanged(100, quantity);
    }

    @Test
    void insufficientStockRollsBackEarlierUnitsAndKeepsCart() {
        seedCart(3, 2);

        assertThatThrownBy(() -> service.payCart(1L, new PaymentRequest()))
                .isInstanceOf(BusinessException.class).hasMessageContaining("售罄");

        assertUnchanged(2, 3);
    }

    @Test
    void equipmentFailureRollsBackVenueOrdersAndCartDeletion() {
        seedCart(3, 100);
        IEquipmentService equipment = context.getBean(IEquipmentService.class);
        when(equipment.cart(1L)).thenReturn(List.of(new CartItem()));
        when(equipment.createOrder(eq(1L), any())).thenThrow(new BusinessException("装备库存不足"));

        assertThatThrownBy(() -> service.payCart(1L, new PaymentRequest()))
                .isInstanceOf(BusinessException.class).hasMessageContaining("装备库存不足");

        assertUnchanged(100, 3);
    }

    private void seedCart(Integer quantity, int stock) {
        jdbc.update("""
                insert into venue_inventory values
                (100, 10, '2099-01-01', '18:00:00', '19:00:00', 100.00, ?, 0, '可售', current_timestamp)
                """, stock);
        jdbc.update("insert into cart_venue values (1, 1, 10, 100, ?, current_timestamp)", quantity);
        jdbc.update("insert into cart_venue values (2, 2, 10, 100, 1, current_timestamp)");
    }

    private void assertUnchanged(int stock, Integer quantity) {
        assertThat(count("select count(*) from order_venue")).isZero();
        assertThat(count("select available_stock from venue_inventory where id = 100")).isEqualTo(stock);
        assertThat(count("select sold_stock from venue_inventory where id = 100")).isZero();
        assertThat(count("select count(*) from cart_venue where user_id = 1")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select quantity from cart_venue where user_id = 1", Integer.class))
                .isEqualTo(quantity);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    @Configuration
    @EnableTransactionManagement
    static class TestConfig {
        @Bean(destroyMethod = "shutdown")
        EmbeddedDatabase dataSource() {
            return new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        }

        @Bean
        DataSourceTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        SqlSessionFactory sqlSessionFactory(DataSource dataSource) throws Exception {
            MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(dataSource);
            SqlSessionFactory result = factory.getObject();
            result.getConfiguration().addMapper(VenueItemMapper.class);
            result.getConfiguration().addMapper(VenueOrderMapper.class);
            return result;
        }

        @Bean
        SqlSessionTemplate sqlSessionTemplate(SqlSessionFactory factory) {
            return new SqlSessionTemplate(factory);
        }

        @Bean
        IVenueItemService venueItemService(SqlSessionTemplate sql) {
            return new VenueItemService(sql.getMapper(VenueItemMapper.class), mock(ISportCatalogService.class),
                    sql.getMapper(VenueOrderMapper.class), mock(CacheClient.class));
        }

        @Bean
        IEquipmentService equipmentService() {
            return mock(IEquipmentService.class);
        }

        @Bean
        ITradeOrderService tradeOrderService(IVenueItemService venue, IEquipmentService equipment) {
            return new TradeOrderService(venue, equipment);
        }
    }
}
