package com.wxplatform.message;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface WxCursorMapper {

    @Select("SELECT last_position FROM wx_cursor "
            + "WHERE account_id = #{accountId} AND source_instance = #{instance}")
    Long find(@Param("accountId") String accountId, @Param("instance") String instance);

    /** Monotonic advance: never moves the cursor backwards. */
    @Insert("INSERT INTO wx_cursor (account_id, source_instance, last_position) "
            + "VALUES (#{accountId}, #{instance}, #{position}) "
            + "ON DUPLICATE KEY UPDATE last_position = GREATEST(last_position, #{position})")
    int advance(@Param("accountId") String accountId, @Param("instance") String instance,
                @Param("position") long position);
}
