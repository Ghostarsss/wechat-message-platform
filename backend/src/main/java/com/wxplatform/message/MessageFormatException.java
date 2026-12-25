package com.wxplatform.message;

/** 单条消息本身无法解析。与账号不符、协议不兼容等整体故障区分，后者不能跳过。 */
public class MessageFormatException extends IllegalArgumentException {

    public MessageFormatException(String message) {
        super(message);
    }
}
