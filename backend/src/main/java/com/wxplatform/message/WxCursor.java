package com.wxplatform.message;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("wx_cursor")
public class WxCursor {

    @TableId
    private String accountId;
    private Long lastPosition;
    private LocalDateTime updatedAt;

    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }
    public Long getLastPosition() { return lastPosition; }
    public void setLastPosition(Long lastPosition) { this.lastPosition = lastPosition; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
