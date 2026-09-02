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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * [프로브] REPEATABLE READ 스냅샷이 후보 B의 재조회 설계를 무력화하는지 검증.
 *
 * <p>후보 B는 CAS 가 0 row 를 반환하면 "다른 트랜잭션이 후보를 먼저 소비했다"고 보고
 * <b>동일 트랜잭션 안에서</b> 최신 후보를 재조회하도록 설계했다.
 * 그런데 MySQL 의 기본 격리수준인 REPEATABLE READ 에서는 하나의 트랜잭션 안에서
 * 일반 SELECT(consistent read)가 <b>트랜잭션 시작 시점의 스냅샷</b>을 계속 사용한다.
 *
 * <p>즉 재조회를 해도 이미 소비된 후보가 그대로 다시 나올 수 있고,
 * 그러면 재조회 루프는 같은 후보를 무한히 붙잡게 된다.
 *
 * <p>production 코드는 수정하지 않는다. 순수 관찰용 테스트다.
 */
@DisplayName("[프로브] REPEATABLE READ 스냅샷과 CAS 재조회")
class RepeatableReadSnapshotProbeTest extends TradingSliceTest {

    @Autowired OrderRepository orderRepository;
    @Autowired TradeRepository tradeRepository;
    @Autowired HoldingsRepository holdingsRepository;
    @Autowired AccountsRepository accountsRepository;
    @Autowired UserRepository userRepository;
    @Autowired StocksRepository stocksRepository;
    @Autowired TransactionTemplate txTemplate;
    @Autowired jakarta.persistence.EntityManager em;

    private static final BigDecimal PRICE = new BigDecimal("1000");
    private User seller;
    private Stocks stock;
    private Long first;
    private Long second;

    @BeforeEach
    void setUp() {
        cleanUp();
        seller = userRepository.save(User.builder().username("PS_" + System.nanoTime())
            .name("s").role("USER").email("ps_" + System.nanoTime() + "@t.com").build());
        accountsRepository.save(Accounts.builder().user(seller)
            .balance(BigDecimal.ZERO).realizedProfit(BigDecimal.ZERO).build());
        stock = stocksRepository.save(Stocks.builder()
            .stockCode("R" + (System.nanoTime() % 100000)).stockName("스냅샷").build());
        holdingsRepository.save(Holdings.builder().user(seller).stock(stock)
            .quantity(10).averageBuyPrice(PRICE).build());

        first = orderRepository.save(order(1)).getId();
        second = orderRepository.save(order(1)).getId();
    }

    private Order order(int qty) {
        return Order.builder().user(seller).stock(stock).orderType(OrderType.SELL)
            .price(PRICE).quantity(qty).status(OrderStatus.PENDING).build();
    }

    @AfterEach
    void tearDown() { cleanUp(); }

    private void cleanUp() {
        tradeRepository.deleteAll(); orderRepository.deleteAll();
        holdingsRepository.deleteAll(); accountsRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    @DisplayName("동일 트랜잭션 내 재조회는 소비된 후보를 그대로 반환한다 (일반 SELECT)")
    void consistentReadReturnsStaleCandidate() throws Exception {
        ExecutorService other = Executors.newSingleThreadExecutor();

        Long[] observed = txTemplate.execute(status -> {
            // (1) TxA 1차 조회 -> 스냅샷 확립
            Long firstRead = topCandidateId();

            // (2) 별도 트랜잭션(TxB)에서 1위 후보를 소비하고 커밋
            runInSeparateTx(other, () -> {
                Order o = orderRepository.findById(firstRead).orElseThrow();
                o.setQuantity(0);
                o.setStatus(OrderStatus.COMPLETED);
                orderRepository.saveAndFlush(o);
                return null;
            });

            // (3) TxA 2차 조회 - 동일 쿼리
            Long secondRead = topCandidateId();
            return new Long[]{firstRead, secondRead};
        });

        other.shutdown();

        System.out.println("\n======== [프로브] REPEATABLE READ 스냅샷 ========");
        System.out.println("후보 1위 orderId = " + first);
        System.out.println("후보 2위 orderId = " + second);
        System.out.println("TxA 1차 조회      = " + observed[0]);
        System.out.println("TxB 가 1위를 소비하고 COMMIT");
        System.out.println("TxA 2차 조회      = " + observed[1]);
        System.out.println();
        if (observed[1] != null && observed[1].equals(observed[0])) {
            System.out.println(">>> 결과: 소비된 후보를 그대로 재반환했다.");
            System.out.println(">>> 후보 B의 '동일 트랜잭션 내 재조회' 설계는 이 상태로는 무한 루프가 된다.");
        } else {
            System.out.println(">>> 결과: 다음 후보를 반환했다. 재조회가 동작한다.");
        }
        System.out.println("================================================\n");

        assertThat(observed[0]).as("1차 조회는 우선순위 1위를 반환해야 한다").isEqualTo(first);
    }

    @Test
    @DisplayName("잠금 읽기(FOR UPDATE)는 최신 상태를 읽어 다음 후보를 반환한다")
    void lockingReadSeesLatestCommittedState() throws Exception {
        ExecutorService other = Executors.newSingleThreadExecutor();

        Long[] observed = txTemplate.execute(status -> {
            Long firstRead = topCandidateId();

            runInSeparateTx(other, () -> {
                Order o = orderRepository.findById(firstRead).orElseThrow();
                o.setQuantity(0);
                o.setStatus(OrderStatus.COMPLETED);
                orderRepository.saveAndFlush(o);
                return null;
            });

            // 일반 SELECT 대신 잠금 읽기로 재조회
            // production 코드를 건드리지 않기 위해 EntityManager 로 직접 잠금 읽기를 수행한다.
            List<Order> locked = em.createQuery(
                    "SELECT o FROM Order o WHERE o.status IN ('PENDING','PARTIAL') "
                        + "AND o.orderType = :t AND o.stock.stockCode = :c "
                        + "AND o.price = :p AND o.quantity > 0 "
                        + "ORDER BY o.createdAt ASC, o.id ASC", Order.class)
                .setParameter("t", OrderType.SELL)
                .setParameter("c", stock.getStockCode())
                .setParameter("p", PRICE)
                .setLockMode(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                .setMaxResults(1)
                .getResultList();
            Long lockedRead = locked.isEmpty() ? null : locked.get(0).getId();
            return new Long[]{firstRead, lockedRead};
        });

        other.shutdown();

        System.out.println("\n======== [프로브] 잠금 읽기 재조회 ========");
        System.out.println("TxA 1차 조회(일반)      = " + observed[0]);
        System.out.println("TxB 가 1위를 소비하고 COMMIT");
        System.out.println("TxA 재조회(FOR UPDATE)  = " + observed[1]);
        System.out.println("후보 2위 orderId        = " + second);
        System.out.println("==========================================\n");
    }

    private Long topCandidateId() {
        List<Order> c = orderRepository.findMatchingOrders(
            OrderType.SELL, stock.getStockCode(), PRICE, -1L, -1L);
        return c.isEmpty() ? null : c.get(0).getId();
    }

    private <T> T runInSeparateTx(ExecutorService pool, Callable<T> work) {
        try {
            Future<T> f = pool.submit(() -> txTemplate.execute(s -> {
                try {
                    return work.call();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
            return f.get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("별도 트랜잭션 실행 실패", e);
        }
    }
}
