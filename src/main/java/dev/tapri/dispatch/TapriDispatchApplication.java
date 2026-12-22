package dev.tapri.dispatch;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class TapriDispatchApplication {
    public static void main(String[] args) {
        SpringApplication.run(TapriDispatchApplication.class, args);
    }
}
