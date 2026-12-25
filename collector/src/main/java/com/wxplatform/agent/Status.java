package com.wxplatform.agent;

import tools.jackson.databind.node.ObjectNode;

import java.util.concurrent.atomic.AtomicLong;

/** 供心跳和状态窗口显示的运行状态，不含聊天内容。 */
final class Status {

    volatile String server = "未连接";
    volatile String messages = "CONNECTING";
    volatile String messageError;
    volatile long messagePosition;
    volatile String events = "CONNECTING";
    volatile String eventError;
    volatile long eventPosition;
    volatile int groups;
    volatile boolean sendEnabled;
    volatile boolean sendAllowed;
    volatile String sendError;
    volatile String mediaError;
    final AtomicLong uploaded = new AtomicLong();
    final AtomicLong skipped = new AtomicLong();
    final AtomicLong files = new AtomicLong();
    final AtomicLong sent = new AtomicLong();

    ObjectNode toJson() {
        ObjectNode json = Json.object().put("version", Main.version())
                .put("send_enabled", sendEnabled && sendAllowed).put("send_error", sendError)
                .put("media_error", mediaError).put("uploaded", uploaded.get()).put("skipped", skipped.get())
                .put("files", files.get()).put("sent", sent.get());
        json.putObject("messages").put("state", messages).put("error", messageError).put("position", messagePosition);
        json.putObject("events").put("state", events).put("error", eventError).put("position", eventPosition);
        return json;
    }
}
