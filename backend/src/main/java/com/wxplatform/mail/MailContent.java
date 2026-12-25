package com.wxplatform.mail;

import jakarta.mail.BodyPart;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.internet.MimeUtility;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.TextNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 取出邮件的可读文字和附件名。HTML 只转成文字，不加载其中的图片和链接。 */
final class MailContent {

    private static final int MAX_TEXT = 200_000;
    private static final int MAX_DEPTH = 10;
    /** 历史邮件的开头。 */
    private static final Pattern QUOTE = Pattern.compile("(?m)^\\s*(?:-{2,}\\s*(?:原始邮件|原邮件|Original Message|转发的邮件|Forwarded message)"
            + "|_{20,}\\s*$|>|On .{5,200} wrote:\\s*$|在.{5,200}写道[:：]\\s*$|(?:发件人|From)[:：].+\\R\\s*(?:发送时间|日期|Sent|Date|To|收件人)[:：])");

    private String plain;
    private String html;
    final List<String> attachments = new ArrayList<>();

    private MailContent() {
    }

    static MailContent read(Part part) throws MessagingException, IOException {
        MailContent content = new MailContent();
        content.walk(part, 0);
        return content;
    }

    private void walk(Part part, int depth) throws MessagingException, IOException {
        String name = part.getFileName();
        if (name != null || Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())) {
            if (attachments.size() < 100) {
                attachments.add(name == null ? "未命名附件" : MimeUtility.decodeText(name));
            }
        } else if (part.isMimeType("text/plain") && plain == null) {
            plain = String.valueOf(part.getContent());
        } else if (part.isMimeType("text/html") && html == null) {
            html = String.valueOf(part.getContent());
        } else if (part.isMimeType("multipart/*") && depth < MAX_DEPTH && part.getContent() instanceof Multipart parts) {
            for (int i = 0; i < parts.getCount(); i++) {
                BodyPart child = parts.getBodyPart(i);
                walk(child, depth + 1);
            }
        }
    }

    private String text() {
        String text = plain;
        if (text == null || text.isBlank()) {
            if (html == null) {
                return "";
            }
            Document document = Jsoup.parse(html);
            document.select("script,style,head").remove();
            document.select("br,p,div,tr,li,h1,h2,h3").forEach(element -> element.after(new TextNode("\n")));
            text = document.wholeText();
        }
        text = text.replace("\r\n", "\n").replace('\u00a0', ' ').replaceAll("[ \\t]+\\n", "\n")
                .replaceAll("\\n{3,}", "\n\n").strip();
        return text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text;
    }

    /** @return [本次正文, 引用的历史或 null] */
    String[] split() {
        String text = text();
        Matcher quote = QUOTE.matcher(text);
        // 整封都是引用（例如直接转发）时，保留全文作为正文。
        if (quote.find() && !text.substring(0, quote.start()).isBlank()) {
            return new String[]{text.substring(0, quote.start()).strip(), text.substring(quote.start()).strip()};
        }
        return new String[]{text, null};
    }
}
