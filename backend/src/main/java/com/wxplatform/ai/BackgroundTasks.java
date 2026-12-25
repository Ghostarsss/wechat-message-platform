package com.wxplatform.ai;

import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** 管理员手动启动的模型任务，一次运行一个。状态只在内存中，重启后需要重新启动任务。 */
@Component
public class BackgroundTasks {

    private static final Logger log = LoggerFactory.getLogger(BackgroundTasks.class);

    private final Map<String, Map<String, Object>> states = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "background-task");
        thread.setDaemon(true);
        return thread;
    });

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    /** @param task 返回给管理员看的结果说明 */
    public synchronized void start(String key, Supplier<String> task) {
        Map<String, Object> current = states.get(key);
        if (current != null && "RUNNING".equals(current.get("status"))) {
            throw ApiException.conflict("正在处理，请稍后刷新");
        }
        set(key, "RUNNING", "正在处理");
        executor.submit(() -> {
            try {
                set(key, "DONE", task.get());
            } catch (RuntimeException e) {
                log.warn("background task {} failed", key, e);
                set(key, "FAILED", e instanceof ApiException ? e.getMessage() : "处理异常，详情见服务日志");
            }
        });
    }

    /** 没有运行过时返回 null。 */
    public Map<String, Object> state(String key) {
        return states.get(key);
    }

    private void set(String key, String status, String message) {
        states.put(key, Db.map("status", status, "message", message, "at", LocalDateTime.now()));
    }
}
