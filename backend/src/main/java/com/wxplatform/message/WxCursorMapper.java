package com.wxplatform.message;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface WxCursorMapper extends BaseMapper<WxCursor> {

    /** Monotonic advance: never moves the cursor backwards. */
    @Update("UPDATE wx_cursor SET last_position = #{position}, updated_at = CURRENT_TIMESTAMP "
            + "WHERE account_id = #{accountId} AND last_position < #{position}")
    int advance(@Param("accountId") String accountId, @Param("position") long position);
}
