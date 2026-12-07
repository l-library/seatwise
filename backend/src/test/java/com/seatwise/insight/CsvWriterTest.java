package com.seatwise.insight;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CsvWriterTest {

    @Test
    void writesHeaderAndEscapesCommasAndQuotes() {
        String expected = "date,note,count\n"
                + "2026-12-07,\"a,b\",3\n"
                + "2026-12-08,\"say \"\"hi\"\"\",4\n";

        String csv = CsvWriter.write(
                List.of("date", "note", "count"),
                List.of(Map.of("date", "2026-12-07", "note", "a,b", "count", 3),
                        Map.of("date", "2026-12-08", "note", "say \"hi\"", "count", 4)));

        assertEquals(expected, csv);
    }
}
