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
import com.example.iotl.service.CandidateConsumedException;
import com.example.iotl.service.TradeService;
import java.math.BigDecimal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * [프로브] REQUIRED 내부 메서드에서 RuntimeException 이 발생하면
 * 동일 물리 트랜잭션이 rollback-only 로 마킹되는지 검증.
 *
 * <p>후보 B는 CAS 가 0 row 일 때 CandidateConsumedException(RuntimeException)을 던지고,
 * 바깥의 match() 루프가 이를 catch 해서 "계속 진행"하려 한다.
 *
 * <p>그런데 TradeService.trade() 는 @Transactional(REQUIRED) 이고
 * OrderService.placeOrder() 와 <b>같은 물리 트랜잭션</b>을 공유한다
 * (TransactionBoundaryProbeTest 로 확인). Spring 의 트랜잭션 인터셉터는
 * 내부 REQUIRED 메서드에서 언체크 예외가 빠져나가면 해당 트랜잭션을
 * rollback-only 로 마킹한다. 그러면 바깥에서 catch 해서 계속 진행해도
 * 최종 커밋 시점에 UnexpectedRollbackException 이 터진다.
 *
 * <p>production 코드는 수정하지 않는다. 순수 관찰용이다.
 */
@DisplayName("[프로브] REQUIRED 내부 RuntimeException 과 rollback-only")
class RollbackOnlyProbeTest extends TradingSliceTest {

    @Autowired TradeService tradeService;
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
    private User buyer;
    private Stocks stock;

    @BeforeEach
    void setUp() {
        cleanUp();
        seller = userRepository.save(User.builder().username("RS_" + System.nanoTime())
            .name("s").role("USER").email("rs_" + System.nanoTime() + "@t.com").build());
        buyer = userRepository.save(User.builder().username("RB_" + System.nanoTime())
            .name("b").role("USER").email("rb_" + System.nanoTime() + "@t.com").build());
        accountsRepository.save(Accounts.builder().user(seller)
            .balance(BigDecimal.ZERO).realizedProfit(BigDecimal.ZERO).build());
        accountsRepository.save(Accounts.builder().user(buyer)
            .balance(new BigDecimal("1000000.00")).realizedProfit(BigDecimal.ZERO).build());
        stock = stocksRepository.save(Stocks.builder()
            .stockCode("O" + (System.nanoTime() % 100000)).stockName("롤백프로브").build());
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

    /** 별도 스레드의 독립 트랜잭션에서 주문 잔량을 소비하고 커밋한다. */
    private void consumeInOtherTx(Long orderId) {
        java.util.concurrent.ExecutorService pool =
            java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            pool.submit(() -> txTemplate.execute(st -> {
                Order o = orderRepository.findById(orderId).orElseThrow();
                o.setQuantity(0);
                o.setStatus(OrderStatus.COMPLETED);
                orderRepository.saveAndFlush(o);
                return null;
            })).get(20, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("별도 트랜잭션 실패", e);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    @DisplayName("CAS 실패 예외를 바깥에서 catch 해도 트랜잭션은 rollback-only 가 되는가")
    void catchingRuntimeExceptionStillMarksRollbackOnly() {
        // sellOrder 의 잔량을 0으로 만들어 CAS 가 0 row 를 반환하도록 유도한다.
        Order sellOrder = orderRepository.save(Order.builder()
            .user(seller).stock(stock).orderType(OrderType.SELL)
            .price(PRICE).quantity(3).status(OrderStatus.PENDING).build());
        Order buyOrder = orderRepository.save(Order.builder()
            .user(buyer).stock(stock).orderType(OrderType.BUY)
            .price(PRICE).quantity(1).status(OrderStatus.PENDING).build());

        StringBuilder log = new StringBuilder();
        Throwable outcome = null;

        try {
            txTemplate.execute(status -> {
                log.append("트랜잭션 시작: active=")
                   .append(TransactionSynchronizationManager.isActualTransactionActive())
                   .append("\n");

                // 다른 트랜잭션이 먼저 소비한 상황을 흉내낸다:
                // 직접 UPDATE 로 잔량을 0/COMPLETED 로 만들고 flush.
                // 호출자는 잔량 3인 상태로 sellOrder 를 들고 있다.
                Order s = orderRepository.findById(sellOrder.getId()).orElseThrow();

                // 그 사이 "다른 트랜잭션"이 잔량을 소비하고 커밋한 상황을 만든다.
                // 별도 스레드의 독립 트랜잭션이어야 실제 상황과 같다.
                consumeInOtherTx(sellOrder.getId());
                log.append("별도 트랜잭션이 sellOrder 잔량을 소비하고 COMMIT\n");
                log.append("호출자 인스턴스의 잔량 = ").append(s.getQuantity())
                   .append(" -> CAS expectedQty 불일치 예상\n");

                // trade() 호출 -> 내부에서 CandidateConsumedException 발생 예상
                try {
                    tradeService.trade(buyOrder, s);
                    log.append("trade() 정상 종료 (예상과 다름)\n");
                } catch (CandidateConsumedException e) {
                    log.append("CandidateConsumedException 을 바깥에서 catch 함: ")
                       .append(e.getMessage()).append("\n");
                } catch (RuntimeException e) {
                    log.append("다른 RuntimeException catch: ")
                       .append(e.getClass().getSimpleName()).append(" - ")
                       .append(e.getMessage()).append("\n");
                }

                log.append("catch 이후 rollbackOnly 마킹 여부 = ")
                   .append(status.isRollbackOnly()).append("\n");

                // 예외를 삼켰으니 정상 커밋을 시도한다.
                return null;
            });
            log.append("=> 트랜잭션이 정상 커밋되었다.\n");
        } catch (UnexpectedRollbackException e) {
            outcome = e;
            log.append("=> 커밋 시점에 UnexpectedRollbackException 발생: ")
               .append(e.getMessage()).append("\n");
        } catch (TransactionSystemException e) {
            outcome = e;
            log.append("=> 커밋 시점에 TransactionSystemException 발생: ")
               .append(e.getMessage()).append("\n");
        } catch (RuntimeException e) {
            outcome = e;
            log.append("=> 커밋 시점에 ").append(e.getClass().getSimpleName())
               .append(" 발생: ").append(e.getMessage()).append("\n");
        }

        System.out.println("\n===== [프로브] rollback-only 검증 =====");
        System.out.print(log);
        System.out.println("최종 예외 = "
            + (outcome == null ? "없음 (커밋 성공)" : outcome.getClass().getSimpleName()));
        System.out.println("=======================================\n");

        assertThat(log.toString()).contains("트랜잭션 시작: active=true");
    }
}
