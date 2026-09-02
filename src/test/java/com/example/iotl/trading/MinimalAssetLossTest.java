package com.example.iotl.trading;

import com.example.iotl.dto.order.OrderRequestDto;
import com.example.iotl.entity.Accounts;
import com.example.iotl.entity.Holdings;
import com.example.iotl.entity.Order;
import com.example.iotl.entity.Order.OrderType;
import com.example.iotl.entity.Stocks;
import com.example.iotl.entity.Trade;
import com.example.iotl.entity.User;
import com.example.iotl.repository.AccountsRepository;
import com.example.iotl.repository.HoldingsRepository;
import com.example.iotl.repository.OrderRepository;
import com.example.iotl.repository.StocksRepository;
import com.example.iotl.repository.TradeRepository;
import com.example.iotl.repository.UserRepository;
import com.example.iotl.service.OrderService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * seed-1000 을 delta-debugging 으로 축소한 <b>최소 결정론적 재현</b>.
 *
 * <p>축소 경로: 30 -> 4 operations
 * <p>최소 시퀀스: {@code u2:SELL:2, u1:BUY:5, u0:BUY:5, u2:SELL:2}
 *
 * <p>이 테스트는 원인 진단용이며 production 코드를 수정하지 않는다.
 * 상세 trace 는 이 최소 케이스에만 적용한다(전체 randomized run 에는 넣지 않는다).
 */
@DisplayName("[최소재현] seed-1000 자산 손실 4-operation")
class MinimalAssetLossTest extends TradingSliceTest {

    @Autowired OrderService orderService;
    @Autowired OrderRepository orderRepository;
    @Autowired TradeRepository tradeRepository;
    @Autowired HoldingsRepository holdingsRepository;
    @Autowired AccountsRepository accountsRepository;
    @Autowired UserRepository userRepository;
    @Autowired StocksRepository stocksRepository;
    @Autowired jakarta.persistence.EntityManager em;

    private static final BigDecimal PRICE = new BigDecimal("1000");
    private static final BigDecimal START_BALANCE = new BigDecimal("100000000.00");
    private static final int START_HOLDINGS = 1000;
    private static final int PARTICIPANTS = 4;
    private static final AtomicInteger SEQ = new AtomicInteger(80000);

    private List<User> users;
    private Stocks stock;

    @BeforeEach
    void setUp() {
        cleanUp();
        users = new ArrayList<>();
        stock = stocksRepository.save(Stocks.builder()
            .stockCode("N" + String.format("%08d", SEQ.incrementAndGet()))
            .stockName("minimal").build());
        for (int i = 0; i < PARTICIPANTS; i++) {
            User u = userRepository.save(User.builder()
                .username("N" + i + "_" + System.nanoTime())
                .name("u" + i).role("USER")
                .email("n" + i + "_" + System.nanoTime() + "@t.com").build());
            accountsRepository.save(Accounts.builder().user(u)
                .balance(START_BALANCE).realizedProfit(BigDecimal.ZERO).build());
            holdingsRepository.save(Holdings.builder().user(u).stock(stock)
                .quantity(START_HOLDINGS).averageBuyPrice(PRICE).build());
            users.add(u);
        }
    }

    @AfterEach
    void tearDown() { cleanUp(); }

