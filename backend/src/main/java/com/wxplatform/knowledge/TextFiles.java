package com.wxplatform.knowledge;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 识别文本文件的编码：先按 UTF-8，失败时按 GB18030（兼容 GBK）。 */
public final class TextFiles {

    private TextFiles() {
    }

    public static String decode(byte[] bytes) throws IOException {
        for (Charset charset : List.of(StandardCharsets.UTF_8, Charset.forName("GB18030"))) {
            try {
                String text = charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                return text.startsWith("\uFEFF") ? text.substring(1) : text;
            } catch (CharacterCodingException e) {
                // 尝试下一种编码。
            }
        }
        throw new IOException("无法识别文字编码，请另存为 UTF-8");
    }
}
