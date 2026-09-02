package com.example.iotl.trading;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.iotl.service.OrderService;
import com.example.iotl.service.TradeService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@DisplayName("슬라이스 컨텍스트 스모크 테스트")
class ContextLoadsSmokeTest extends TradingSliceTest {

    @Autowired TradeService tradeService;
    @Autowired OrderService orderService;

    @Test
    void 거래_도메인_슬라이스가_로딩된다() {
        assertThat(tradeService).isNotNull();
        assertThat(orderService).isNotNull();
    }
}
