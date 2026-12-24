package com.wxplatform;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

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
        SpringApplication.run(WechatMessagePlatformApplication.class, args);
    }
}
