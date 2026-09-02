package com.example.iotl.repository;

import com.example.iotl.entity.Order;
import com.example.iotl.entity.Order.OrderStatus;
import com.example.iotl.entity.Order.OrderType;
import com.example.iotl.entity.User;
import java.math.BigDecimal;
import java.util.List;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;


public interface OrderRepository extends JpaRepository<Order, Long> {

    // 1. 주문 매칭 (체결용)
    //
    // [공통 베이스 변경 - 동시성 대책과 직교]
    //  (1) status 를 PENDING + PARTIAL 로 확장한다.
    //      기존에는 PENDING 만 조회해서, 부분 체결로 PARTIAL 이 된 주문이
    //      이후 어떤 신규 주문과도 매칭되지 못하고 영구히 대기했다.
    //      (PartialOrderRematchTest 로 재현됨)
    //  (2) 정렬에 orderId 를 tie-breaker 로 추가한다.
    //      created_at 은 초 단위 해상도라 동시 생성된 주문의 순서가 비결정적이었다.
    //      가격·시간 우선 원칙을 결정론적으로 만들기 위함이다.
    //  (3) 자기 자신(newOrder)과 자기 주문끼리의 매칭을 제외한다.
    //      매칭 loop 도입 시 자기 주문을 후보로 집어올 수 있기 때문이다.
    @Query("SELECT o FROM Order o " +
        "WHERE o.status IN ('PENDING', 'PARTIAL') " +
        "AND o.orderType = :orderType " +
        "AND o.stock.stockCode = :stockCode " +
        "AND o.price = :price " +
        "AND o.id <> :excludeOrderId " +
        "AND o.user.userId <> :excludeUserId " +
        "AND o.quantity > 0 " +
        "ORDER BY o.createdAt ASC, o.id ASC")
    List<Order> findMatchingOrders(@Param("orderType") OrderType orderType,
        @Param("stockCode") String stockCode,
        @Param("price") BigDecimal price,
        @Param("excludeOrderId") Long excludeOrderId,
        @Param("excludeUserId") Long excludeUserId);

    /**
     * [후보 A] 우선순위가 가장 높은 후보 1건만 비관적 락으로 선점한다.
     *
     * <p>전체 매칭 리스트를 잠그지 않고 1건만 잠근다. newOrder 에 잔량이 남으면
     * 호출자가 이 메서드를 다시 호출해 "다음 1건"을 가져간다.
     *
     * <p>정렬은 가격·시간 우선 원칙을 따르며, created_at 이 동일할 때는
     * order_id 를 tie-breaker 로 사용해 순서를 결정론적으로 만든다.
     *
     * <p>락 범위 근거(docs/experiments/EXPLAIN-baseline.md):
     * idx_orders_matching 이 (stock_code, order_type, price, ...) 순이므로
     * 락 경합은 "동일 종목 + 동일 가격" 버킷으로 한정된다.
     * 다른 가격 버킷은 대기 없이 진행됨을 행동 측정으로 확인했다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o "
        + "WHERE o.status IN ('PENDING', 'PARTIAL') "
        + "AND o.orderType = :orderType "
        + "AND o.stock.stockCode = :stockCode "
        + "AND o.price = :price "
        + "AND o.id <> :excludeOrderId "
        + "AND o.user.userId <> :excludeUserId "
        + "AND o.quantity > 0 "
        + "ORDER BY o.createdAt ASC, o.id ASC")
    List<Order> lockTopMatchingOrders(@Param("orderType") OrderType orderType,
        @Param("stockCode") String stockCode,
        @Param("price") BigDecimal price,
        @Param("excludeOrderId") Long excludeOrderId,
        @Param("excludeUserId") Long excludeUserId,
        Pageable pageable);

    // 2. 사용자 주문 내역 - 대기 중(PENDING)
    List<Order> findByUserAndStock_StockCodeAndStatus(User user, String stockCode,
        OrderStatus status);

    // 3. 사용자 주문 내역 - 체결됨 (COMPLETED or PARTIAL)
    List<Order> findByUserAndStock_StockCodeAndStatusIn(User user, String stockCode,
        List<OrderStatus> statuses);

    List<Order> findByUserAndStock_StockCode(User user, String stockCode);


        // 원금 (totalCash) = BUY + COMPLETED 주문의 quantity * price 총합
        @Query("SELECT SUM(o.price * o.quantity) " +
                "FROM Order o " +
                "WHERE o.user = :user " +
                "AND o.orderType = :orderType " +
                "AND o.status = :status")
        BigDecimal findTotalBuyAmountByUser(
                @Param("user") User user,
                @Param("orderType") Order.OrderType orderType,
                @Param("status") Order.OrderStatus status
        );


        List<Order> findByUser_UsernameAndOrderTypeAndStatus(String username, Order.OrderType orderType,
            Order.OrderStatus status);


    List<Order> findAllByUserAndStockStockCode(User user, String stockCode);


}

