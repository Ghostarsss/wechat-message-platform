package com.wxplatform;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.ZoneId;
import java.util.TimeZone;

/**
 * Collects WeChat group messages from WeRC (SSE / polling / collector push),
 * persists them with attachments into MySQL + local disk, and provides the
 * admin features built on that archive.
 */
@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
@MapperScan("com.wxplatform.message")
public class WechatMessagePlatformApplication {

    public static void main(String[] args) {
        // 服务器、容器的系统时区可能不同，统一使用业务时区写入和显示。
        String zone = System.getenv().getOrDefault("APP_TIME_ZONE", "Asia/Shanghai");
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneId.of(zone)));
        SpringApplication.run(WechatMessagePlatformApplication.class, args);
    }
}
