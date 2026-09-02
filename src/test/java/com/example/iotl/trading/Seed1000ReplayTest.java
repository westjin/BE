package com.example.iotl.trading;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.util.Random;
import java.util.concurrent.CountDownLatch;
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
 * seed-1000 최소 재현 조사.
 *
 * <p>목적은 새 해결책을 만드는 것이 아니라 <b>원인을 좁히는 것</b>이다.
 * production 코드는 수정하지 않는다.
 *
 * <p>이 클래스는 세 가지를 한다.
 * <ol>
 *   <li>oracle 자체 검증: 순차 실행(worker=1)에서도 위반이 나는지</li>
 *   <li>매 operation 직후 자산 총량을 검사해 <b>최초로 깨지는 지점</b>을 찾는다</li>
 *   <li>delta-debugging 으로 실패를 유지하는 최소 operation 집합을 찾는다</li>
 * </ol>
 */
@DisplayName("[조사] seed-1000 최소 재현")
class Seed1000ReplayTest extends TradingSliceTest {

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
    private static final AtomicInteger STOCK_SEQ = new AtomicInteger(90000);

    @BeforeEach
    void setUp() { cleanUp(); }

    @AfterEach
    void tearDown() { cleanUp(); }

    private void cleanUp() {
        tradeRepository.deleteAll(); orderRepository.deleteAll();
        holdingsRepository.deleteAll(); accountsRepository.deleteAll();
        userRepository.deleteAll();
    }

    /** seed-1000 의 원래 계획을 그대로 재생성한다(동일 순서 보장). */
    private List<int[]> plan(long seed, int ops) {
        Random rnd = new Random(seed);
        List<int[]> plan = new ArrayList<>();
        for (int i = 0; i < ops; i++) {
            int ui = rnd.nextInt(PARTICIPANTS);
            int isBuy = rnd.nextBoolean() ? 1 : 0;
            int qty = 1 + rnd.nextInt(5);
            plan.add(new int[]{ui, isBuy, qty});
        }
        return plan;
    }

    private static class Env {
        List<User> users = new ArrayList<>();
        Stocks stock;
    }

    private Env newEnv() {
        Env e = new Env();
        e.stock = stocksRepository.save(Stocks.builder()
            .stockCode("M" + String.format("%08d", STOCK_SEQ.incrementAndGet()))
            .stockName("minimize").build());
        for (int i = 0; i < PARTICIPANTS; i++) {
            User u = userRepository.save(User.builder()
                .username("M" + i + "_" + System.nanoTime())
                .name("u" + i).role("USER")
                .email("m" + i + "_" + System.nanoTime() + "@t.com").build());
            accountsRepository.save(Accounts.builder().user(u)
                .balance(START_BALANCE).realizedProfit(BigDecimal.ZERO).build());
            holdingsRepository.save(Holdings.builder().user(u).stock(e.stock)
                .quantity(START_HOLDINGS).averageBuyPrice(PRICE).build());
            e.users.add(u);
        }
        return e;
    }

    /** 이 종목·참가자 범위의 자산 총량. */
    private int totalHoldings(Env e) {
        return em.createQuery(
                "SELECT COALESCE(SUM(h.quantity),0) FROM Holdings h "
                    + "WHERE h.stock.stockCode = :c", Long.class)
            .setParameter("c", e.stock.getStockCode()).getSingleResult().intValue();
    }

    private BigDecimal totalBalance(Env e) {
        BigDecimal sum = BigDecimal.ZERO;
        for (User u : e.users) {
            sum = sum.add(accountsRepository.findAll().stream()
                .filter(a -> a.getUser().getUserId().equals(u.getUserId()))
                .findFirst().map(Accounts::getBalance).orElse(BigDecimal.ZERO));
        }
        return sum;
    }

