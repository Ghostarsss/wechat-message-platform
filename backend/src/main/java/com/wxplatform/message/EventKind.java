package com.wxplatform.message;

/** 消息从哪里来。只有 LIVE 可以触发回复和订阅，其余只做存档。 */
public enum EventKind {
    LIVE, CATCH_UP, HISTORY, REPAIR
}
