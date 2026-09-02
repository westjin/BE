package com.example.iotl.perf;

import java.util.concurrent.ScheduledFuture;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import java.time.Duration;
import java.time.Instant;

/**
 * perf 프로파일에서 @Scheduled 작업이 실제로 실행되지 않게 한다.
 *
 * <p>이 프로젝트에는 @Scheduled 가 7개 있고, 그중 ChartScheduler 는 30초마다
 * KIS 외부 API 를 호출한다. 부하 측정 중 이런 호출이 섞이면 측정이 오염된다.
 *
 * <p>스케줄러 클래스 자체는 수정하지 않는다. TaskScheduler 를 아무것도 실행하지
 * 않는 구현으로 교체해 등록만 되고 실행은 되지 않게 한다.
 */
@Configuration
@Profile("perf")
public class PerfSchedulingDisabler {

    @Bean
    @Primary
    public TaskScheduler taskScheduler() {
        return new NoOpTaskScheduler();
    }

    /** 어떤 작업도 실행하지 않는 TaskScheduler. */
    static class NoOpTaskScheduler extends ThreadPoolTaskScheduler {

        NoOpTaskScheduler() {
            setPoolSize(1);
            setThreadNamePrefix("perf-noop-scheduler-");
            initialize();
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            return null;   // 실행하지 않는다
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
            return null;
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime,
            Duration period) {
            return null;
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            return null;
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime,
            Duration delay) {
            return null;
        }
    }
}