    private void execute(Env e, int[] op) {
        OrderRequestDto d = new OrderRequestDto();
        d.setStockCode(e.stock.getStockCode());
        d.setOrderType(op[1] == 1 ? OrderType.BUY : OrderType.SELL);
        d.setPrice(PRICE);
        d.setQuantity(op[2]);
        orderService.placeOrder(e.users.get(op[0]).getUsername(), d);
    }

    // ─────────── 1. oracle 검증: 순차 실행 ───────────

    @Test
    @DisplayName("[oracle] seed-1000 을 순차(worker=1)로 실행하면 위반이 없는가")
    void oracle_sequentialHasNoViolation() {
        Env e = newEnv();
        List<int[]> ops = plan(1000L, 30);
        int expectedHoldings = START_HOLDINGS * PARTICIPANTS;
        BigDecimal expectedBalance = START_BALANCE.multiply(BigDecimal.valueOf(PARTICIPANTS));

        int firstBreak = -1;
        List<String> trace = new ArrayList<>();
        for (int i = 0; i < ops.size(); i++) {
            try {
                execute(e, ops.get(i));
            } catch (Exception ex) {
                trace.add("op" + i + " EX:" + ex.getClass().getSimpleName());
            }
            int h = totalHoldings(e);
            BigDecimal b = totalBalance(e);
            boolean broken = (h != expectedHoldings) || (b.compareTo(expectedBalance) != 0);
            if (broken && firstBreak < 0) {
                firstBreak = i;
                trace.add("op" + i + " FIRST_BREAK holdings=" + h
                    + "(기대 " + expectedHoldings + ") balance=" + b.toPlainString());
            }
        }

        System.out.println("\n===== [oracle] seed-1000 순차 실행 =====");
        System.out.println("최초 파괴 op index = " + (firstBreak < 0 ? "없음" : firstBreak));
        System.out.println("최종 holdings = " + totalHoldings(e)
            + " (기대 " + expectedHoldings + ")");
        System.out.println("최종 balance  = " + totalBalance(e).toPlainString()
            + " (기대 " + expectedBalance.toPlainString() + ")");
        trace.forEach(t -> System.out.println("  " + t));
        System.out.println("=> 순차에서 위반이 없다면 oracle 은 정상이고 동시성이 원인이다.");
        System.out.println("=> 순차에서도 위반이면 oracle 또는 단일 스레드 로직 문제다.");
        System.out.println("========================================\n");
    }

    // ─────────── 2. 동시 실행 + 최초 파괴 지점 추적 ───────────

