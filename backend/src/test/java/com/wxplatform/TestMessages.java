package com.wxplatform;

/** Synthetic WeRC rows shaped exactly like contracts/openapi.json. */
public final class TestMessages {

    private TestMessages() {
    }

    /** 只有已登记的群会被保存。 */
    public static void register(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        jdbc.update("INSERT IGNORE INTO wx_group (account_id, conversation_id, display_name) "
                + "VALUES ('acct_test', 'group1@chatroom', '测试群')");
    }

    /** 把固定的发言时间改为现在，使消息成为实时消息。 */
    public static String live(String row) {
        return row.replace("2026-12-14T20:00:00+08:00", java.time.OffsetDateTime.now().toString());
    }

    public static String text(long position, String text) {
        return row(position, 1, null, "\"text\":\"" + text + "\"", null, null);
    }

    public static String image(long position) {
        return row(position, 3, null, "\"text\":\"\",\"metadata\":\"<msg><img/></msg>\"",
                null, null);
    }

    public static String voice(long position) {
        return row(position, 34, null, "\"text\":\"\",\"metadata\":\"<msg><voicemsg/></msg>\"",
                null, null);
    }

    public static String video(long position) {
        return row(position, 43, null, "\"text\":\"\",\"metadata\":\"<msg><videomsg/></msg>\"",
                null, null);
    }

    public static String file(long position, String name, long size) {
        return row(position, 49, 6, "\"text\":\"\",\"metadata\":\"<msg><appmsg/></msg>\"",
                "\"file\":{\"name\":\"" + name + "\",\"size_bytes\":" + size
                        + ",\"extension\":\"pdf\"}",
                null);
    }

    /** 引用卡片：replyText 是本次新写的文字，target 是被引用的上一条。 */
    public static String quote(long position, String replyText, String targetId, String targetText) {
        return row(position, 49, 57, "\"text\":\"\"", null,
                "\"quote\":{\"reply_text\":\"" + replyText + "\",\"target\":{\"conversation\":\"group1@chatroom\","
                        + "\"server_id\":\"" + targetId + "\",\"message_type\":1,\"text\":\"" + targetText
                        + "\",\"preview\":null,\"author_id\":\"wxid_a\"}}");
    }

    public static String unknownType(long position) {
        return row(position, 10002, null,
                "\"text\":\"\",\"metadata\":\"<sysmsg/>\"", null, null);
    }

    private static String row(long position, int type, Integer appSubtype,
                              String messageFields, String fileField, String extra) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"position\":").append(position)
                .append(",\"message_type\":").append(type);
        if (appSubtype != null) {
            sb.append(",\"app_subtype\":").append(appSubtype);
        }
        sb.append(",\"author\":{\"id\":\"wxid_sender1\",\"source\":\"wechat_message_database\"}")
                .append(",\"mentions\":{\"member_ids\":[],\"all\":false,"
                        + "\"source\":\"wechat_message_database\"}");
        if (fileField != null) {
            sb.append(",").append(fileField);
        }
        if (extra != null) {
            sb.append(",").append(extra);
        }
        sb.append(",\"payload\":{\"schema_version\":3,\"account_id\":\"acct_test\"")
                .append(",\"id\":\"obs-").append(position).append("\"")
                .append(",\"sender_id\":\"wxid_owner\",\"target_id\":\"group1@chatroom\"")
                .append(",\"observed_at\":\"2026-12-14T20:00:00+08:00\"")
                .append(",\"route\":{\"sender\":\"wxid_owner\",\"receiver\":\"group1@chatroom\","
                        + "\"conversation\":\"group1@chatroom\"}")
                .append(",\"message\":{\"sequence\":").append(position)
                .append(",\"native_message_id\":\"9007199254741999\"")
                .append(",\"message_type\":").append(type)
                .append(",").append(messageFields)
                .append("}}}");
        return sb.toString();
    }
}
