package com.wxplatform.message;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface WxAttachmentMapper extends BaseMapper<WxAttachment> {

    @Select("SELECT * FROM wx_attachment WHERE status IN ('PENDING','FAILED') "
            + "AND (next_retry_at IS NULL OR next_retry_at <= #{now}) "
            + "AND retry_count < #{maxRetries} AND position IS NOT NULL ORDER BY id ASC LIMIT #{limit}")
    List<WxAttachment> selectDueForRetry(@Param("now") LocalDateTime now,
                                         @Param("maxRetries") int maxRetries,
                                         @Param("limit") int limit);
}
