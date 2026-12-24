package com.wxplatform.retrieval;

import com.wxplatform.common.Db;
import org.springframework.stereotype.Component;

/** 登记需要更新检索的对象。在业务事务中调用，事务回滚时一并取消。 */
@Component
public class SearchQueue {

    private final Db db;

    public SearchQueue(Db db) {
        this.db = db;
    }

    public void message(long id) {
        add("MESSAGE", id);
    }

    public void version(long id) {
        add("VERSION", id);
    }

    public void claim(long id) {
        add("CLAIM", id);
    }

    public void line(long id) {
        add("LINE", id);
    }

    public void mail(long id) {
        add("MAIL", id);
    }

    private void add(String type, long id) {
        db.update("INSERT INTO search_change (object_type, object_id) VALUES (?, ?)", type, id);
    }
}
