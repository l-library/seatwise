package com.seatwise.common;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * 契约使用带前缀的字符串 ID（{@code cle_5531}、{@code ap_1}），库表用 BIGINT；
 * 这里集中做双向映射，避免每个控制器各自拼字符串。
 */
public final class PublicIds {

    private PublicIds() {
    }

    public static String ledger(long id) {
        return "cle_" + id;
    }

    public static String appeal(long id) {
        return "ap_" + id;
    }

    public static String booking(long id) {
        return "bkg_" + id;
    }

    public static String seat(long id) {
        return "st_" + id;
    }

    public static String waitlist(long id) {
        return "wl_" + id;
    }

    public static long parseBooking(String value) {
        return parseNumeric(value, "bkg_", "预约 ID");
    }

    public static long parseSeat(String value) {
        return parseNumeric(value, "st_", "座位 ID");
    }

    public static long parseWaitlist(String value) {
        return parseNumeric(value, "wl_", "候补 ID");
    }

    public static long parseLedger(String value) {
        return parse(value, "cle_", "账本条目 ID");
    }

    public static long parseAppeal(String value) {
        return parse(value, "ap_", "申诉 ID");
    }

    private static long parseNumeric(String value, String prefix, String label) {
        return parse(value, prefix, label);
    }

    private static long parse(String value, String prefix, String label) {
        if (value == null || !value.startsWith(prefix)) {
            throw invalid(label, prefix, value);
        }
        try {
            long parsed = Long.parseLong(value.substring(prefix.length()));
            if (parsed <= 0) {
                throw invalid(label, prefix, value);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw invalid(label, prefix, value);
        }
    }

    private static ProblemException invalid(String label, String prefix, String value) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                label + " 格式无效：" + value,
                Map.of("errors", List.of(Map.of("field", "id",
                        "message", label + " 格式应为 " + prefix + "<数字>"))));
    }
}
