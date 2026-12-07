package com.seatwise.insight;

import java.util.List;
import java.util.Map;

/** 最小 CSV 输出：逗号分隔、含转义，行尾 LF。 */
public final class CsvWriter {

    private CsvWriter() {
    }

    public static String write(List<String> columns, List<Map<String, Object>> rows) {
        StringBuilder builder = new StringBuilder();
        builder.append(String.join(",", columns)).append('\n');
        for (Map<String, Object> row : rows) {
            for (int index = 0; index < columns.size(); index++) {
                if (index > 0) {
                    builder.append(',');
                }
                builder.append(escape(row.get(columns.get(index))));
            }
            builder.append('\n');
        }
        return builder.toString();
    }

    private static String escape(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        if (text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0) {
            return '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }
}