    @Test
    @DisplayName("[추적] 동시 실행에서 최초로 자산 총량이 깨지는 operation 을 찾는다")
    void trace_firstBreakingOperation() throws Exception {
        Env e = newEnv();
        List<int[]> ops = plan(1000L, 30);
        int expectedHoldings = START_HOLDINGS * PARTICIPANTS;
        BigDecimal expectedBalance = START_BALANCE.multiply(BigDecimal.valueOf(PARTICIPANTS));

        // workers=2 를 유지하되, 2개씩 배치로 실행하고 배치마다 검사한다.
        // 전부 동시에 던지면 "어느 op 에서 깨졌는지" 알 수 없기 때문이다.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int firstBreakBatch = -1;
        List<String> trace = new ArrayList<>();

        for (int i = 0; i < ops.size(); i += 2) {
            int end = Math.min(i + 2, ops.size());
            CountDownLatch latch = new CountDownLatch(end - i);
            List<String> batchResults = new ArrayList<>();
            for (int j = i; j < end; j++) {
                final int idx = j;
                pool.submit(() -> {
                    String r;
                    try {
                        execute(e, ops.get(idx));
                        r = "OK";
                    } catch (Throwable t) {
                        r = t.getClass().getSimpleName();
                    } finally {
                        latch.countDown();
                    }
                    synchronized (batchResults) { batchResults.add("op" + idx + ":" + r); }
                });
            }
            latch.await(60, TimeUnit.SECONDS);
            Thread.sleep(50);   // 커밋 반영 여유

            int h = totalHoldings(e);
            BigDecimal b = totalBalance(e);
            boolean broken = (h != expectedHoldings) || (b.compareTo(expectedBalance) != 0);
            if (broken && firstBreakBatch < 0) {
                firstBreakBatch = i;
                trace.add("배치 op" + i + "~" + (end - 1) + " FIRST_BREAK "
                    + batchResults + " holdings=" + h + "(기대 " + expectedHoldings + ")"
                    + " balanceDelta=" + b.subtract(expectedBalance).toPlainString());
            }
        }
        pool.shutdownNow();

        int finalH = totalHoldings(e);
        BigDecimal finalB = totalBalance(e);

        Map<String, String> rec = RunContext.base("SEED1000_TRACE", 2, 1);
        rec.put("total_requests", String.valueOf(ops.size()));
        rec.put("first_break_batch", String.valueOf(firstBreakBatch));
        rec.put("final_holdings", String.valueOf(finalH));
        rec.put("expected_holdings", String.valueOf(expectedHoldings));
        rec.put("holdings_delta", String.valueOf(finalH - expectedHoldings));
        rec.put("final_balance", finalB.toPlainString());
        rec.put("expected_balance", expectedBalance.toPlainString());
        rec.put("balance_delta", finalB.subtract(expectedBalance).toPlainString());
        rec.put("trace", trace.isEmpty() ? "none" : String.join(" | ", trace).replace(",", ";"));
        RunContext.append("seed1000_investigation.csv", rec);

        System.out.println("\n===== [추적] 최초 파괴 지점 =====");
        System.out.println("최초 파괴 배치 = " + (firstBreakBatch < 0 ? "없음" : "op" + firstBreakBatch));
        trace.forEach(t -> System.out.println("  " + t));
        System.out.println("최종 holdings delta = " + (finalH - expectedHoldings));
        System.out.println("최종 balance delta  = " + finalB.subtract(expectedBalance).toPlainString());
        System.out.println("=================================\n");
    }

    // ─────────── 3. delta-debugging 최소화 ───────────

    @Test
    @DisplayName("[최소화] 실패를 유지하는 최소 operation 집합을 찾는다")
    void minimize_failingSubset() throws Exception {
        List<int[]> full = plan(1000L, 30);
        List<String> shrinkLog = new ArrayList<>();

        if (!fails(full)) {
            System.out.println("\n[최소화] 원본 30개가 재현되지 않아 최소화를 중단한다.\n");
            return;
        }
        shrinkLog.add("30");

        List<int[]> current = new ArrayList<>(full);
        boolean improved = true;
        while (improved && current.size() > 1) {
            improved = false;
            for (int i = current.size() - 1; i >= 0; i--) {
                List<int[]> candidate = new ArrayList<>(current);
                candidate.remove(i);
                if (fails(candidate)) {
                    current = candidate;          // 실패 유지 -> 축소 채택
                    shrinkLog.add(String.valueOf(current.size()));
                    improved = true;
                    break;
                }
                // 실패 유지 못하면 원본으로 되돌린다(아무것도 하지 않음)
            }
        }

        Map<String, String> rec = RunContext.base("SEED1000_MINIMIZE", 2, 1);
        rec.put("original_ops", "30");
        rec.put("minimal_ops", String.valueOf(current.size()));
        rec.put("shrink_path", String.join(" -> ", shrinkLog));
        StringBuilder sb = new StringBuilder();
        for (int[] op : current) {
            sb.append("u").append(op[0]).append(op[1] == 1 ? ":BUY:" : ":SELL:")
              .append(op[2]).append(" ");
        }
        rec.put("minimal_sequence", sb.toString().trim());
        RunContext.append("seed1000_investigation.csv", rec);

        System.out.println("\n===== [최소화] delta-debugging =====");
        System.out.println("축소 경로 = " + String.join(" -> ", shrinkLog));
        System.out.println("최소 집합 크기 = " + current.size());
        System.out.println("최소 시퀀스 = " + sb.toString().trim());
        System.out.println("===================================\n");
    }

