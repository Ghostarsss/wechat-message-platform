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

    // 去重身份查询故意不过滤 deleted_at：已软删除的行也要挡住重投递复活。
    @Select("SELECT * FROM wx_message WHERE account_id = #{accountId} "
            + "AND source_instance = #{instance} AND position = #{position}")
    WxMessage selectBySource(@Param("accountId") String accountId,
                             @Param("instance") String instance,
                             @Param("position") long position);

    @Update("UPDATE wx_message SET content_text = #{text}, processing_status = 'TRANSCRIBED' "
            + "WHERE id = #{id} AND message_type = 34 AND deleted_at IS NULL")
    int updateVoiceTranscript(@Param("id") long id, @Param("text") String text);

    /** 加锁读取总能看到其他事务刚提交的行，普通读取可能仍是旧快照。 */
    @Select("SELECT * FROM wx_message WHERE account_id = #{accountId} "
            + "AND source_instance = #{instance} AND position = #{position} FOR SHARE")
    WxMessage selectLatestBySource(@Param("accountId") String accountId,
                                   @Param("instance") String instance,
                                   @Param("position") long position);

    @Update("UPDATE wx_message SET reply_reason = #{reason} WHERE id = #{id} AND deleted_at IS NULL")
    int updateReplyReason(@Param("id") long id, @Param("reason") String reason);

    /** WeRC confirmed the sender and mentions after the first delivery. */
    @Update("UPDATE wx_message SET sender_id = #{senderId}, sender_source = #{senderSource}, "
            + "raw_json = #{rawJson} WHERE id = #{id} AND deleted_at IS NULL")
    int updateAuthor(@Param("id") long id,
                     @Param("senderId") String senderId,
                     @Param("senderSource") String senderSource,
                     @Param("rawJson") String rawJson);

    @Select("SELECT conversation_id AS conversationId, COUNT(*) AS messageCount, "
            + "MAX(message_time) AS lastMessageTime FROM wx_message "
            + "WHERE conversation_id IS NOT NULL AND deleted_at IS NULL GROUP BY conversation_id "
            + "ORDER BY lastMessageTime DESC LIMIT 500")
    List<Map<String, Object>> selectConversations();
}
