package com.wxplatform.message;

import java.math.BigInteger;

/** 微信原生消息编号。同一个 64 位编号可能写成有符号或无符号两种形式。 */
public final class NativeId {

    private static final BigInteger SIZE = BigInteger.ONE.shiftLeft(64);
    private static final BigInteger MIN_SIGNED = BigInteger.ONE.shiftLeft(63).negate();

    private NativeId() {
    }

    /** 统一为无符号十进制；0、缺失、脱敏值和越界值返回 null，不能用来合并消息。 */
    public static String key(String raw) {
        if (raw == null || !raw.matches("-?[1-9][0-9]{0,19}")) {
            return null;
        }
        BigInteger value = new BigInteger(raw);
        if (value.signum() < 0) {
            return value.compareTo(MIN_SIGNED) < 0 ? null : value.add(SIZE).toString();
        }
        return value.compareTo(SIZE) < 0 ? raw : null;
    }
}
