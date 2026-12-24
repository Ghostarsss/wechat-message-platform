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

    /** WeRC confirmed the sender and mentions after the first delivery. */
    @Update("UPDATE wx_message SET sender_id = #{senderId}, sender_source = #{senderSource}, "
            + "raw_json = #{rawJson} WHERE id = #{id}")
    int updateAuthor(@Param("id") long id,
                     @Param("senderId") String senderId,
                     @Param("senderSource") String senderSource,
                     @Param("rawJson") String rawJson);

    @Select("SELECT conversation_id AS conversationId, COUNT(*) AS messageCount, "
            + "MAX(message_time) AS lastMessageTime FROM wx_message "
            + "WHERE conversation_id IS NOT NULL GROUP BY conversation_id "
            + "ORDER BY lastMessageTime DESC LIMIT 500")
    List<Map<String, Object>> selectConversations();
}