    private void cleanUp() {
        tradeRepository.deleteAll(); orderRepository.deleteAll();
        holdingsRepository.deleteAll(); accountsRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    @DisplayName("최소 4-operation 으로 자산 보존 위반을 재현하고 delta 를 기록한다")
    void minimalReproduction() throws Exception {
        // 최소 시퀀스: {user index, isBuy, qty}
        int[][] ops = {
            {2, 0, 2},   // u2 SELL 2
            {1, 1, 5},   // u1 BUY 5
            {0, 1, 5},   // u0 BUY 5
            {2, 0, 2},   // u2 SELL 2
        };

        int expectedHoldings = START_HOLDINGS * PARTICIPANTS;
        BigDecimal expectedBalance = START_BALANCE.multiply(BigDecimal.valueOf(PARTICIPANTS));

        Map<String, Object> before = snapshot();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        CountDownLatch latch = new CountDownLatch(ops.length);
        ConcurrentLinkedQueue<String> results = new ConcurrentLinkedQueue<>();

        for (int i = 0; i < ops.length; i++) {
            final int idx = i;
            final int[] op = ops[i];
            pool.submit(() -> {
                String r;
                long t0 = System.nanoTime();
                try {
                    if (idx % 2 == 0) {
                        barrier.await(10, TimeUnit.SECONDS);
                    }
                    OrderRequestDto d = new OrderRequestDto();
                    d.setStockCode(stock.getStockCode());
                    d.setOrderType(op[1] == 1 ? OrderType.BUY : OrderType.SELL);
                    d.setPrice(PRICE);
                    d.setQuantity(op[2]);
                    orderService.placeOrder(users.get(op[0]).getUsername(), d);
                    r = "OK";
                } catch (Throwable t) {
                    r = t.getClass().getSimpleName() + ":" + shortMsg(t);
                } finally {
                    latch.countDown();
                }
                results.add("op" + idx + "[thread=" + Thread.currentThread().getName()
                    + " u" + op[0] + (op[1] == 1 ? " BUY " : " SELL ") + op[2]
                    + " " + ((System.nanoTime() - t0) / 1_000_000) + "ms] -> " + r);
            });
        }
        latch.await(120, TimeUnit.SECONDS);
        pool.shutdown();
        pool.awaitTermination(30, TimeUnit.SECONDS);
        Thread.sleep(200);

        Map<String, Object> after = snapshot();

        int hAfter = (int) after.get("totalHoldings");
        BigDecimal bAfter = (BigDecimal) after.get("totalBalance");
        int holdingsDelta = hAfter - expectedHoldings;
        BigDecimal balanceDelta = bAfter.subtract(expectedBalance);

        System.out.println("\n========= [최소재현] seed-1000 축소 4-operation =========");
        System.out.println("시퀀스: u2:SELL:2, u1:BUY:5, u0:BUY:5, u2:SELL:2 (workers=2)");
        System.out.println("--- 실행 결과 ---");
        results.forEach(r -> System.out.println("  " + r));
        System.out.println("--- 자산 총량 ---");
        System.out.println("  holdings : " + before.get("totalHoldings") + " -> " + hAfter
            + " (기대 " + expectedHoldings + ", delta " + holdingsDelta + ")");
        System.out.println("  balance  : " + before.get("totalBalance") + " -> " + bAfter
            + " (기대 " + expectedBalance + ", delta " + balanceDelta.toPlainString() + ")");
        System.out.println("--- 사용자별 상세 ---");
        printPerUser();
        System.out.println("--- 주문 상태 ---");
        for (Order o : orderRepository.findAll()) {
            System.out.println("  order#" + o.getId() + " " + o.getOrderType()
                + " qty=" + o.getQuantity() + " status=" + o.getStatus());
        }
        System.out.println("--- 체결 기록 ---");
        for (Trade t : tradeRepository.findAll()) {
            System.out.println("  trade#" + t.getId() + " orderType=" + t.getOrderType()
                + " qty=" + t.getExecutedQuantity() + " price=" + t.getExecutedPrice());
        }
        System.out.println("========================================================\n");

        Map<String, String> rec = RunContext.base("MINIMAL_REPRO", 2, 1);
        rec.put("minimal_sequence", "u2:SELL:2 u1:BUY:5 u0:BUY:5 u2:SELL:2");
        rec.put("shrink_path", "30 -> 4");
        rec.put("total_requests", String.valueOf(ops.length));
        rec.put("results", String.join(" | ", results).replace(",", ";"));
        rec.put("holdings_before", String.valueOf(before.get("totalHoldings")));
        rec.put("holdings_after", String.valueOf(hAfter));
        rec.put("holdings_delta", String.valueOf(holdingsDelta));
        rec.put("balance_before", before.get("totalBalance").toString());
        rec.put("balance_after", bAfter.toPlainString());
        rec.put("balance_delta", balanceDelta.toPlainString());
        rec.put("trade_count", String.valueOf(tradeRepository.count()));
        rec.put("reproduced", (holdingsDelta != 0
            || balanceDelta.compareTo(BigDecimal.ZERO) != 0) ? "true" : "false");
        RunContext.append("seed1000_investigation.csv", rec);
    }

    @Test
    @DisplayName("[가설] 동일 사용자가 매수·매도를 동시에 하면 자산 보존이 깨지는가")
    void hypothesis_sameUserConcurrentBuyAndSell() throws Exception {
        // u2 가 SELL, u2 가 BUY 를 동시에 낸다. 상대는 u0/u1 의 대기 주문.
        // 자기 자신끼리는 excludeUserId 로 매칭되지 않지만,
        // u2 의 Holdings 행은 한 트랜잭션에서 seller 로, 다른 트랜잭션에서 buyer 로 잡힌다.
        int expectedHoldings = START_HOLDINGS * PARTICIPANTS;
        BigDecimal expectedBalance = START_BALANCE.multiply(BigDecimal.valueOf(PARTICIPANTS));

        // 상대 주문을 먼저 대기시킨다.
        place(0, OrderType.BUY, 5);    // u0 가 매수 대기
        place(1, OrderType.SELL, 5);   // u1 이 매도 대기

        int violations = 0;
        int rounds = 20;
        List<String> log = new ArrayList<>();

        for (int round = 0; round < rounds; round++) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CyclicBarrier b = new CyclicBarrier(2);
            CountDownLatch l = new CountDownLatch(2);
            for (int k = 0; k < 2; k++) {
                final boolean isBuy = (k == 0);
                pool.submit(() -> {
                    try {
                        b.await(10, TimeUnit.SECONDS);
                        place(2, isBuy ? OrderType.BUY : OrderType.SELL, 1);
                    } catch (Throwable ignored) {
                    } finally { l.countDown(); }
                });
            }
            l.await(60, TimeUnit.SECONDS);
            pool.shutdown();
            pool.awaitTermination(20, TimeUnit.SECONDS);
            Thread.sleep(30);

            int h = (int) snapshot().get("totalHoldings");
            BigDecimal bal = (BigDecimal) snapshot().get("totalBalance");
            if (h != expectedHoldings || bal.compareTo(expectedBalance) != 0) {
                violations++;
                log.add("round" + round + " holdings=" + h + "(delta " + (h - expectedHoldings)
                    + ") balanceDelta=" + bal.subtract(expectedBalance).toPlainString());
                break;   // 첫 위반에서 멈춰 상태를 남긴다
            }
        }

        System.out.println("\n===== [가설] 동일 사용자 동시 매수·매도 =====");
        System.out.println("반복 = " + rounds + " / 위반 발생 = " + violations);
        log.forEach(x -> System.out.println("  " + x));
        if (violations > 0) {
            System.out.println("--- 위반 시점 상세 ---");
            printPerUser();
            for (Order o : orderRepository.findAll()) {
                System.out.println("  order#" + o.getId() + " " + o.getOrderType()
                    + " qty=" + o.getQuantity() + " status=" + o.getStatus()
                    + " user=" + o.getUser().getName());
            }
            System.out.println("  Trade 건수 = " + tradeRepository.count());
        }
        System.out.println("=> 위반이 나면 '동일 사용자 동시 매수·매도'가 원인 후보로 확정된다.");
        System.out.println("=> 위반이 없으면 이 가설은 기각된다.");
        System.out.println("=============================================\n");
    }

