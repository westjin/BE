package com.example.iotl.service;

import com.example.iotl.dto.TradeDto;
import com.example.iotl.entity.*;
import com.example.iotl.entity.Order.OrderStatus;
import com.example.iotl.entity.Order.OrderType;
import com.example.iotl.repository.HoldingsRepository;
import com.example.iotl.repository.OrderRepository;
import com.example.iotl.repository.TradeRepository;
import com.example.iotl.repository.AccountsRepository;
import jakarta.transaction.Transactional;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.math.RoundingMode;

@Service
@RequiredArgsConstructor
public class TradeService {

    private final HoldingsRepository holdingsRepository;
    private final OrderRepository orderRepository;
    private final TradeRepository tradeRepository;
    private final AccountsRepository accountsRepository;

    @Transactional
    public void trade(Order newOrder, Order matchedOrder) {
        // 1. 매수/매도 주문 판별
        Order buyOrder = (newOrder.getOrderType() == OrderType.BUY) ? newOrder : matchedOrder;
        Order sellOrder = (newOrder.getOrderType() == OrderType.SELL) ? newOrder : matchedOrder;

        // 2. 가격 & 최대 체결 수량 계산
        BigDecimal price = buyOrder.getPrice();  // 동일 가격 매칭 가정
        int maxQuantity = Math.min(buyOrder.getQuantity(), sellOrder.getQuantity());

        // 3. 매도자의 보유 주식 비관적 락 조회
        Holdings sellerHoldings = holdingsRepository.findByUserAndStockWithPessimisticLock(
            sellOrder.getUser(), sellOrder.getStock()
        ).orElseThrow(() -> new IllegalStateException("매도자의 주식 보유 정보가 없습니다."));

        // 4. 매수자의 보유 주식 비관적 락 조회 (있으면 가져오고, 없으면 새로 만듦)
        Holdings buyerHoldings = holdingsRepository.findByUserAndStockWithPessimisticLock(
            buyOrder.getUser(), buyOrder.getStock()
        ).orElse(
            Holdings.builder()
                .user(buyOrder.getUser())
                .stock(buyOrder.getStock())
                .quantity(0)
                .averageBuyPrice(BigDecimal.ZERO)
                .build()
        );

        // 5. 매수/매도자 계좌 비관적 락 조회
        Accounts buyerAccount = accountsRepository.findByUserWithPessimisticLock(buyOrder.getUser())
            .orElseThrow(() -> new IllegalStateException("매수자 계좌 없음"));
        Accounts sellerAccount = accountsRepository.findByUserWithPessimisticLock(sellOrder.getUser())
            .orElseThrow(() -> new IllegalStateException("매도자 계좌 없음"));

        // 6. 실제 체결 가능한 수량 계산
        int tradeQuantity = Math.min(maxQuantity, sellerHoldings.getQuantity());
        if (tradeQuantity <= 0) {
            throw new IllegalStateException("체결 가능한 수량이 없습니다.");
        }

        // 7. 매수자의 예수금 확인
        BigDecimal totalCost = price.multiply(BigDecimal.valueOf(tradeQuantity));
        if (buyerAccount.getBalance().compareTo(totalCost) < 0) {
            throw new IllegalStateException("매수자의 예수금이 부족합니다.");
        }

        // 8. 계좌 잔고 이동
        buyerAccount.setBalance(
            buyerAccount.getBalance().subtract(totalCost).setScale(2, RoundingMode.HALF_UP)
        );
        sellerAccount.setBalance(
            sellerAccount.getBalance().add(totalCost).setScale(2, RoundingMode.HALF_UP)
        );

        BigDecimal realizedProfit = totalCost.setScale(2, RoundingMode.HALF_UP);
        sellerAccount.setRealizedProfit(
            sellerAccount.getRealizedProfit().add(realizedProfit)
        );

        // 9. 주식 이동
        sellerHoldings.setQuantity(sellerHoldings.getQuantity() - tradeQuantity);
        buyerHoldings.setQuantity(buyerHoldings.getQuantity() + tradeQuantity);

        // 10. 엔티티 저장
        accountsRepository.save(buyerAccount);
        accountsRepository.save(sellerAccount);
        holdingsRepository.save(sellerHoldings);
        holdingsRepository.save(buyerHoldings);

        // 11. [후보 B] 주문 수량/상태를 조건부 UPDATE 로 원자적으로 전이시킨다.
        //     기존의 파괴적 setter 갱신을 CAS 로 교체한다.
        //     영향 행 0 = 다른 트랜잭션이 이 후보를 먼저 소비함 -> 재조회 신호.
        consumeOrFail(sellOrder, tradeQuantity, "매도");
        consumeOrFail(buyOrder, tradeQuantity, "매수");

        // CAS 는 벌크 연산이라 영속성 컨텍스트를 우회한다(clearAutomatically=true).
        // 호출자(match 루프)가 잔량을 보고 반복 여부를 판단하므로,
        // 메모리상의 newOrder 인스턴스에도 차감 결과를 반영해 준다.
        applyLocalQuantity(buyOrder, tradeQuantity);
        applyLocalQuantity(sellOrder, tradeQuantity);

        // 12. 체결 기록 저장
        OrderType executedType = (buyOrder.equals(newOrder)) ? OrderType.BUY : OrderType.SELL;

        Trade tradeRecord = Trade.builder()
            .order(newOrder)  // 주체가 된 주문 저장
            .orderType(executedType)
            .executedPrice(price)
            .executedQuantity(tradeQuantity)
            .build();

        tradeRepository.save(tradeRecord);
    }

    /**
     * [후보 B] CAS 로 DB 에 반영한 차감분을 메모리 인스턴스에도 맞춰준다.
     * clearAutomatically 로 1차 캐시가 비워지므로 호출자가 들고 있는
     * detached 인스턴스는 직접 갱신해야 잔량 루프가 정상 동작한다.
     */
    private void applyLocalQuantity(Order order, int tradeQuantity) {
        int remaining = order.getQuantity() - tradeQuantity;
        order.setQuantity(remaining);
        order.setStatus(remaining == 0 ? OrderStatus.COMPLETED : OrderStatus.PARTIAL);
    }

    /**
     * [후보 B] 조건부 UPDATE 로 주문 잔량을 원자적으로 차감한다.
     * 영향 행이 0이면 다른 트랜잭션이 먼저 소비한 것이므로 재조회 신호를 던진다.
     */
    private void consumeOrFail(Order order, int tradeQuantity, String label) {
        int expectedQty = order.getQuantity();
        OrderStatus newStatus =
            (expectedQty - tradeQuantity == 0) ? OrderStatus.COMPLETED : OrderStatus.PARTIAL;
        int affected = orderRepository.consumeQuantity(
            order.getId(), tradeQuantity, expectedQty, newStatus);
        if (affected == 0) {
            throw new CandidateConsumedException(
                label + " 주문(" + order.getId() + ")을 다른 트랜잭션이 먼저 소비했습니다.");
        }
    }

    public List<TradeDto> getTradesByUserAndStock(User user, String stockCode) {
        return tradeRepository.findByOrder_UserAndOrder_Stock_StockCode(user, stockCode)
            .stream()
            .map(TradeDto::from)
            .collect(Collectors.toList());
    }
}
