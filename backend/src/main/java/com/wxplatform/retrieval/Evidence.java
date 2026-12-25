package com.wxplatform.retrieval;

import java.time.LocalDateTime;

/**
 * 一条可以回查的依据。
 *
 * @param kind   MESSAGE 群聊原话，BLOCK 资料片段，CLAIM 已确认的项目结论，LINE 会议发言
 * @param title  来源和位置，例如“交付表.xlsx · 交付表 第 17 行”
 * @param at     发言时间或版本时间，服务器业务时区
 */
public record Evidence(String kind, long id, String title, String text, LocalDateTime at) {

    public String key() {
        return kind + ":" + id;
    }
}
