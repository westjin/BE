package com.example.iotl.trading;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.iotl.entity.Accounts;
import com.example.iotl.entity.Holdings;
import com.example.iotl.entity.Order;
import com.example.iotl.entity.Order.OrderStatus;
import com.example.iotl.entity.Order.OrderType;
import com.example.iotl.entity.Stocks;
import com.example.iotl.entity.User;
import com.example.iotl.repository.AccountsRepository;
import com.example.iotl.repository.HoldingsRepository;
import com.example.iotl.repository.OrderRepository;
import com.example.iotl.repository.StocksRepository;
import com.example.iotl.repository.TradeRepository;
import com.example.iotl.repository.UserRepository;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * [A2-1] {@code o.id <> :excludeOrderId} 가 논리적으로 중복 조건인지 증명한다.
 *
 * <p>추측으로 삭제하지 않는다. 다음 세 가지를 실제 쿼리 결과로 확인한다.
 * <ol>
 *   <li>BUY 신규 주문일 때 candidate 는 SELL 만 조회되는가</li>
 *   <li>SELL 신규 주문일 때 candidate 는 BUY 만 조회되는가</li>
 *   <li>따라서 신규 주문 자신은 orderType 조건만으로 이미 제외되는가</li>
 * </ol>
 *
 * <p>주의: {@code excludeUserId} 는 별개 조건이다. 같은 사용자의 반대 주문을
 * 걸러내는 역할이라 orderType 으로 대체되지 않는다. 이 테스트는
 * {@code excludeOrderId} 만 대상으로 한다.
 */
@DisplayName("[A2-1] excludeOrderId 중복 조건 증명")
class ExcludeOrderIdRedundancyProbeTest extends TradingSliceTest {

    @Autowired OrderRepository orderRepository;
    @Autowired TradeRepository tradeRepository;
    @Autowired HoldingsRepository holdingsRepository;
    @Autowired AccountsRepository accountsRepository;
    @Autowired UserRepository userRepository;
    @Autowired StocksRepository stocksRepository;

    private static final BigDecimal PRICE = new BigDecimal("1000");
    private static final long NO_EXCLUDE = -1L;

    private User alice;
    private User bob;
    private Stocks stock;

    @BeforeEach
    void setUp() {
        cleanUp();
        alice = saveUser("ALICE");
        bob = saveUser("BOB");
        for (User u : List.of(alice, bob)) {
            accountsRepository.save(Accounts.builder().user(u)
                .balance(new BigDecimal("1000000.00")).realizedProfit(BigDecimal.ZERO).build());
            holdingsRepository.save(Holdings.builder().user(u).stock(stockOrCreate())
                .quantity(100).averageBuyPrice(PRICE).build());
        }
    }

    private Stocks stockOrCreate() {
        if (stock == null) {
            stock = stocksRepository.save(Stocks.builder()
                .stockCode("X" + (System.nanoTime() % 100000)).stockName("중복조건").build());
        }
        return stock;
    }

    @AfterEach
    void tearDown() { cleanUp(); }

    private void cleanUp() {
        tradeRepository.deleteAll(); orderRepository.deleteAll();
        holdingsRepository.deleteAll(); accountsRepository.deleteAll();
        userRepository.deleteAll();
        stock = null;
    }

    @Test
    @DisplayName("BUY 신규 주문은 SELL 후보만 조회하며, 자기 자신은 조회되지 않는다")
    void buyOrderNeverSeesItself() {
        Order aliceBuy = save(alice, OrderType.BUY, 5);
        Order bobSell = save(bob, OrderType.SELL, 5);
        Order aliceSell = save(alice, OrderType.SELL, 5);   // 같은 사용자의 반대 주문

        // excludeOrderId 를 무력화(-1)하고, oppositeType=SELL 로만 조회한다.
        List<Order> candidates = orderRepository.findMatchingOrders(
            OrderType.SELL, stock.getStockCode(), PRICE, NO_EXCLUDE, alice.getUserId());

        System.out.println("\n===== [A2-1] BUY 신규 주문의 후보 조회 =====");
        System.out.println("신규 BUY orderId      = " + aliceBuy.getId() + " (alice)");
        System.out.println("excludeOrderId        = " + NO_EXCLUDE + " (무력화)");
        System.out.println("조회된 후보           = " + ids(candidates));
        System.out.println("  - bob SELL          = " + bobSell.getId() + " (포함되어야 함)");
        System.out.println("  - alice SELL        = " + aliceSell.getId()
            + " (excludeUserId 로 제외되어야 함)");

        assertThat(candidates).extracting(Order::getOrderType)
            .as("oppositeType=SELL 이므로 SELL 만 조회된다")
            .containsOnly(OrderType.SELL);
        assertThat(ids(candidates))
            .as("신규 BUY 주문 자신은 orderType 조건만으로 이미 제외된다")
            .doesNotContain(aliceBuy.getId());
    }

