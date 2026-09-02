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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * S3(경합 부하) / S4(교차 거래 deadlock) 벤치마크.
 *
 * <p>두 실험 브랜치가 이 파일을 동일하게 공유한다.
 * {@code git diff exp/A exp/B -- src/test/} 가 비어야 실험이 공정하다.
 *
 * <p>설계 확정 사항:
 * <ul>
 *   <li>S3 는 10/50/100 세 단계로 측정한다.</li>
 *   <li>SELL 주문은 <b>서로 다른 seller</b> 가 낸다. 동일 seller 로 하면
 *       Holdings/Accounts 의 기존 PESSIMISTIC_WRITE 가 병목이 되어
 *       두 Order 전략의 차이를 가려버리기 때문이다.</li>
 *   <li>커넥션 풀은 요청 수보다 충분히 크게 설정한다(application-tradetest.yml).
 *       pool=20 조건은 보조 실험으로 분리한다.</li>
 * </ul>
 */
@DisplayName("[S3/S4] 경합 부하 및 deadlock 벤치마크")
class TradingBenchmarkTest extends TradingSliceTest {

    @Autowired OrderService orderService;
    @Autowired OrderRepository orderRepository;
    @Autowired TradeRepository tradeRepository;
    @Autowired HoldingsRepository holdingsRepository;
    @Autowired AccountsRepository accountsRepository;
    @Autowired UserRepository userRepository;
    @Autowired StocksRepository stocksRepository;
    @Autowired DataSource dataSource;

    private static final BigDecimal PRICE = new BigDecimal("1000");
    private static final BigDecimal RICH = new BigDecimal("100000000.00");

    /** 브랜치 식별용. 결과 표에 함께 출력해 어느 후보의 수치인지 남긴다. */
    private static final String VARIANT =
        System.getProperty("bench.variant", "BASE(대책없음)");

    private Stocks stock;

    @BeforeEach
    void setUp() {
        cleanUp();
        stock = stocksRepository.save(Stocks.builder()
            .stockCode("B" + (System.nanoTime() % 100000)).stockName("벤치마크").build());
    }

    @AfterEach
    void tearDown() {
        cleanUp();
    }

    private void cleanUp() {
        tradeRepository.deleteAll();
        orderRepository.deleteAll();
        holdingsRepository.deleteAll();
        accountsRepository.deleteAll();
        userRepository.deleteAll();
    }

    // ────────────────────────────── S3 ──────────────────────────────

    @Test
    @DisplayName("S3: 경합 부하 10/50/100 단계별 측정")
    void s3ContentionBenchmark() throws Exception {
        List<S3Result> results = new ArrayList<>();
        for (int n : new int[]{10, 50, 100}) {
            // 워밍업 1회(집계 제외) 후 본 측정
            runS3(n, true);
            results.add(runS3(n, false));
        }
        printS3Table(results);

        // [안전성] 어떤 후보에서도 절대 위반되면 안 되는 성질:
        // 매도 물량(N주)보다 많이 체결되어서는 안 된다. 초과 = 자산 복제.
        // 반대로 "N건 전부 체결"은 후보의 재시도 능력에 따라 달라지므로
        // assert 가 아니라 비교 지표(체결률)로 표에 기록한다.
        for (S3Result r : results) {
            assertThat(r.executedQtySum)
                .as("[%s] N=%d: 매도 물량 %d주를 초과 체결하면 자산 복제다",
                    VARIANT, r.n, r.n)
                .isLessThanOrEqualTo(r.n);
            assertThat(r.tradeCount)
                .as("[%s] N=%d: 체결 건수가 매도 주문 수를 넘을 수 없다", VARIANT, r.n)
                .isLessThanOrEqualTo(r.n);
        }
    }

