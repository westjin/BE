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
    //  (3) 같은 사용자의 반대 주문끼리 매칭되는 것을 제외한다(excludeUserId).
    //      신규 주문 "자신"은 orderType 조건만으로 이미 제외되므로
    //      o.id <> :excludeOrderId 는 두지 않는다.
    //      [A2-1] ExcludeOrderIdRedundancyProbeTest 로 중복 조건임을 증명했다.
    //      이 조건이 있으면 옵티마이저가 PRIMARY 레인지 스캔을 선택해
    //      idx_orders_matching 을 쓰지 않는다(A2-2 참조).
    @Query("SELECT o FROM Order o " +
        "WHERE o.status IN ('PENDING', 'PARTIAL') " +
        "AND o.orderType = :orderType " +
        "AND o.stock.stockCode = :stockCode " +
        "AND o.price = :price " +
        "AND o.user.userId <> :excludeUserId " +
        "AND o.quantity > 0 " +
        "ORDER BY o.createdAt ASC, o.id ASC")
    List<Order> findMatchingOrders(@Param("orderType") OrderType orderType,
        @Param("stockCode") String stockCode,
        @Param("price") BigDecimal price,
        @Param("excludeUserId") Long excludeUserId);

    /**
     * [A2] 우선순위가 가장 높은 후보 1건만 비관적 락으로 선점한다.
     *
     * <p>A1 대비 변경점: {@code o.id <> :excludeOrderId} 를 제거했다.
     * 이 조건이 있으면 옵티마이저가 PRIMARY 레인지 스캔을 선택해
     * idx_orders_matching 을 사용하지 않았고, 그 결과 LIMIT 1 인데도
     * 48행을 잠그며 대량 deadlock 이 발생했다(1차 실험 lock graph 참조).
     *
     * <p>신규 주문 자신은 orderType 조건만으로 이미 제외된다
     * ([A2-1] ExcludeOrderIdRedundancyProbeTest 로 증명).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o "
        + "WHERE o.status IN ('PENDING', 'PARTIAL') "
        + "AND o.orderType = :orderType "
        + "AND o.stock.stockCode = :stockCode "
        + "AND o.price = :price "
        + "AND o.user.userId <> :excludeUserId "
        + "AND o.quantity > 0 "
        + "ORDER BY o.createdAt ASC, o.id ASC")
    List<Order> lockTopMatchingOrders(@Param("orderType") OrderType orderType,
        @Param("stockCode") String stockCode,
        @Param("price") BigDecimal price,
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

