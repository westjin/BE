package com.example.iotl.repository;

import com.example.iotl.entity.Order;
import com.example.iotl.entity.Order.OrderStatus;
import com.example.iotl.entity.Order.OrderType;
import com.example.iotl.entity.User;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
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
     * [후보 B] 조건부 UPDATE 로 주문 수량을 원자적으로 차감한다.
     *
     * <p>WHERE 절이 "아직 체결 가능한 상태이고 잔량이 충분한가"를 DB 레벨에서
     * 원자적으로 판정한다. 조건을 만족하지 못하면 <b>영향 행 수 0</b> 을 반환한다.
     *
     * <p>영향 행 0 은 "다른 트랜잭션이 이 후보를 먼저 소비했다"는 뜻이며,
     * 거래 전체를 실패시키는 대신 호출자가 최신 후보를 재조회하도록 한다.
     *
     * <p>상태를 SET 안에서 CASE 로 계산하지 않고 파라미터로 받는 이유:
     * MySQL 은 SET 절을 <b>왼쪽에서 오른쪽 순서로</b> 평가한다. 따라서
     * {@code SET quantity = quantity - :qty, status = CASE WHEN quantity - :qty = 0 ...}
     * 로 쓰면 status 를 계산하는 시점에 quantity 가 이미 차감된 뒤라
     * 항상 PARTIAL 로 잘못 판정된다(실측 확인). 계산은 호출자가 하고
     * WHERE 의 {@code quantity = :expectedQty} 로 그 계산의 전제를 검증한다.
     *
     * <p>WHERE 를 {@code >=} 가 아니라 {@code =} 로 둔 것도 같은 이유다.
     * 호출자가 "잔량이 N일 때 M을 빼면 상태는 X"라고 판단했으므로,
     * 그 사이 잔량이 바뀌었다면 판단 자체가 무효이니 0 row 로 실패해야 한다.
     *
     * <p>flushAutomatically / clearAutomatically 가 필요한 이유:
     * @Modifying 벌크 연산은 영속성 컨텍스트를 우회한다. flush 하지 않으면
     * 앞선 변경이 DB 에 반영되지 않은 채 UPDATE 가 나가고, clear 하지 않으면
     * 1차 캐시의 Order 인스턴스가 DB 와 어긋난 stale 상태로 남는다.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Order o SET "
        + "o.quantity = o.quantity - :qty, "
        + "o.status = :newStatus "
        + "WHERE o.id = :orderId "
        + "AND o.status IN ('PENDING', 'PARTIAL') "
        + "AND o.quantity = :expectedQty")
    int consumeQuantity(@Param("orderId") Long orderId,
        @Param("qty") int qty,
        @Param("expectedQty") int expectedQty,
        @Param("newStatus") Order.OrderStatus newStatus);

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

