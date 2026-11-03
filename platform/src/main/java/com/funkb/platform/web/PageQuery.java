package com.funkb.platform.web;

public record PageQuery(int page, int pageSize, int offset) {

    public static PageQuery of(Integer page, Integer pageSize, int defaultSize, int maxSize) {
        int resolvedPage = page == null || page < 1 ? 1 : page;
        int resolvedSize = pageSize == null || pageSize < 1 ? defaultSize : Math.min(pageSize, maxSize);
        return new PageQuery(resolvedPage, resolvedSize, (resolvedPage - 1) * resolvedSize);
    }
}