    @Test
    @DisplayName("[재현률] 4-operation subset 을 fails() 와 동일 실행 모델로 100회 실행")
    void reproductionRateOfMinimalSubset() throws Exception {
        // fails() 와 완전히 동일한 실행 모델을 사용한다:
        // 같은 ExecutorService(고정 2), 같은 submit 방식, barrier 없음,
        // 같은 cleanup/transaction 구조.
        List<int[]> subset = List.of(
            new int[]{2, 0, 2},   // u2 SELL 2
            new int[]{1, 1, 5},   // u1 BUY 5
            new int[]{0, 1, 5},   // u0 BUY 5
            new int[]{2, 0, 2});  // u2 SELL 2

        int runs = Integer.getInteger("repro.runs", 100);
        int violations = 0;
        List<String> deltas = new ArrayList<>();
        int expectedHoldings = START_HOLDINGS * PARTICIPANTS;
        BigDecimal expectedBalance = START_BALANCE.multiply(BigDecimal.valueOf(PARTICIPANTS));

        for (int i = 0; i < runs; i++) {
            cleanUp();
            Env e = newEnv();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch latch = new CountDownLatch(subset.size());
            for (int[] op : subset) {
                pool.submit(() -> {
                    try { execute(e, op); } catch (Throwable ignored) {
                    } finally { latch.countDown(); }
                });
            }
            latch.await(120, TimeUnit.SECONDS);
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
            Thread.sleep(100);

            int h = totalHoldings(e);
            BigDecimal b = totalBalance(e);
            long trades = tradeRepository.count();
            if (h != expectedHoldings || b.compareTo(expectedBalance) != 0) {
                violations++;
                StringBuilder per = new StringBuilder();
                for (User u : e.users) {
                    BigDecimal ub = accountsRepository.findAll().stream()
                        .filter(a -> a.getUser().getUserId().equals(u.getUserId()))
                        .findFirst().map(Accounts::getBalance).orElse(BigDecimal.ZERO);
                    int uh = holdingsRepository.findByUserAndStock(u, e.stock)
                        .map(Holdings::getQuantity).orElse(-1);
                    per.append(u.getName()).append("[h").append(uh - START_HOLDINGS)
                       .append(" b").append(ub.subtract(START_BALANCE).toPlainString())
                       .append("] ");
                }
                deltas.add("run" + i + " holdingsDelta=" + (h - expectedHoldings)
                    + " balanceDelta=" + b.subtract(expectedBalance).toPlainString()
                    + " trades=" + trades + " | " + per);
            }
        }

        Map<String, String> rec = RunContext.base("MINIMAL_REPRO_RATE", 2, runs);
        rec.put("subset_size", "4");
        rec.put("runs", String.valueOf(runs));
        rec.put("violations", String.valueOf(violations));
        rec.put("reproduction_rate_pct",
            String.format("%.1f", 100.0 * violations / runs));
        rec.put("deltas", deltas.isEmpty() ? "none"
            : String.join(" | ", deltas.subList(0, Math.min(10, deltas.size())))
                .replace(",", ";"));
        RunContext.append("seed1000_investigation.csv", rec);

        System.out.println("\n===== [재현률] 4-op subset, fails() 동일 실행 모델 =====");
        System.out.println("실행 = " + runs + " / 위반 = " + violations
            + " (" + String.format("%.1f", 100.0 * violations / runs) + "%)");
        deltas.stream().limit(10).forEach(d -> System.out.println("  " + d));
        if (violations == 0) {
            System.out.println(">>> 재현률 0%. 4-operation 축소는 실패 schedule 을 보존하지 못했다.");
            System.out.println(">>> 원본 30 operation 으로 돌아가야 한다.");
        }
        System.out.println("======================================================\n");
    }