    private void place(int userIdx, OrderType type, int qty) {
        OrderRequestDto d = new OrderRequestDto();
        d.setStockCode(stock.getStockCode());
        d.setOrderType(type);
        d.setPrice(PRICE);
        d.setQuantity(qty);
        orderService.placeOrder(users.get(userIdx).getUsername(), d);
    }

    private Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalHoldings", em.createQuery(
                "SELECT COALESCE(SUM(h.quantity),0) FROM Holdings h "
                    + "WHERE h.stock.stockCode = :c", Long.class)
            .setParameter("c", stock.getStockCode()).getSingleResult().intValue());
        BigDecimal sum = BigDecimal.ZERO;
        for (Accounts a : accountsRepository.findAll()) {
            sum = sum.add(a.getBalance());
        }
        m.put("totalBalance", sum);
        return m;
    }

    private void printPerUser() {
        for (User u : users) {
            int h = holdingsRepository.findByUserAndStock(u, stock)
                .map(Holdings::getQuantity).orElse(-1);
            BigDecimal b = accountsRepository.findAll().stream()
                .filter(a -> a.getUser().getUserId().equals(u.getUserId()))
                .findFirst().map(Accounts::getBalance).orElse(BigDecimal.ZERO);
            System.out.println("  " + u.getName() + " holdings=" + h
                + " (초기 " + START_HOLDINGS + ", delta " + (h - START_HOLDINGS) + ")"
                + " balance=" + b.toPlainString()
                + " (delta " + b.subtract(START_BALANCE).toPlainString() + ")");
        }
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        if (m == null) return "";
        m = m.replaceAll("\\s+", " ");
        return m.length() > 60 ? m.substring(0, 60) : m;
    }
}