    private S3Result runS3(int n, boolean warmup) throws Exception {
        cleanUp();
        stock = stocksRepository.save(Stocks.builder()
            .stockCode("B" + (System.nanoTime() % 100000)).stockName("벤치마크").build());

        // 서로 다른 seller n명이 각각 1주씩 매도 주문을 낸다.
        // (동일 seller 로 하면 Holdings/Accounts 락이 Order 전략 차이를 가린다)
        List<User> sellers = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            User s = saveUser("S" + i);
            accountsRepository.save(Accounts.builder().user(s)
                .balance(BigDecimal.ZERO).realizedProfit(BigDecimal.ZERO).build());
            holdingsRepository.save(Holdings.builder().user(s).stock(stock)
                .quantity(1).averageBuyPrice(PRICE).build());
            sellers.add(s);
        }
        for (User s : sellers) {
            orderService.placeOrder(s.getUsername(), req(OrderType.SELL, 1));
        }

        // 서로 다른 buyer n명이 동시에 1주씩 매수 주문을 낸다.
        List<User> buyers = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            User b = saveUser("B" + i);
            accountsRepository.save(Accounts.builder().user(b)
                .balance(RICH).realizedProfit(BigDecimal.ZERO).build());
            buyers.add(b);
        }

        ExecutorService pool = Executors.newFixedThreadPool(n);
        CyclicBarrier barrier = new CyclicBarrier(n);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger deadlocks = new AtomicInteger();
        AtomicInteger lockTimeouts = new AtomicInteger();
        ConcurrentLinkedQueue<Throwable> others = new ConcurrentLinkedQueue<>();
        long[] latencies = new long[n];
        boolean[] succeeded = new boolean[n];
        String[] failKinds = new String[n];

        Map<String, Long> before = BenchmarkSupport.snapshot(dataSource);
        long t0 = System.nanoTime();

        for (int i = 0; i < n; i++) {
            final int idx = i;
            final User buyer = buyers.get(i);
            pool.submit(() -> {
                long s = 0;
                try {
                    barrier.await(30, TimeUnit.SECONDS);
                    s = System.nanoTime();
                    orderService.placeOrder(buyer.getUsername(), req(OrderType.BUY, 1));
                    ok.incrementAndGet();
                    succeeded[idx] = true;
                } catch (Throwable t) {
                    if (BenchmarkSupport.isDeadlock(t)) {
                        deadlocks.incrementAndGet();
                        failKinds[idx] = "deadlock(1213)";
                    } else if (BenchmarkSupport.isLockWaitTimeout(t)) {
                        lockTimeouts.incrementAndGet();
                        failKinds[idx] = "lockTimeout(1205)";
                    } else {
                        others.add(t);
                        failKinds[idx] = t.getClass().getSimpleName();
                    }
                } finally {
                    latencies[idx] = s == 0 ? 0 : (System.nanoTime() - s) / 1_000_000;
                    done.countDown();
                }
            });
        }

        boolean finished = done.await(180, TimeUnit.SECONDS);
        long totalMs = (System.nanoTime() - t0) / 1_000_000;
        pool.shutdownNow();
        Map<String, Long> after = BenchmarkSupport.snapshot(dataSource);

        S3Result r = new S3Result();
        r.n = n;
        r.finished = finished;
        r.success = ok.get();
        r.deadlocks = deadlocks.get();
        r.lockTimeouts = lockTimeouts.get();
        r.otherFailures = others.size();
        r.otherSample = others.isEmpty() ? "-"
            : others.peek().getClass().getSimpleName() + ": " + shortMsg(others.peek());
        r.totalMs = totalMs;
        long[] okLat = new long[0];
        long[] failLat = new long[0];
        {
            List<Long> o = new ArrayList<>();
            List<Long> f = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (latencies[i] <= 0) continue;
                if (succeeded[i]) o.add(latencies[i]); else f.add(latencies[i]);
            }
            okLat = o.stream().sorted().mapToLong(Long::longValue).toArray();
            failLat = f.stream().sorted().mapToLong(Long::longValue).toArray();
        }
        r.okAvg = BenchmarkSupport.mean(okLat);
        r.okP95 = BenchmarkSupport.percentile(okLat, 0.95);
        r.failAvg = BenchmarkSupport.mean(failLat);
        r.failP95 = BenchmarkSupport.percentile(failLat, 0.95);
        java.util.Map<String, Integer> kinds = new java.util.LinkedHashMap<>();
        for (String k : failKinds) if (k != null) kinds.merge(k, 1, Integer::sum);
        r.failKinds = kinds;
        r.delta = BenchmarkSupport.delta(before, after);
        r.tradeCount = (int) tradeRepository.count();
        r.executedQtySum = tradeRepository.findAll().stream()
            .mapToInt(Trade::getExecutedQuantity).sum();
        r.warmup = warmup;
        return r;
    }

    // ────────────────────────────── S4 ──────────────────────────────

    @Test
    @DisplayName("S4: 교차 거래 deadlock 측정 (A<->B 상호 매수/매도)")
    void s4CrossTradeDeadlock() throws Exception {
        int pairs = 20;
        List<User> aSide = new ArrayList<>();
        List<User> bSide = new ArrayList<>();

        for (int i = 0; i < pairs; i++) {
            User a = saveUser("XA" + i);
            User b = saveUser("XB" + i);
            for (User u : List.of(a, b)) {
                accountsRepository.save(Accounts.builder().user(u)
                    .balance(RICH).realizedProfit(BigDecimal.ZERO).build());
                holdingsRepository.save(Holdings.builder().user(u).stock(stock)
                    .quantity(10).averageBuyPrice(PRICE).build());
            }
            aSide.add(a);
            bSide.add(b);
        }

        int threads = pairs * 2;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger deadlocks = new AtomicInteger();
        AtomicInteger lockTimeouts = new AtomicInteger();
        AtomicInteger ok = new AtomicInteger();
        ConcurrentLinkedQueue<Throwable> others = new ConcurrentLinkedQueue<>();

        Map<String, Long> before = BenchmarkSupport.snapshot(dataSource);
        long t0 = System.nanoTime();

        for (int i = 0; i < pairs; i++) {
            final User a = aSide.get(i);
            final User b = bSide.get(i);
            // A는 팔고 B는 산다 / 동시에 B는 팔고 A는 산다 -> 락 순서가 정확히 역전
            pool.submit(() -> runCross(barrier, done, ok, deadlocks, lockTimeouts, others,
                a, OrderType.SELL, b, OrderType.BUY));
            pool.submit(() -> runCross(barrier, done, ok, deadlocks, lockTimeouts, others,
                b, OrderType.SELL, a, OrderType.BUY));
        }

        boolean finished = done.await(180, TimeUnit.SECONDS);
        long totalMs = (System.nanoTime() - t0) / 1_000_000;
        pool.shutdownNow();
        Map<String, Long> delta = BenchmarkSupport.delta(before,
            BenchmarkSupport.snapshot(dataSource));

        System.out.println("\n=========== [S4] 교차 거래 deadlock (" + VARIANT + ") ===========");
        System.out.println("스레드 수            = " + threads + " (쌍 " + pairs + ")");
        System.out.println("정상 종료            = " + finished);
        System.out.println("성공                 = " + ok.get());
        System.out.println("deadlock (errno 1213)= " + deadlocks.get());
        System.out.println("lock timeout (1205)  = " + lockTimeouts.get());
        System.out.println("기타 예외            = " + others.size()
            + (others.isEmpty() ? "" : " (" + shortMsg(others.peek()) + ")"));
        System.out.println("총 수행시간(ms)      = " + totalMs);
        System.out.println("Innodb_row_lock_waits delta = " + delta.get("Innodb_row_lock_waits"));
        System.out.println("Com_rollback delta          = " + delta.get("Com_rollback"));
        System.out.println("주의: deadlock 이 두 후보 모두에서 발생하면 A/B 우열이 아니라");
        System.out.println("      Holdings/Accounts lock order 문제(공통 잔여 과제)로 분리한다.");
        System.out.println("================================================================\n");
    }

    private void runCross(CyclicBarrier barrier, CountDownLatch done, AtomicInteger ok,
        AtomicInteger deadlocks, AtomicInteger lockTimeouts,
        ConcurrentLinkedQueue<Throwable> others,
        User seller, OrderType sellType, User buyer, OrderType buyType) {
        try {
            barrier.await(30, TimeUnit.SECONDS);
            orderService.placeOrder(seller.getUsername(), req(sellType, 1));
            orderService.placeOrder(buyer.getUsername(), req(buyType, 1));
            ok.incrementAndGet();
        } catch (Throwable t) {
            if (BenchmarkSupport.isDeadlock(t)) {
                deadlocks.incrementAndGet();
            } else if (BenchmarkSupport.isLockWaitTimeout(t)) {
                lockTimeouts.incrementAndGet();
            } else {
                others.add(t);
            }
        } finally {
            done.countDown();
        }
    }

    // ────────────────────────────── 출력 ──────────────────────────────

    private void printS3Table(List<S3Result> rs) {
        System.out.println("\n================= [S3] 경합 부하 결과 (" + VARIANT + ") =================");
        System.out.printf("%-5s %-9s %-7s %-6s %-9s %-8s %-7s %-9s %-9s %-9s %-9s%n",
            "N", "체결/기대", "체결률", "성공", "deadlock", "lockTO", "총ms",
            "성공평균", "성공p95", "실패평균", "실패p95");
        for (S3Result r : rs) {
            System.out.printf("%-5d %-9s %-7s %-6d %-9d %-8d %-7d %-9d %-9d %-9d %-9d%n",
                r.n,
                r.tradeCount + "/" + r.n,
                String.format("%.0f%%", 100.0 * r.tradeCount / r.n),
                r.success, r.deadlocks, r.lockTimeouts, r.totalMs,
                r.okAvg, r.okP95, r.failAvg, r.failP95);
        }
        System.out.println("--- 실패 유형 분포 ---");
        for (S3Result r : rs) {
            System.out.println("N=" + r.n + " : "
                + (r.failKinds == null || r.failKinds.isEmpty() ? "없음" : r.failKinds));
        }
        System.out.println("----------------------------------------------------------------");
        System.out.printf("%-6s %-14s %-10s %-10s %-10s %-10s%n",
            "N", "lock_waits", "select", "update", "insert", "rollback");
        for (S3Result r : rs) {
            System.out.printf("%-6d %-14d %-10d %-10d %-10d %-10d%n",
                r.n,
                r.delta.get("Innodb_row_lock_waits"),
                r.delta.get("Com_select"),
                r.delta.get("Com_update"),
                r.delta.get("Com_insert"),
                r.delta.get("Com_rollback"));
        }
        for (S3Result r : rs) {
            if (r.otherFailures > 0) {
                System.out.println("N=" + r.n + " 기타 예외 " + r.otherFailures
                    + "건, 예: " + r.otherSample);
            }
            if (!r.finished) {
                System.out.println("N=" + r.n + " 타임아웃: 180초 내 미완료");
            }
        }
        System.out.println("================================================================\n");
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        if (m == null) {
            return "(no message)";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 120 ? m.substring(0, 120) + "..." : m;
    }

    private User saveUser(String prefix) {
        return userRepository.save(User.builder()
            .username(prefix + "_" + System.nanoTime())
            .name(prefix).role("USER")
            .email(prefix + "_" + System.nanoTime() + "@t.com")
            .build());
    }

    private OrderRequestDto req(OrderType type, int qty) {
        OrderRequestDto d = new OrderRequestDto();
        d.setStockCode(stock.getStockCode());
        d.setOrderType(type);
        d.setPrice(PRICE);
        d.setQuantity(qty);
        return d;
    }

    private static class S3Result {
        int n;
        boolean warmup;
        boolean finished;
        int success;
        int deadlocks;
        int lockTimeouts;
        int otherFailures;
        String otherSample;
        long totalMs;
        long okAvg;
        long okP95;
        long failAvg;
        long failP95;
        java.util.Map<String, Integer> failKinds;
        int tradeCount;
        int executedQtySum;
        Map<String, Long> delta;
    }
}
