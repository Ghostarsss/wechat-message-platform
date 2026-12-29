package com.wxplatform.ai;

import com.wxplatform.common.ApiException;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.retrieval.Evidence;
import com.wxplatform.retrieval.RetrievalService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 回复的依据：核对生成内容、保存依据快照，并在批准前确认依据仍然有效。 */
@Service
public class ReplyEvidence {

    private static final Pattern SOURCES = Pattern.compile("\\s*[\\[［(（]?依据[:：]\\s*([0-9,，、\\s]*|无)[]］)）]?\\s*$");
    /** 日期、金额、数量和编号。单个数字常是序号，不检查。 */
    private static final Pattern VALUE = Pattern.compile("[A-Za-z]*[0-9][A-Za-z0-9.,:/%-]*|(?:周|星期)[一二三四五六日天]");
    private static final Pattern PROMISE = Pattern.compile("(保证|承诺|一定会|免费|赔偿|同意(?:延期|变更|退款))");

    private final Db db;
    private final RetrievalService retrieval;

    public ReplyEvidence(Db db, RetrievalService retrieval) {
        this.db = db;
        this.retrieval = retrieval;
    }

    /** @param text 去掉依据编号后的正文 */
    record Checked(String text, Set<Integer> cited, List<String> warnings) {
    }

    /** 从模型输出中取出依据编号，并找出资料里没有的数值。依据编号不会发到群里。 */
    static Checked check(String output, String prompt, int available) {
        Matcher matcher = SOURCES.matcher(output);
        Set<Integer> cited = new LinkedHashSet<>();
        List<String> warnings = new ArrayList<>();
        String text = output;
        if (matcher.find()) {
            text = output.substring(0, matcher.start()).strip();
            Matcher number = Pattern.compile("[0-9]+").matcher(matcher.group(1));
            while (number.find()) {
                int value = number.group().length() > 3 ? 0 : Integer.parseInt(number.group());
                if (value >= 1 && value <= available) {
                    cited.add(value);
                } else {
                    warnings.add("模型引用了不存在的资料编号 " + number.group());
                }
            }
        }
        Set<String> unknown = new LinkedHashSet<>();
        String known = prompt.toLowerCase().replace("星期", "周");
        Matcher value = VALUE.matcher(text);
        while (value.find()) {
            String token = value.group().replaceAll("[.,:/-]+$", "").toLowerCase().replace("星期", "周");
            if (token.length() >= 2 && !known.contains(token)) {
                unknown.add(value.group());
            }
        }
        if (!unknown.isEmpty()) {
            warnings.add("资料中没有找到：" + String.join("、", unknown.stream().limit(10).toList()));
        }
        Matcher promise = PROMISE.matcher(text);
        if (promise.find()) {
            warnings.add("可能包含承诺：" + promise.group());
        }
        return new Checked(text, cited, warnings);
    }

    /** 与发件记录在同一事务中保存。 */
    void save(long outboxId, List<Evidence> evidence, Checked checked) {
        for (int i = 0; i < evidence.size(); i++) {
            Evidence item = evidence.get(i);
            db.update("INSERT INTO outbox_evidence (outbox_id, seq, kind, object_id, title, excerpt, cited) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?)", outboxId, i + 1, item.kind(), item.id(),
                    Inputs.cut(item.title() + " · " + item.at(), 500), Inputs.cut(item.text(), 4000),
                    checked.cited().contains(i + 1));
        }
        db.update("UPDATE wx_outbox SET warnings_json = ? WHERE id = ?",
                checked.warnings().isEmpty() ? null : db.json(checked.warnings()), outboxId);
    }

    /** 为审核页面补充依据、提示和依据当前是否有效。 */
    public void attach(List<Map<String, Object>> items) {
        for (Map<String, Object> item : items) {
            Map<String, Object> row = db.one("SELECT warnings_json, group_id FROM wx_outbox WHERE id = ?", item.get("id"));
            item.put("warnings", row == null || row.get("warningsJson") == null ? List.of() : db.parse(row.get("warningsJson")));
            List<Map<String, Object>> evidence = evidence(item.get("id"));
            if ("pending_review".equals(item.get("status"))) {
                evidence.forEach(e -> e.put("valid", valid(e, Db.number(row, "groupId"))));
            }
            item.put("evidence", evidence);
        }
    }

    /** 批准前调用：回复用到的依据被撤回、替代或删除时，要求先修改内容。 */
    public void requireValid(long outboxId, int revision) {
        Map<String, Object> row = db.one("SELECT group_id, draft_revision FROM wx_outbox WHERE id = ? AND deleted_at IS NULL", outboxId);
        // 管理员修改过内容后，以修改后的内容为准。
        if (row == null || revision > 1) {
            return;
        }
        for (Map<String, Object> item : evidence(outboxId)) {
            if (Db.flag(item, "cited") && !valid(item, Db.number(row, "groupId"))) {
                throw ApiException.conflict("依据“" + item.get("title") + "”已失效，请修改内容后再批准");
            }
        }
    }

    private List<Map<String, Object>> evidence(Object outboxId) {
        List<Map<String, Object>> rows = db.rows("SELECT seq, kind, object_id, title, excerpt, cited FROM outbox_evidence "
                + "WHERE outbox_id = ? ORDER BY seq", outboxId);
        rows.forEach(row -> row.put("cited", Db.flag(row, "cited")));
        return rows;
    }

    private boolean valid(Map<String, Object> item, long groupId) {
        return retrieval.read(item.get("kind") + ":" + item.get("objectId"), groupId) != null;
    }
}
