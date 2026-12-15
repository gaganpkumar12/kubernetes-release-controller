package io.releasecontroller.control;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;

@EnableScheduling
@SpringBootApplication
public class ControlPlane {
    public static void main(String[] args) {
        SpringApplication.run(ControlPlane.class, args);
    }

    @Bean ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("release-scheduler-");
        return scheduler;
    }

    @Bean Clock clock() {
        return Clock.systemUTC();
    }

    @Bean HttpClient httpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }
}