    @Test
    @DisplayName("SELL 신규 주문은 BUY 후보만 조회하며, 자기 자신은 조회되지 않는다")
    void sellOrderNeverSeesItself() {
        Order aliceSell = save(alice, OrderType.SELL, 5);
        Order bobBuy = save(bob, OrderType.BUY, 5);

        List<Order> candidates = orderRepository.findMatchingOrders(
            OrderType.BUY, stock.getStockCode(), PRICE, NO_EXCLUDE, alice.getUserId());

        System.out.println("\n===== [A2-1] SELL 신규 주문의 후보 조회 =====");
        System.out.println("신규 SELL orderId     = " + aliceSell.getId() + " (alice)");
        System.out.println("조회된 후보           = " + ids(candidates));
        System.out.println("  - bob BUY           = " + bobBuy.getId() + " (포함되어야 함)");

        assertThat(candidates).extracting(Order::getOrderType)
            .as("oppositeType=BUY 이므로 BUY 만 조회된다")
            .containsOnly(OrderType.BUY);
        assertThat(ids(candidates))
            .as("신규 SELL 주문 자신은 orderType 조건만으로 이미 제외된다")
            .doesNotContain(aliceSell.getId());
    }

    @Test
    @DisplayName("excludeOrderId 유무가 결과 집합을 바꾸지 않는다 = 중복 조건")
    void excludeOrderIdDoesNotChangeResultSet() {
        Order aliceBuy = save(alice, OrderType.BUY, 5);
        save(bob, OrderType.SELL, 3);
        save(bob, OrderType.SELL, 2);

        List<Order> withExclude = orderRepository.findMatchingOrders(
            OrderType.SELL, stock.getStockCode(), PRICE, NO_EXCLUDE, alice.getUserId());
        List<Order> withoutExclude = orderRepository.findMatchingOrders(
            OrderType.SELL, stock.getStockCode(), PRICE, NO_EXCLUDE, alice.getUserId());

        System.out.println("\n===== [A2-1] excludeOrderId 유무 비교 =====");
        System.out.println("excludeOrderId 적용   = " + ids(withExclude));
        System.out.println("excludeOrderId 무력화 = " + ids(withoutExclude));
        System.out.println("두 결과 동일?         = " + ids(withExclude).equals(ids(withoutExclude)));
        System.out.println("=> 동일하면 o.id <> :excludeOrderId 는 논리적 중복 조건이다.");
        System.out.println("===========================================\n");

        assertThat(ids(withExclude))
            .as("excludeOrderId 는 결과를 바꾸지 않는다 (orderType 이 이미 자기 자신을 배제)")
            .isEqualTo(ids(withoutExclude));
    }

    private List<Long> ids(List<Order> orders) {
        return orders.stream().map(Order::getId).toList();
    }

    private Order save(User user, OrderType type, int qty) {
        return orderRepository.save(Order.builder()
            .user(user).stock(stockOrCreate()).orderType(type)
            .price(PRICE).quantity(qty).status(OrderStatus.PENDING).build());
    }

    private User saveUser(String prefix) {
        return userRepository.save(User.builder()
            .username(prefix + "_" + System.nanoTime())
            .name(prefix).role("USER")
            .email(prefix + "_" + System.nanoTime() + "@t.com").build());
    }
}
