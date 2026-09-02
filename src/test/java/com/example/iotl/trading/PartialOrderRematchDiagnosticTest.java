package com.example.iotl.trading;

import com.example.iotl.dto.order.OrderRequestDto;
import com.example.iotl.entity.Accounts;
import com.example.iotl.entity.Holdings;
import com.example.iotl.entity.Order;
import com.example.iotl.entity.Order.OrderType;
import com.example.iotl.entity.Stocks;
import com.example.iotl.entity.User;
import com.example.iotl.repository.*;
import com.example.iotl.service.OrderService;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * [1단계 보조] 재현된 상태를 표로 출력하기 위한 진단용 테스트.
 * assert 를 하지 않고 최종 상태만 덤프한다. (PartialOrderRematchTest 의 실패 원인 설명용)
 */
@DisplayName("[1단계-진단] PARTIAL 재매칭 실패 후 최종 상태 덤프")
class PartialOrderRematchDiagnosticTest extends TradingSliceTest {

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
        seller = userRepository.save(User.builder().username("S_" + System.nanoTime())
            .name("seller").role("USER").email("s_" + System.nanoTime() + "@t.com").build());
        buyer = userRepository.save(User.builder().username("B_" + System.nanoTime())
            .name("buyer").role("USER").email("b_" + System.nanoTime() + "@t.com").build());
        accountsRepository.save(Accounts.builder().user(seller)
            .balance(new BigDecimal("0")).realizedProfit(BigDecimal.ZERO).build());
        accountsRepository.save(Accounts.builder().user(buyer)
            .balance(new BigDecimal("1000000")).realizedProfit(BigDecimal.ZERO).build());
        stock = stocksRepository.save(Stocks.builder()
            .stockCode("D" + (System.nanoTime() % 100000)).stockName("진단").build());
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
    @org.junit.jupiter.api.Disabled("진단 전용: 상태 덤프만 하므로 기본 실행에서는 제외. 필요 시 수동 실행")
    void 최종상태_덤프() {
        orderService.placeOrder(seller.getUsername(), req(OrderType.SELL, 3));
        orderService.placeOrder(buyer.getUsername(), req(OrderType.BUY, 10));
        orderService.placeOrder(seller.getUsername(), req(OrderType.SELL, 7));

        Long sellerId = seller.getUserId();
        System.out.println("\n================ [1단계] 최종 주문 상태 ================");
        System.out.printf("%-6s %-10s %-6s %-10s%n", "타입", "상태", "잔량", "주문자");
        List<Order> all = orderRepository.findAll();
        all.sort((a, b) -> Long.compare(a.getId(), b.getId()));
        for (Order o : all) {
            // getUser() 는 LAZY 프록시라 세션 밖에서 초기화하면 터진다.
            // 프록시 초기화 없이 얻을 수 있는 식별자만으로 주문자를 구분한다.
            String owner = sellerId.equals(o.getUser().getUserId()) ? "seller" : "buyer";
            System.out.printf("%-6s %-10s %-6d %-10s%n",
                o.getOrderType(), o.getStatus(), o.getQuantity(), owner);
        }
        System.out.println("체결(Trade) 건수 = " + tradeRepository.count());
        Holdings sh = holdingsRepository.findByUserAndStock(seller, stock).orElseThrow();
        System.out.println("매도자 잔여 보유수량 = " + sh.getQuantity());
        // 비관적 락 조회는 트랜잭션을 요구하므로 여기서는 단순 조회만 사용한다.
        for (Accounts a : accountsRepository.findAll()) {
            String who = sellerId.equals(a.getUser().getUserId()) ? "매도자" : "매수자";
            System.out.println(who + " 잔액 = " + a.getBalance()
                + " / 실현수익 = " + a.getRealizedProfit());
        }
        System.out.println("======================================================\n");
    }

    private OrderRequestDto req(OrderType type, int qty) {
        OrderRequestDto d = new OrderRequestDto();
        d.setStockCode(stock.getStockCode()); d.setOrderType(type);
        d.setPrice(PRICE); d.setQuantity(qty);
        return d;
    }
}
