package com.example.iotl.service;

/**
 * [후보 B] 조건부 UPDATE 가 0 row 를 반환했을 때 던진다.
 *
 * <p>"다른 트랜잭션이 이 후보를 먼저 소비했다"는 신호이며,
 * 거래 전체의 실패가 아니라 <b>재조회 대상</b>임을 뜻한다.
 * OrderMatchingService.match() 가 이 예외를 잡아 최신 후보를 다시 조회한다.
 *
 * <p>일반 IllegalStateException(예수금 부족 등)과 구분하기 위해 별도 타입으로 둔다.
 */
public class CandidateConsumedException extends RuntimeException {

    public CandidateConsumedException(String message) {
        super(message);
    }
}
