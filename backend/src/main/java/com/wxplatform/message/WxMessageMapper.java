package com.wxplatform.message;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

@Mapper
public interface WxMessageMapper extends BaseMapper<WxMessage> {

    @Select("SELECT id FROM wx_message WHERE account_id = #{accountId} AND position = #{position}")
    Long selectIdByAccountAndPosition(@Param("accountId") String accountId,
                                      @Param("position") long position);

    @Update("UPDATE wx_message SET content_text = #{text}, processing_status = 'TRANSCRIBED' "
            + "WHERE account_id = #{accountId} AND position = #{position} AND message_type = 34")
    int updateVoiceTranscript(@Param("accountId") String accountId,
                              @Param("position") long position,
                              @Param("text") String text);

    @Select("SELECT conversation_id AS conversationId, COUNT(*) AS messageCount, "
            + "MAX(message_time) AS lastMessageTime FROM wx_message "
            + "WHERE conversation_id IS NOT NULL GROUP BY conversation_id "
            + "ORDER BY lastMessageTime DESC LIMIT 500")
    List<Map<String, Object>> selectConversations();
}
