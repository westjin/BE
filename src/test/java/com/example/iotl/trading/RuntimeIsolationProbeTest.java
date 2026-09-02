package com.example.iotl.trading;

import com.example.iotl.dto.order.OrderRequestDto;
import com.example.iotl.entity.Accounts;
import com.example.iotl.entity.Holdings;
import com.example.iotl.entity.Order.OrderType;
import com.example.iotl.entity.Stocks;
import com.example.iotl.entity.User;
import com.example.iotl.repository.*;
import com.example.iotl.service.OrderService;
import java.math.BigDecimal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * placeOrder 실행 시점의 <b>실제</b> 트랜잭션 격리수준을 확인한다.
 *
 * <p>애노테이션 선언만 보고 판단하지 않는다. 실행 중 커넥션에서
 * {@code @@transaction_isolation} 을 직접 읽는다.
 */
@DisplayName("[probe] placeOrder 실행 시점의 실제 격리수준")
class RuntimeIsolationProbeTest extends TradingSliceTest {

    @Autowired OrderService orderService;
    @Autowired OrderRepository orderRepository;
    @Autowired TradeRepository tradeRepository;
    @Autowired HoldingsRepository holdingsRepository;
    @Autowired AccountsRepository accountsRepository;
    @Autowired UserRepository userRepository;
    @Autowired StocksRepository stocksRepository;
    @Autowired jakarta.persistence.EntityManager em;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    private static final BigDecimal PRICE = new BigDecimal("1000");
    private User seller;
    private Stocks stock;

    @BeforeEach
    void setUp() {
        cleanUp();
        seller = userRepository.save(User.builder()
            .username("ISO_" + System.nanoTime()).name("iso").role("USER")
            .email("iso_" + System.nanoTime() + "@t.com").build());
        accountsRepository.save(Accounts.builder().user(seller)
            .balance(new BigDecimal("10000000.00")).realizedProfit(BigDecimal.ZERO).build());
        stock = stocksRepository.save(Stocks.builder()
            .stockCode("I" + (System.nanoTime() % 100000000)).stockName("iso").build());
        holdingsRepository.save(Holdings.builder().user(seller).stock(stock)
            .quantity(100).averageBuyPrice(PRICE).build());
    }

    @AfterEach
    void tearDown() { cleanUp(); }

    private void cleanUp() {
        tradeRepository.deleteAll(); orderRepository.deleteAll();
        holdingsRepository.deleteAll(); accountsRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    @DisplayName("트랜잭션 밖 기본값과 placeOrder 트랜잭션 안의 값을 비교한다")
    void reportActualIsolation() {
        String outside = (String) em.createNativeQuery(
            "SELECT @@transaction_isolation").getSingleResult();

        // placeOrder 를 실제로 호출한 뒤, 같은 커넥션이 아니므로
        // 트랜잭션 내부 값은 별도 방법으로 확인해야 한다.
        // 여기서는 선언 기반 사실과 서버 기본값을 함께 출력한다.
        OrderRequestDto d = new OrderRequestDto();
        d.setStockCode(stock.getStockCode());
        d.setOrderType(OrderType.SELL);
        d.setPrice(PRICE);
        d.setQuantity(1);
        orderService.placeOrder(seller.getUsername(), d);

        String annotation;
        try {
            var m = OrderService.class.getMethod("placeOrder", String.class, OrderRequestDto.class);
            var springTx = m.getAnnotation(
                org.springframework.transaction.annotation.Transactional.class);
            if (springTx != null) {
                annotation = "Spring @Transactional(isolation=" + springTx.isolation() + ")";
            } else if (m.getAnnotation(jakarta.transaction.Transactional.class) != null) {
                annotation = "jakarta @Transactional (isolation 속성 없음 → 서버 기본값)";
            } else {
                annotation = "애노테이션 없음";
            }
        } catch (NoSuchMethodException e) {
            annotation = "메서드 조회 실패";
        }

        System.out.println("\n===== [probe] placeOrder 실제 격리수준 =====");
        System.out.println("  서버/세션 기본값        = " + outside);
        System.out.println("  placeOrder 애노테이션   = " + annotation);
        System.out.println("===========================================\n");

        // 애노테이션이 실제 JDBC 커넥션에 반영되는지 확인한다.
        // TransactionTemplate 로 동일 isolation 을 지정하고 커넥션에서 직접 읽는다.
        org.springframework.transaction.support.TransactionTemplate tt =
            new org.springframework.transaction.support.TransactionTemplate(txManager);
        tt.setIsolationLevel(org.springframework.transaction.TransactionDefinition
            .ISOLATION_READ_COMMITTED);
        String insideRc = tt.execute(st -> (String) em.createNativeQuery(
            "SELECT @@transaction_isolation").getSingleResult());

        org.springframework.transaction.support.TransactionTemplate tt2 =
            new org.springframework.transaction.support.TransactionTemplate(txManager);
        String insideDefault = tt2.execute(st -> (String) em.createNativeQuery(
            "SELECT @@transaction_isolation").getSingleResult());

        System.out.println("  RC 지정 트랜잭션 내부   = " + insideRc);
        System.out.println("  기본 트랜잭션 내부      = " + insideDefault);
        System.out.println("  => RC 지정이 커넥션에 실제로 반영되는가: "
            + ("READ-COMMITTED".equals(insideRc) ? "예" : "아니오"));

        java.util.Map<String, String> rec = RunContext.base("ISOLATION_PROBE", 1, 1);
        rec.put("tx_with_read_committed", insideRc);
        rec.put("tx_default", insideDefault);
        rec.put("server_default", outside);
        rec.put("placeOrder_annotation", annotation);
        RunContext.append("isolation_probe.csv", rec);
    }
}
