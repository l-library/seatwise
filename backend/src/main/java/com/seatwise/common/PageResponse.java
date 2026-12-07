package com.seatwise.common;

import java.util.List;

/** 契约统一分页结构（docs/API.md 1.4）。 */
public record PageResponse<T>(List<T> items, int page, int size, long total) {
}
