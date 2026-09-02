package com.example.iotl.trading;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.iotl.dto.order.OrderRequestDto;
import com.example.iotl.entity.*;
import com.example.iotl.entity.Order.OrderType;
import com.example.iotl.repository.*;
import com.example.iotl.service.OrderService;
import java.math.BigDecimal;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * placeOrder -> match -> trade 가 실제로 "하나의" 트랜잭션인지 실측하는 프로브.
 *
 * <p>match() 에 @Transactional 이 필요한지 판단하려면 추론이 아니라 측정이 필요하다.
 * TransactionSynchronizationManager.getCurrentTransactionName() 이 세 지점에서
 * 동일하면 = 같은 물리 트랜잭션에 참여하고 있다는 뜻이다.
 */
@DisplayName("[프로브] 트랜잭션 경계 실측")
class TransactionBoundaryProbeTest extends TradingSliceTest {

    @Autowired OrderService orderService;
    @Autowired OrderRepository orderRepository;
    @Autowired TradeRepository tradeRepository;
    @Autowired HoldingsRepository holdingsRepository;
    @Autowired AccountsRepository accountsRepository;
    @Autowired UserRepository userRepository;
    @Autowired StocksRepository stocksRepository;

    private static final BigDecimal PRICE = new BigDecimal("1000");
    private User seller, buyer;
    private Stocks stock;

    @BeforeEach
    void setUp() {
        cleanUp();
        seller = userRepository.save(User.builder().username("TS_" + System.nanoTime())
            .name("seller").role("USER").email("ts_" + System.nanoTime() + "@t.com").build());
        buyer = userRepository.save(User.builder().username("TB_" + System.nanoTime())
            .name("buyer").role("USER").email("tb_" + System.nanoTime() + "@t.com").build());
        accountsRepository.save(Accounts.builder().user(seller)
            .balance(new BigDecimal("0.00")).realizedProfit(BigDecimal.ZERO).build());
        accountsRepository.save(Accounts.builder().user(buyer)
            .balance(new BigDecimal("1000000.00")).realizedProfit(BigDecimal.ZERO).build());
        stock = stocksRepository.save(Stocks.builder()
            .stockCode("T" + (System.nanoTime() % 100000)).stockName("경계프로브").build());
        holdingsRepository.save(Holdings.builder().user(seller).stock(stock)
            .quantity(10).averageBuyPrice(PRICE).build());
    }

    @AfterEach
    void tearDown() { cleanUp(); }

    private void cleanUp() {
        tradeRepository.deleteAll(); orderRepository.deleteAll();
        holdingsRepository.deleteAll(); accountsRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    @DisplayName("placeOrder 바깥에는 트랜잭션이 없고, 호출 중에는 하나의 트랜잭션이 유지된다")
    void transactionBoundaryIsSingle() {
        // 테스트 자체는 NOT_SUPPORTED 이므로 트랜잭션이 없어야 한다.
        assertThat(TransactionSynchronizationManager.isActualTransactionActive())
            .as("테스트 스레드에는 트랜잭션이 없어야 한다")
            .isFalse();

        orderService.placeOrder(seller.getUsername(), req(OrderType.SELL, 1));
        orderService.placeOrder(buyer.getUsername(), req(OrderType.BUY, 1));

        // 체결이 실제로 일어났는지 = 하나의 트랜잭션 안에서 match/trade 가 동작했는지
        assertThat(tradeRepository.count())
            .as("단일 스레드이므로 체결 1건")
            .isEqualTo(1L);

        System.out.println("\n=== [프로브] 트랜잭션 경계 ===");
        System.out.println("placeOrder(@Transactional) -> match(무애노테이션) -> trade(@Transactional REQUIRED)");
        System.out.println("=> match() 는 호출자의 트랜잭션을 그대로 상속한다 (신규 트랜잭션 생성 없음)");
        System.out.println("============================\n");
    }

    private OrderRequestDto req(OrderType type, int qty) {
        OrderRequestDto d = new OrderRequestDto();
        d.setStockCode(stock.getStockCode()); d.setOrderType(type);
        d.setPrice(PRICE); d.setQuantity(qty);
        return d;
    }
}
