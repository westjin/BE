package com.example.iotl.perf;

import com.example.iotl.entity.Accounts;
import com.example.iotl.entity.Holdings;
import com.example.iotl.entity.Stocks;
import com.example.iotl.entity.User;
import com.example.iotl.jwt.JWTUtil;
import com.example.iotl.repository.AccountsRepository;
import com.example.iotl.repository.HoldingsRepository;
import com.example.iotl.repository.StocksRepository;
import com.example.iotl.repository.UserRepository;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * k6 부하 테스트 전용 fixture / 토큰 발급 엔드포인트.
 *
 * <p><b>{@code @Profile("perf")} 로 제한되어 운영 프로파일에서는 빈으로 등록되지 않는다.</b>
 * 거래 로직(OrderService/TradeService/OrderMatchingService)은 일절 건드리지 않는다.
 *
 * <p>인증 우회 방식: 만료된 OAuth 연동을 되살리는 대신,
 * production 과 동일한 {@link JWTUtil} 로 access 토큰을 발급한다.
 * JWTFilter 는 access 쿠키의 JWT 만 검증하므로(OAuth 서버를 호출하지 않는다),
 * 이 토큰으로 실제 인증 경로를 그대로 통과한다.
 * 즉 인증 <b>필터를 우회하는 것이 아니라</b> 유효한 토큰을 로컬에서 만들어 쓴다.
 */
@RestController
@RequestMapping("/perf")
@Profile("perf")
@RequiredArgsConstructor
public class PerfFixtureController {

    private final UserRepository userRepository;
    private final AccountsRepository accountsRepository;
    private final HoldingsRepository holdingsRepository;
    private final StocksRepository stocksRepository;
    private final JWTUtil jwtUtil;

    private static final BigDecimal PRICE = new BigDecimal("1000");
    private static final BigDecimal START_BALANCE = new BigDecimal("1000000000.00");
    private static final int START_HOLDINGS = 1000000;

    /** 부하 테스트용 사용자/종목/자산을 준비하고 access 토큰을 반환한다. */
    @PostMapping("/setup")
    @Transactional
    public Map<String, Object> setup(
        @RequestParam(defaultValue = "8") int users,
        @RequestParam(defaultValue = "PERF01") String stockCode) {

        Stocks stock = stocksRepository.findById(stockCode)
            .orElseGet(() -> stocksRepository.save(Stocks.builder()
                .stockCode(stockCode).stockName("perf").build()));

        List<Map<String, String>> accounts = new ArrayList<>();
        for (int i = 0; i < users; i++) {
            String username = "perfuser" + i;
            User u = userRepository.findByUsername(username);
            if (u == null) {
                u = userRepository.save(User.builder()
                    .username(username).name(username).role("ROLE_USER")
                    .email(username + "@perf.local").build());
            }
            final User user = u;
            if (accountsRepository.findByUserWithPessimisticLock(user).isEmpty()) {
                accountsRepository.save(Accounts.builder().user(user)
                    .balance(START_BALANCE).realizedProfit(BigDecimal.ZERO).build());
            }
            if (holdingsRepository.findByUserAndStock(user, stock).isEmpty()) {
                holdingsRepository.save(Holdings.builder().user(user).stock(stock)
                    .quantity(START_HOLDINGS).averageBuyPrice(PRICE).build());
            }
            // production 과 동일한 JWTUtil 로 access 토큰 발급 (24시간)
            String token = jwtUtil.createJwt("access", username, "ROLE_USER",
                24 * 60 * 60 * 1000L);
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("username", username);
            entry.put("token", token);
            accounts.add(entry);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stockCode", stockCode);
        out.put("price", PRICE);
        out.put("users", accounts);
        return out;
    }

    /** 부하 테스트 후 정합성 확인용 집계. k6 측정 자체에는 쓰지 않는다. */
    @GetMapping("/state")
    @Transactional(readOnly = true)
    public Map<String, Object> state(@RequestParam(defaultValue = "PERF01") String stockCode) {
        Map<String, Object> out = new LinkedHashMap<>();
        long totalHoldings = 0;
        BigDecimal totalBalance = BigDecimal.ZERO;
        for (Holdings h : holdingsRepository.findAll()) {
            if (h.getStock().getStockCode().equals(stockCode)) {
                totalHoldings += h.getQuantity();
            }
        }
        for (Accounts a : accountsRepository.findAll()) {
            totalBalance = totalBalance.add(a.getBalance());
        }
        out.put("stockCode", stockCode);
        out.put("totalHoldings", totalHoldings);
        out.put("totalBalance", totalBalance.toPlainString());
        return out;
    }
}
