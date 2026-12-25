package com.wxplatform.meeting;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 读取 SRT、VTT 和带时间的文本逐字稿。不认识的发言人和时间留空，不猜测。 */
final class TranscriptParser {

    private static final String CLOCK = "(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})(?:[.,](\\d{1,3}))?";
    private static final Pattern CUE = Pattern.compile("^" + CLOCK + "\\s*-->\\s*.*$");
    /** “张三 00:01:23”“张三(00:01:23):”，发言在同一行或下一行。 */
    private static final Pattern HEAD = Pattern.compile(
            "^(?<name>[^\\s(（\\[：:][^(（\\[：:]{0,40}?)?\\s*[(（\\[]?\\s*(?<clock>(?:\\d{1,2}:)?\\d{1,2}:\\d{2})\\s*[)）\\]]?\\s*[:：]?\\s*(?<text>.*)$");
    private static final Pattern SPEAKER = Pattern.compile("^([^\\s:：，。,.!?！？]{1,30})\\s*[:：]\\s*(.+)$", Pattern.DOTALL);
    private static final Pattern VOICE = Pattern.compile("^<v(?:\\.[^ >]*)?\\s+([^>]+)>(.*)$", Pattern.DOTALL);

    record Line(String speaker, Long startMs, String text) {
    }

    private TranscriptParser() {
    }

    static List<Line> parse(String content) {
        return content.contains("-->") ? cues(content) : plain(content);
    }

    private static List<Line> cues(String content) {
        List<Line> lines = new ArrayList<>();
        for (String block : content.split("\\R\\s*\\R")) {
            Long start = null;
            StringBuilder text = new StringBuilder();
            for (String line : block.split("\\R")) {
                Matcher cue = CUE.matcher(line.trim());
                if (cue.matches()) {
                    start = millis(cue);
                } else if (start != null && !line.isBlank()) {
                    text.append(text.isEmpty() ? "" : "\n").append(line.trim());
                }
            }
            if (start == null || text.isEmpty()) {
                continue;
            }
            String body = text.toString();
            String speaker = null;
            Matcher voice = VOICE.matcher(body);
            Matcher named = SPEAKER.matcher(body);
            if (voice.matches()) {
                speaker = voice.group(1).trim();
                body = voice.group(2);
            } else if (named.matches()) {
                speaker = named.group(1);
                body = named.group(2);
            }
            body = body.replaceAll("</?[a-zA-Z][^>]*>", "").trim();
            if (!body.isEmpty()) {
                lines.add(new Line(speaker, start, body));
            }
        }
        return lines;
    }

    private static List<Line> plain(String content) {
        List<Line> lines = new ArrayList<>();
        String speaker = null;
        Long start = null;
        StringBuilder text = new StringBuilder();
        boolean headed = false;
        for (String raw : content.split("\\R")) {
            String line = raw.trim();
            Matcher head = HEAD.matcher(line);
            if (head.matches()) {
                add(lines, speaker, start, text);
                headed = true;
                speaker = head.group("name") == null ? null : head.group("name").trim();
                Matcher clock = Pattern.compile("^" + CLOCK + "$").matcher(head.group("clock"));
                start = clock.matches() ? millis(clock) : null;
                text.append(head.group("text"));
            } else if (headed) {
                if (!line.isEmpty()) {
                    text.append(text.isEmpty() ? "" : "\n").append(line);
                }
            } else if (!line.isEmpty()) {
                // 整个文件都没有时间时，每行是一句，只保留顺序。
                Matcher named = SPEAKER.matcher(line);
                lines.add(named.matches() ? new Line(named.group(1), null, named.group(2)) : new Line(null, null, line));
            }
        }
        add(lines, speaker, start, text);
        return lines;
    }

    private static void add(List<Line> lines, String speaker, Long start, StringBuilder text) {
        if (!text.toString().isBlank()) {
            lines.add(new Line(speaker, start, text.toString().trim()));
        }
        text.setLength(0);
    }

    private static long millis(Matcher clock) {
        long hours = clock.group(1) == null ? 0 : Long.parseLong(clock.group(1));
        String fraction = clock.group(4) == null ? "0" : (clock.group(4) + "00").substring(0, 3);
        return ((hours * 60 + Long.parseLong(clock.group(2))) * 60 + Long.parseLong(clock.group(3))) * 1000
                + Long.parseLong(fraction);
    }
}
