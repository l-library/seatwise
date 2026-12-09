package com.seatwise.common;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** 时间口径：数据库统一存 UTC，接口输出 RFC 3339（带 Z）。 */
public final class Times {

    private Times() {
    }

    public static String utc(LocalDateTime value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC).toString();
    }
}