    @Test
    @DisplayName("[SELL/Trade 추적] 4-op subset 에서 주문별 체결량과 Trade 기록을 대조")
    void traceSellTradeMismatch() throws Exception {
        cleanUp();
        Env e = newEnv();
        List<int[]> subset = List.of(
            new int[]{2, 0, 2}, new int[]{1, 1, 5},
            new int[]{0, 1, 5}, new int[]{2, 0, 2});

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch latch = new CountDownLatch(subset.size());
        for (int[] op : subset) {
            pool.submit(() -> {
                try { execute(e, op); } catch (Throwable ignored) {
                } finally { latch.countDown(); }
            });
        }
        latch.await(120, TimeUnit.SECONDS);
        pool.shutdown();
        pool.awaitTermination(30, TimeUnit.SECONDS);
        Thread.sleep(150);

        System.out.println("\n===== [SELL/Trade 추적] =====");
        int sellCompletedQty = 0;
        for (Order o : orderRepository.findAll()) {
            System.out.println("  order#" + o.getId() + " " + o.getOrderType()
                + " remaining=" + o.getQuantity() + " status=" + o.getStatus());
        }
        int tradeQty = 0;
        for (Trade t : tradeRepository.findAll()) {
            tradeQty += t.getExecutedQuantity();
            System.out.println("  trade#" + t.getId()
                + " type=" + t.getOrderType() + " qty=" + t.getExecutedQuantity());
        }
        // 주문 기준 체결량: SELL 주문들의 (최초수량 - 잔량) 합계
        // 최초 수량은 subset 에서 알고 있다: SELL 2주 x 2건 = 4주
        int sellOriginal = 4;
        int sellRemaining = orderRepository.findAll().stream()
            .filter(o -> o.getOrderType() == OrderType.SELL)
            .mapToInt(Order::getQuantity).sum();
        sellCompletedQty = sellOriginal - sellRemaining;

        System.out.println("  --- 대조 ---");
        System.out.println("  SELL 주문 기준 체결량 = " + sellCompletedQty
            + " (최초 " + sellOriginal + " - 잔량 " + sellRemaining + ")");
        System.out.println("  Trade 기록 수량 합계  = " + tradeQty);
        System.out.println("  일치 여부 = " + (sellCompletedQty == tradeQty));
        System.out.println("  Holdings 총합 = " + totalHoldings(e)
            + " (기대 " + (START_HOLDINGS * PARTICIPANTS) + ")");
        System.out.println("=============================\n");

        Map<String, String> rec = RunContext.base("SELL_TRADE_TRACE", 2, 1);
        rec.put("sell_original", String.valueOf(sellOriginal));
        rec.put("sell_remaining", String.valueOf(sellRemaining));
        rec.put("sell_executed_by_order", String.valueOf(sellCompletedQty));
        rec.put("trade_recorded_qty", String.valueOf(tradeQty));
        rec.put("match", String.valueOf(sellCompletedQty == tradeQty));
        rec.put("total_holdings", String.valueOf(totalHoldings(e)));
        RunContext.append("seed1000_investigation.csv", rec);
    }

    /** 주어진 operation 집합이 자산 보존 위반을 재현하는지 확인한다. */
    private boolean fails(List<int[]> ops) throws Exception {
        cleanUp();
        Env e = newEnv();
        int expectedHoldings = START_HOLDINGS * PARTICIPANTS;
        BigDecimal expectedBalance = START_BALANCE.multiply(BigDecimal.valueOf(PARTICIPANTS));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch latch = new CountDownLatch(ops.size());
        for (int[] op : ops) {
            pool.submit(() -> {
                try {
                    execute(e, op);
                } catch (Throwable ignored) {
                    // 실패 여부는 자산 보존으로만 판단한다
                } finally {
                    latch.countDown();
                }
            });
        }
        latch.await(120, TimeUnit.SECONDS);
        pool.shutdown();
        pool.awaitTermination(30, TimeUnit.SECONDS);
        Thread.sleep(100);

        int h = totalHoldings(e);
        BigDecimal b = totalBalance(e);
        return (h != expectedHoldings) || (b.compareTo(expectedBalance) != 0);
    }
}
